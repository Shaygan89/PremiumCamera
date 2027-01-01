package com.example.premiumcamera.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.os.Build
import androidx.camera.core.CameraInfo
import androidx.camera.camera2.interop.Camera2Interop

internal data class SystemCameraInfo(
    val id: String,
    val lensFacing: Int?,
    val focalLengthMm: Float?,
    val equivalent35mmMm: Float?
) {
    val isBackFacing: Boolean
        get() = lensFacing == CameraCharacteristics.LENS_FACING_BACK

    val isFrontFacing: Boolean
        get() = lensFacing == CameraCharacteristics.LENS_FACING_FRONT

    val lensLabel: String
        get() = when {
            !isBackFacing && isFrontFacing -> "FRONT"
            !isBackFacing -> "UNKNOWN FACING"
            equivalent35mmMm != null && equivalent35mmMm < 19f -> "ULTRA-WIDE"
            equivalent35mmMm != null && equivalent35mmMm < 32f -> "MAIN"
            equivalent35mmMm != null -> "TELEPHOTO"
            else -> "REAR CAMERA"
        }
}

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

internal data class CameraVendorKeyInfo(
    val cameraId: String,
    val characteristicsKeys: List<String>,
    val captureRequestKeys: List<String>,
    val captureResultKeys: List<String>,
    val sessionKeys: List<String>
) {
    val hasVendorKeys: Boolean
        get() = characteristicsKeys.isNotEmpty() ||
            captureRequestKeys.isNotEmpty() ||
            captureResultKeys.isNotEmpty() ||
            sessionKeys.isNotEmpty()
}

internal data class LensTopology(
    val logicalCameraId: String,
    val isLogicalMultiCamera: Boolean,
    val activePhysicalIdResultSupported: Boolean,
    val physicalLenses: List<PhysicalLensInfo>,
    val systemCameras: List<SystemCameraInfo>,
    val concurrentCameraIdSets: List<Set<String>>,
    val vendorKeyInfo: List<CameraVendorKeyInfo>
) {
    fun labelFor(physicalCameraId: String): String? =
        physicalLenses.firstOrNull { it.id == physicalCameraId }?.displayName

    val rearCameras: List<SystemCameraInfo>
        get() = systemCameras.filter { it.isBackFacing }

    fun ultraWideCamera(mainCameraId: String?): SystemCameraInfo? =
        rearCameras
            .filter { it.id != mainCameraId && it.equivalent35mmMm != null }
            .minByOrNull { it.equivalent35mmMm!! }

    fun toDiagnosticReport(
        activePhysicalCameraId: String?,
        minZoomRatio: Float?,
        maxZoomRatio: Float?,
        lensSwitchCount: Int
    ): String = buildString {
        appendLine("PremiumCamera lens diagnostics")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("Selected CameraX camera ID: $logicalCameraId")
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
        appendLine("System camera IDs:")
        systemCameras.forEach { item ->
            appendLine(
                "  ID ${item.id}: ${item.lensLabel}, " +
                    "facing=${item.lensFacing ?: "unknown"}, " +
                    "focal=${item.focalLengthMm ?: "unknown"}mm, " +
                    "35mm-equivalent=${item.equivalent35mmMm ?: "unknown"}mm"
            )
        }
        appendLine("Concurrent camera ID combinations:")
        if (concurrentCameraIdSets.isEmpty()) {
            appendLine("  none reported")
        } else {
            concurrentCameraIdSets.forEach { appendLine("  ${it.joinToString()}") }
        }
        appendLine("Samsung / vendor Camera2 metadata keys:")
        val exposedVendorKeys = vendorKeyInfo.filter { it.hasVendorKeys }
        if (exposedVendorKeys.isEmpty()) {
            appendLine("  none exposed through public Camera2 metadata")
        } else {
            exposedVendorKeys.forEach { item ->
                appendLine("  Camera ID ${item.cameraId}:")
                if (item.characteristicsKeys.isNotEmpty()) {
                    appendLine("    characteristics: ${item.characteristicsKeys.joinToString()}")
                }
                if (item.captureRequestKeys.isNotEmpty()) {
                    appendLine("    capture requests: ${item.captureRequestKeys.joinToString()}")
                }
                if (item.captureResultKeys.isNotEmpty()) {
                    appendLine("    capture results: ${item.captureResultKeys.joinToString()}")
                }
                if (item.sessionKeys.isNotEmpty()) {
                    appendLine("    session keys: ${item.sessionKeys.joinToString()}")
                }
            }
        }
        appendLine("Active physical camera ID: ${activePhysicalCameraId ?: "not reported"}")
        appendLine("Zoom range: ${minZoomRatio ?: "unknown"}x–${maxZoomRatio ?: "unknown"}x")
        appendLine("Observed logical lens switches: $lensSwitchCount")
    }
}

internal object LensTopologyInspector {
    fun inspectAll(context: Context): List<SystemCameraInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return manager.cameraIdList.mapNotNull { id ->
            runCatching {
                val characteristics = manager.getCameraCharacteristics(id)
                val focalLength = characteristics
                    .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.minOrNull()
                val sensorWidth = characteristics
                    .get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    ?.width
                val equivalent35mm = if (
                    focalLength != null && sensorWidth != null && sensorWidth > 0f
                ) {
                    focalLength * 36f / sensorWidth
                } else {
                    null
                }
                SystemCameraInfo(
                    id = id,
                    lensFacing = characteristics.get(CameraCharacteristics.LENS_FACING),
                    focalLengthMm = focalLength,
                    equivalent35mmMm = equivalent35mm
                )
            }.getOrNull()
        }
    }

    /**
     * Reads public Camera2 metadata for the selected CameraX camera and enumerates
     * independently addressable camera IDs. No additional camera device is opened.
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

        val physicalLenses = physicalIds.mapNotNull { physicalId ->
            runCatching {
                val physicalCharacteristics = manager.getCameraCharacteristics(physicalId)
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
                PhysicalLensInfo(physicalId, focalLength, equivalent35mm)
            }.getOrNull()
        }.sortedBy { it.equivalent35mmMm ?: Float.MAX_VALUE }

        val systemCameras = inspectAll(context)
        val vendorKeyInfo = manager.cameraIdList.mapNotNull { systemCameraId ->
            runCatching {
                val cameraCharacteristics = manager.getCameraCharacteristics(systemCameraId)
                fun vendorNames(names: List<String>): List<String> =
                    names.filterNot { it.startsWith("android.") }.distinct().sorted()

                CameraVendorKeyInfo(
                    cameraId = systemCameraId,
                    characteristicsKeys = vendorNames(
                        cameraCharacteristics.keys.map { it.name }
                    ),
                    captureRequestKeys = vendorNames(
                        cameraCharacteristics.availableCaptureRequestKeys.orEmpty()
                            .map { it.name }
                    ),
                    captureResultKeys = vendorNames(
                        cameraCharacteristics.availableCaptureResultKeys.orEmpty()
                            .map { it.name }
                    ),
                    sessionKeys = vendorNames(
                        cameraCharacteristics.availableSessionKeys.orEmpty()
                            .map { it.name }
                    )
                )
            }.getOrNull()
        }
        val concurrentSets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { manager.concurrentCameraIds.map { it.toSet() } }
                .getOrDefault(emptyList())
        } else {
            emptyList()
        }

        return LensTopology(
            logicalCameraId = cameraId,
            isLogicalMultiCamera = isLogicalMultiCamera,
            activePhysicalIdResultSupported = activePhysicalIdResultSupported,
            physicalLenses = physicalLenses,
            systemCameras = systemCameras,
            concurrentCameraIdSets = concurrentSets,
            vendorKeyInfo = vendorKeyInfo
        )
    }
}
