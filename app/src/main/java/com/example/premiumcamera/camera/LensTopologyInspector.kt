package com.example.premiumcamera.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.camera.core.CameraInfo
import androidx.camera.camera2.interop.Camera2Interop

internal data class PhysicalLensInfo(
    val id: String,
    val focalLengthMm: Float?,
    val equivalent35mmMm: Float?
) {
    val displayName: String
        get() = when {
            equivalent35mmMm != null && equivalent35mmMm < 20f -> "ULTRA-WIDE"
            equivalent35mmMm != null && equivalent35mmMm < 35f -> "MAIN"
            equivalent35mmMm != null -> "TELEPHOTO"
            else -> "PHYSICAL $id"
        }
}

internal data class LensTopology(
    val logicalCameraId: String,
    val isLogicalMultiCamera: Boolean,
    val activePhysicalIdResultSupported: Boolean,
    val physicalLenses: List<PhysicalLensInfo>
) {
    fun labelFor(physicalCameraId: String): String? =
        physicalLenses.firstOrNull { it.id == physicalCameraId }?.displayName

    fun toDiagnosticReport(
        activePhysicalCameraId: String?,
        minZoomRatio: Float?,
        maxZoomRatio: Float?,
        lensSwitchCount: Int
    ): String = buildString {
        appendLine("PremiumCamera lens diagnostics")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Logical camera ID: $logicalCameraId")
        appendLine("Logical multi-camera: $isLogicalMultiCamera")
        appendLine("Active physical ID metadata: $activePhysicalIdResultSupported")
        appendLine("Physical camera IDs: ${physicalLenses.joinToString { it.id }}")
        physicalLenses.forEach { lens ->
            appendLine(
                "  ${lens.id}: ${lens.displayName}, " +
                    "focal=${lens.focalLengthMm ?: "unknown"}mm, " +
                    "35mm-equivalent=${lens.equivalent35mmMm ?: "unknown"}mm"
            )
        }
        appendLine("Active physical camera ID: ${activePhysicalCameraId ?: "not reported"}")
        appendLine("Zoom range: ${minZoomRatio ?: "unknown"}x–${maxZoomRatio ?: "unknown"}x")
        appendLine("Observed lens switches: $lensSwitchCount")
    }
}

internal object LensTopologyInspector {
    /**
     * Reads the logical camera selected by CameraX and its advertised physical sensors.
     * It only reads public Camera2 metadata; it never opens a second camera device.
     */
    fun inspect(context: Context, cameraInfo: CameraInfo): LensTopology {
        val cameraId = Camera2Interop.getCameraId(cameraInfo)
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val characteristics = manager.getCameraCharacteristics(cameraId)

        val capabilities = characteristics.get(
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
        ) ?: intArrayOf()

        val isLogicalMultiCamera = capabilities.contains(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
        )

        val activePhysicalIdResultSupported =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                characteristics.availableCaptureResultKeys?.contains(
                    CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID
                ) == true

        val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            characteristics.physicalCameraIds
        } else {
            emptySet()
        }

        val lenses = physicalIds.mapNotNull { physicalId ->
            runCatching {
                val physicalCharacteristics =
                    manager.getCameraCharacteristics(physicalId)
                val focalLength = physicalCharacteristics
                    .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.minOrNull()
                val sensorWidth = physicalCharacteristics
                    .get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    ?.width

                val equivalent35mm = if (
                    focalLength != null && sensorWidth != null && sensorWidth > 0f
                ) {
                    focalLength * 36f / sensorWidth
                } else {
                    null
                }

                PhysicalLensInfo(
                    id = physicalId,
                    focalLengthMm = focalLength,
                    equivalent35mmMm = equivalent35mm
                )
            }.getOrNull()
        }.sortedBy { it.equivalent35mmMm ?: Float.MAX_VALUE }

        return LensTopology(
            logicalCameraId = cameraId,
            isLogicalMultiCamera = isLogicalMultiCamera,
            activePhysicalIdResultSupported = activePhysicalIdResultSupported,
            physicalLenses = lenses
        )
    }
}
