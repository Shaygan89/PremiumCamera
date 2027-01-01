package com.example.premiumcamera.camera

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Owns the MP4 timeline independently of Camera2 device/session lifetime.
 * The GL renderer writes frames to [inputSurface]; camera switches never touch this codec.
 */
internal class EncodedMediaSession(
    context: Context,
    includeAudio: Boolean,
    private val width: Int = 1920,
    private val height: Int = 1080,
    private val frameRate: Int = 30,
    private val videoBitRate: Int = 12_000_000,
    orientationHint: Int = 90
) : AutoCloseable {

    companion object {
        private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val AUDIO_MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_CHANNELS = 1
        private const val AUDIO_BIT_RATE = 128_000
        private const val AUDIO_BYTES_PER_SAMPLE = 2
        private const val CODEC_TIMEOUT_US = 10_000L
        private const val JOIN_TIMEOUT_MS = 8_000L
    }

    private val resolver: ContentResolver = context.applicationContext.contentResolver
    val outputUri: Uri = createPendingVideo(resolver)

    private val descriptor: ParcelFileDescriptor
    private val muxer: MediaMuxer
    private val coordinator: MuxerCoordinator

    private val videoCodec: MediaCodec
    private val audioCodec: MediaCodec?
    private val audioRecord: AudioRecord?
    val inputSurface: android.view.Surface

    private val started = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val videoEos = CountDownLatch(1)
    private val audioEos: CountDownLatch

    private var videoDrainThread: Thread? = null
    private var audioWorkerThread: Thread? = null
    private var audioFramesSubmitted = 0L
    private var audioStartPtsUs: Long? = null
    @Volatile private var recordingStartNs = 0L
    @Volatile private var workerFailure: Throwable? = null

    init {
        audioEos = CountDownLatch(if (includeAudio) 1 else 0)
        var openedDescriptor: ParcelFileDescriptor? = null
        var openedMuxer: MediaMuxer? = null
        var openedVideoCodec: MediaCodec? = null
        var openedAudioCodec: MediaCodec? = null
        var openedAudioRecord: AudioRecord? = null
        var openedInputSurface: android.view.Surface? = null

        try {
            openedDescriptor = resolver.openFileDescriptor(outputUri, "w")
                ?: throw IOException("Could not open the output video file.")
            openedMuxer = MediaMuxer(
                openedDescriptor.fileDescriptor,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            require(orientationHint in setOf(0, 90, 180, 270))
            openedMuxer.setOrientationHint(orientationHint)

            val videoFormat = MediaFormat.createVideoFormat(VIDEO_MIME, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, videoBitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
            }
            openedVideoCodec = MediaCodec.createEncoderByType(VIDEO_MIME)
            openedVideoCodec.configure(
                videoFormat,
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            openedInputSurface = openedVideoCodec.createInputSurface()

            if (includeAudio) {
                val minBuffer = AudioRecord.getMinBufferSize(
                    AUDIO_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuffer <= 0) {
                    throw IOException("The microphone input format is not supported.")
                }

                val pcmBufferBytes = maxOf(minBuffer * 2, 16_384)
                openedAudioRecord = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(AUDIO_SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(pcmBufferBytes)
                    .build()

                if (openedAudioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    throw IOException("The microphone recorder could not be initialized.")
                }

                val audioFormat = MediaFormat.createAudioFormat(
                    AUDIO_MIME,
                    AUDIO_SAMPLE_RATE,
                    AUDIO_CHANNELS
                ).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, pcmBufferBytes)
                }
                openedAudioCodec = MediaCodec.createEncoderByType(AUDIO_MIME)
                openedAudioCodec.configure(
                    audioFormat,
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            }
        } catch (error: Throwable) {
            runCatching { openedAudioRecord?.release() }
            runCatching { openedAudioCodec?.release() }
            runCatching { openedInputSurface?.release() }
            runCatching { openedVideoCodec?.release() }
            runCatching { openedMuxer?.release() }
            runCatching { openedDescriptor?.close() }
            deletePendingVideo(resolver, outputUri)
            throw error
        }

        descriptor = requireNotNull(openedDescriptor)
        muxer = requireNotNull(openedMuxer)
        videoCodec = requireNotNull(openedVideoCodec)
        audioCodec = openedAudioCodec
        audioRecord = openedAudioRecord
        inputSurface = requireNotNull(openedInputSurface)
        coordinator = MuxerCoordinator(muxer, if (includeAudio) 2 else 1)
    }

    fun start() {
        check(started.compareAndSet(false, true)) { "Recording has already started." }
        try {
            videoCodec.start()
            audioCodec?.start()
            recordingStartNs = SystemClock.elapsedRealtimeNanos()
            audioRecord?.startRecording()

            videoDrainThread = thread(name = "PremiumCamera-VideoDrain", isDaemon = true) {
                drainVideoOutput()
            }
            if (audioCodec != null && audioRecord != null) {
                audioWorkerThread = thread(name = "PremiumCamera-AudioCodec", isDaemon = true) {
                    runAudioPipeline()
                }
            }
        } catch (error: Throwable) {
            workerFailure = error
            stopping.set(true)
            releaseCodecs()
            abortOutput()
            throw error
        }
    }

    /**
     * Call after the GL renderer has stopped submitting frames.
     * This method blocks; invoke it on a worker thread, never on the UI thread.
     */
    fun stopAndFinalize(): Uri {
        check(started.get()) { "Recording has not started." }
        if (!finished.compareAndSet(false, true)) return outputUri

        stopping.set(true)
        // Stop AudioRecord from the caller thread so a blocking read in the audio
        // worker is released and the worker can queue AAC end-of-stream.
        runCatching { audioRecord?.stop() }
        runCatching { videoCodec.signalEndOfInputStream() }
            .onFailure { workerFailure = workerFailure ?: it }

        audioWorkerThread?.join(JOIN_TIMEOUT_MS)
        videoDrainThread?.join(JOIN_TIMEOUT_MS)

        if (videoDrainThread?.isAlive == true || audioWorkerThread?.isAlive == true) {
            workerFailure = workerFailure ?: IOException("The media encoders did not finish in time.")
        }

        val failure = workerFailure
        if (failure != null) {
            releaseCodecs()
            abortOutput()
            throw IOException("Video encoding failed: " + failure.message, failure)
        }

        if (!videoEos.await(1, TimeUnit.SECONDS) ||
            (audioCodec != null && !audioEos.await(1, TimeUnit.SECONDS))
        ) {
            releaseCodecs()
            abortOutput()
            throw IOException("The encoded video did not finish cleanly.")
        }

        try {
            coordinator.finish()
            releaseCodecs()
            resolver.update(
                outputUri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null
            )
            descriptor.close()
            return outputUri
        } catch (error: Throwable) {
            releaseCodecs()
            abortOutput()
            throw error
        }
    }

    private fun drainVideoOutput() {
        val info = MediaCodec.BufferInfo()
        try {
            var reachedEos = false
            while (!reachedEos) {
                val index = videoCodec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                        coordinator.addFormat(Track.VIDEO, videoCodec.outputFormat)
                    index >= 0 -> {
                        val isEos =
                            (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        writeOutput(videoCodec, index, info, Track.VIDEO)
                        videoCodec.releaseOutputBuffer(index, false)
                        reachedEos = isEos
                    }
                }
            }
        } catch (error: Throwable) {
            workerFailure = workerFailure ?: error
        } finally {
            videoEos.countDown()
        }
    }

    private fun runAudioPipeline() {
        val codec = requireNotNull(audioCodec)
        val recorder = requireNotNull(audioRecord)
        val info = MediaCodec.BufferInfo()
        var eosQueued = false
        var reachedEos = false

        try {
            while (!reachedEos) {
                if (!stopping.get() && !eosQueued) {
                    feedAudioInput(codec, recorder)
                } else if (!eosQueued) {
                    runCatching { recorder.stop() }
                    queueAudioEndOfStream(codec)
                    eosQueued = true
                    runCatching { recorder.release() }
                }

                val index = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (stopping.get()) SystemClock.sleep(2)
                    }
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                        coordinator.addFormat(Track.AUDIO, codec.outputFormat)
                    index >= 0 -> {
                        val isEos =
                            (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        writeOutput(codec, index, info, Track.AUDIO)
                        codec.releaseOutputBuffer(index, false)
                        reachedEos = isEos
                    }
                }
            }
        } catch (error: Throwable) {
            workerFailure = workerFailure ?: error
        } finally {
            audioEos.countDown()
            runCatching { recorder.release() }
        }
    }

    private fun feedAudioInput(codec: MediaCodec, recorder: AudioRecord) {
        val inputIndex = codec.dequeueInputBuffer(0)
        if (inputIndex < 0) return

        val input = codec.getInputBuffer(inputIndex)
        if (input == null) {
            codec.queueInputBuffer(inputIndex, 0, 0, 0, 0)
            return
        }

        input.clear()
        val bytesRead = recorder.read(
            input,
            input.remaining(),
            AudioRecord.READ_BLOCKING
        )

        if (bytesRead > 0) {
            val frames = bytesRead / AUDIO_BYTES_PER_SAMPLE
            val durationUs = frames * 1_000_000L / AUDIO_SAMPLE_RATE
            val firstSamplePtsUs = audioStartPtsUs ?: (
                ((SystemClock.elapsedRealtimeNanos() - recordingStartNs) / 1_000L) -
                    durationUs
                ).coerceAtLeast(0L).also { audioStartPtsUs = it }
            val ptsUs = firstSamplePtsUs +
                audioFramesSubmitted * 1_000_000L / AUDIO_SAMPLE_RATE
            codec.queueInputBuffer(inputIndex, 0, bytesRead, ptsUs, 0)
            audioFramesSubmitted += frames
        } else {
            codec.queueInputBuffer(
                inputIndex,
                0,
                0,
                audioStartPtsUs ?: (
                    (SystemClock.elapsedRealtimeNanos() - recordingStartNs) / 1_000L
                    ).coerceAtLeast(0L),
                0
            )
            if (bytesRead < 0 && !stopping.get()) {
                throw IOException("Microphone capture failed (" + bytesRead + ").")
            }
            if (bytesRead == 0) SystemClock.sleep(2)
        }
    }

    private fun queueAudioEndOfStream(codec: MediaCodec) {
        val deadline = SystemClock.elapsedRealtime() + 2_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
            if (index >= 0) {
                codec.queueInputBuffer(
                    index,
                    0,
                    0,
                    (audioStartPtsUs ?: 0L) +
                        audioFramesSubmitted * 1_000_000L / AUDIO_SAMPLE_RATE,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
                return
            }
        }
        throw IOException("Could not finish the microphone encoder.")
    }

    private fun writeOutput(
        codec: MediaCodec,
        index: Int,
        info: MediaCodec.BufferInfo,
        track: Track
    ) {
        if (
            info.size <= 0 ||
            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
        ) return

        val output = codec.getOutputBuffer(index) ?: return
        val packet = output.duplicate().apply {
            position(info.offset)
            limit(info.offset + info.size)
        }
        val bytes = ByteArray(packet.remaining())
        packet.get(bytes)
        coordinator.writeSample(track, bytes, info.presentationTimeUs, info.flags)
    }

    private fun releaseCodecs() {
        runCatching { audioRecord?.release() }
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        runCatching { videoCodec.stop() }
        runCatching { videoCodec.release() }
        runCatching { inputSurface.release() }
    }

    private fun abortOutput() {
        runCatching { coordinator.abort() }
        runCatching { descriptor.close() }
        deletePendingVideo(resolver, outputUri)
    }

    override fun close() {
        if (!finished.get()) {
            stopping.set(true)
            runCatching { videoCodec.signalEndOfInputStream() }
            runCatching { audioRecord?.stop() }
            runCatching { audioRecord?.release() }
            runCatching { audioWorkerThread?.join(1_000) }
            runCatching { videoDrainThread?.join(1_000) }
            releaseCodecs()
            abortOutput()
            finished.set(true)
        }
    }

    private enum class Track { VIDEO, AUDIO }

    private data class PendingPacket(
        val track: Track,
        val bytes: ByteArray,
        val ptsUs: Long,
        val flags: Int
    )

    /** The only object allowed to access MediaMuxer after construction. */
    private class MuxerCoordinator(
        private val muxer: MediaMuxer,
        private val expectedTracks: Int
    ) {
        private val lock = Any()
        private val pending = ArrayList<PendingPacket>()
        private var videoTrack = -1
        private var audioTrack = -1
        private var started = false
        private var closed = false

        fun addFormat(track: Track, format: MediaFormat) = synchronized(lock) {
            check(!closed) { "The muxer is already closed." }
            when (track) {
                Track.VIDEO -> {
                    check(videoTrack < 0) { "The video format changed unexpectedly." }
                    videoTrack = muxer.addTrack(format)
                }
                Track.AUDIO -> {
                    check(audioTrack < 0) { "The audio format changed unexpectedly." }
                    audioTrack = muxer.addTrack(format)
                }
            }
            maybeStart()
        }

        fun writeSample(
            track: Track,
            data: ByteArray,
            presentationTimeUs: Long,
            flags: Int
        ) = synchronized(lock) {
            check(!closed) { "The muxer is already closed." }
            val packet = PendingPacket(track, data, presentationTimeUs, flags)
            if (!started) pending += packet else write(packet)
        }

        private fun maybeStart() {
            val ready = videoTrack >= 0 && (expectedTracks == 1 || audioTrack >= 0)
            if (!started && ready) {
                muxer.start()
                started = true
                pending.sortBy { it.ptsUs }
                pending.forEach(::write)
                pending.clear()
            }
        }

        private fun write(packet: PendingPacket) {
            val index = when (packet.track) {
                Track.VIDEO -> videoTrack
                Track.AUDIO -> audioTrack
            }
            check(index >= 0) { "An encoded sample arrived before its track format." }
            val buffer = ByteBuffer.wrap(packet.bytes)
            val info = MediaCodec.BufferInfo().apply {
                set(0, packet.bytes.size, packet.ptsUs, packet.flags)
            }
            muxer.writeSampleData(index, buffer, info)
        }

        fun finish() = synchronized(lock) {
            check(!closed) { "The muxer is already closed." }
            check(started) { "The muxer never received all required track formats." }
            check(pending.isEmpty()) { "Unwritten encoded samples remain." }
            muxer.stop()
            muxer.release()
            closed = true
        }

        fun abort() = synchronized(lock) {
            if (closed) return
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            pending.clear()
            closed = true
        }
    }
}

private fun createPendingVideo(resolver: ContentResolver): Uri {
    val values = ContentValues().apply {
        put(
            MediaStore.MediaColumns.DISPLAY_NAME,
            "PremiumCamera_" + System.currentTimeMillis() + ".mp4"
        )
        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
        put(
            MediaStore.MediaColumns.RELATIVE_PATH,
            Environment.DIRECTORY_MOVIES + "/PremiumCamera"
        )
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    return resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("Could not create the output video file.")
}

private fun deletePendingVideo(resolver: ContentResolver, uri: Uri) {
    runCatching { resolver.delete(uri, null, null) }
}
