package com.codmrecorder.app.recorder

import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import com.codmrecorder.app.model.AudioCaptureMode
import com.codmrecorder.app.model.RecordingConfig
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy hardware encoding pipeline:
 * VirtualDisplay -> MediaCodec Input Surface (Hardware HEVC/AVC) -> MediaMuxer -> MediaStore MP4.
 *
 * Because frames stay entirely in GPU/video-hardware memory without CPU readbacks,
 * CODM frame pacing remains smooth even at 4K 60fps on capable SoCs.
 */
class HardwareEncoderPipeline(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    private val config: RecordingConfig,
    private val screenWidth: Int,
    private val screenHeight: Int,
    private val screenDensityDpi: Int
) {
    companion object {
        private const val TAG = "HardwareEncoderPipeline"
    }

    private val running = AtomicBoolean(false)
    private val muxerLock = Any()

    private var videoEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var audioPipeline: AudioCapturePipeline? = null

    private var muxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var videoThread: Thread? = null

    private val expectsAudio: Boolean
        get() = config.audioMode != AudioCaptureMode.MUTE

    fun start(): Uri {
        if (!running.compareAndSet(false, true)) {
            return outputUri ?: Uri.EMPTY
        }

        val (targetW, targetH) = config.alignedDimensions(screenWidth, screenHeight)
        val report = DeviceEncoderCapabilities.inspectBestVideoEncoder(config.codec.mimeType)
        val activeMime = report.mimeType

        val videoFormat = MediaFormat.createVideoFormat(activeMime, targetW, targetH).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
            // Realtime priority & operating rate tell the SoC video DSP to minimize latency
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, config.fps)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            if (activeMime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                )
            } else {
                setInteger(
                    MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                )
            }
        }

        val uri = createMediaStoreVideoUri(targetW, targetH)
        outputUri = uri
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: error("Could not open MediaStore file descriptor for recording.")
        outputPfd = pfd
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val encoder = if (report.encoderName != "Unknown") {
            MediaCodec.createByCodecName(report.encoderName)
        } else {
            MediaCodec.createEncoderByType(activeMime)
        }
        encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = encoder.createInputSurface()
        encoder.start()

        videoEncoder = encoder
        inputSurface = surface

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "Codm4KVirtualDisplay",
            targetW,
            targetH,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        if (expectsAudio) {
            audioPipeline = AudioCapturePipeline(
                mediaProjection = mediaProjection,
                mode = config.audioMode,
                onFormatChanged = { audioFmt ->
                    synchronized(muxerLock) {
                        if (audioTrackIndex == -1 && muxer != null) {
                            audioTrackIndex = muxer!!.addTrack(audioFmt)
                            maybeStartMuxerLocked()
                        }
                    }
                },
                onSampleEncoded = { buf, info ->
                    writeSampleSafely(isVideo = false, buffer = buf, info = info)
                }
            ).also { it.start() }
        }

        videoThread = Thread(::drainVideoLoop, "CodmVideoDrain").apply { start() }
        return uri
    }

    private fun drainVideoLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        val encoder = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            while (running.get()) {
                val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (videoTrackIndex == -1 && muxer != null) {
                                videoTrackIndex = muxer!!.addTrack(encoder.outputFormat)
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        val encoded = encoder.getOutputBuffer(outIndex)
                        if (encoded != null &&
                            bufferInfo.size > 0 &&
                            (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            encoded.position(bufferInfo.offset)
                            encoded.limit(bufferInfo.offset + bufferInfo.size)
                            writeSampleSafely(isVideo = true, buffer = encoded, info = bufferInfo)
                        }
                        encoder.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Video drain error", t)
        }
    }

    private fun maybeStartMuxerLocked() {
        if (muxerStarted) return
        val videoReady = videoTrackIndex >= 0
        val audioReady = !expectsAudio || audioTrackIndex >= 0
        if (videoReady && audioReady) {
            muxer?.start()
            muxerStarted = true
        }
    }

    private fun writeSampleSafely(
        isVideo: Boolean,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        synchronized(muxerLock) {
            if (!muxerStarted) return
            val trackIndex = if (isVideo) videoTrackIndex else audioTrackIndex
            if (trackIndex < 0) return
            try {
                muxer?.writeSampleData(trackIndex, buffer, info)
            } catch (t: Throwable) {
                Log.w(TAG, "Muxer write skipped: ${t.message}")
            }
        }
    }

    fun stop(): Uri? {
        if (!running.compareAndSet(true, false)) return outputUri

        runCatching { videoEncoder?.signalEndOfInputStream() }
        audioPipeline?.stop()
        audioPipeline = null

        try {
            videoThread?.join(2000)
        } catch (_: InterruptedException) {
        }
        videoThread = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { inputSurface?.release() }
        inputSurface = null

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        runCatching { outputPfd?.close() }
        outputPfd = null

        outputUri?.let { markMediaStoreReady(it) }
        return outputUri
    }

    private fun createMediaStoreVideoUri(width: Int, height: Int): Uri {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "CODM_${height}p_${config.fps}fps_$timestamp.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/CODM_Recordings")
            put(MediaStore.Video.Media.WIDTH, width)
            put(MediaStore.Video.Media.HEIGHT, height)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Unable to create MediaStore entry.")
    }

    private fun markMediaStoreReady(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }
        runCatching { context.contentResolver.update(uri, values, null, null) }
    }
}
