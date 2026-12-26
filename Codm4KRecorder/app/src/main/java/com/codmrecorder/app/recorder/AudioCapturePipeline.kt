package com.codmrecorder.app.recorder

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import com.codmrecorder.app.model.AudioCaptureMode
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Captures internal CODM game audio via Android 10+ AudioPlaybackCapture
 * (and optionally mixes microphone input), encodes to 48kHz stereo AAC-LC,
 * and feeds encoded packets to the shared MediaMuxer callback.
 */
class AudioCapturePipeline(
    private val mediaProjection: MediaProjection,
    private val mode: AudioCaptureMode,
    private val onFormatChanged: (MediaFormat) -> Unit,
    private val onSampleEncoded: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
) {
    companion object {
        private const val TAG = "AudioCapturePipeline"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNEL_COUNT = 2
        private const val BITRATE = 192_000
        private const val CHUNK_SAMPLES = 1024
        private const val CHUNK_BYTES = CHUNK_SAMPLES * CHANNEL_COUNT * 2 // 16-bit stereo PCM
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var gameRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var audioEncoder: MediaCodec? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (mode == AudioCaptureMode.MUTE) return
        if (!running.compareAndSet(false, true)) return

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 4)

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        gameRecord = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf)
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .build()

        if (mode == AudioCaptureMode.INTERNAL_AND_MIC) {
            val micMinBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(CHUNK_BYTES * 2)

            micRecord = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(micMinBuf)
                .build()
        }

        val encFormat = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            SAMPLE_RATE,
            CHANNEL_COUNT
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_BYTES * 2)
        }

        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        gameRecord?.startRecording()
        micRecord?.startRecording()

        workerThread = Thread(::captureLoop, "CodmAudioCapture").apply {
            start()
        }
    }

    private fun captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val encoder = audioEncoder ?: return
        val game = gameRecord ?: return
        val mic = micRecord

        val gamePcm = ShortArray(CHUNK_SAMPLES * CHANNEL_COUNT)
        val micPcm = if (mic != null) ShortArray(CHUNK_SAMPLES) else null
        val byteScratch = ByteArray(CHUNK_BYTES)
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            while (running.get()) {
                val readShorts = game.read(gamePcm, 0, gamePcm.size)
                if (readShorts <= 0) continue

                if (mic != null && micPcm != null) {
                    val micRead = mic.read(micPcm, 0, min(micPcm.size, readShorts / CHANNEL_COUNT))
                    if (micRead > 0) {
                        for (i in 0 until micRead) {
                            val m = micPcm[i].toInt()
                            val idxL = i * 2
                            val idxR = idxL + 1
                            if (idxR < readShorts) {
                                gamePcm[idxL] = (gamePcm[idxL].toInt() + m)
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    .toShort()
                                gamePcm[idxR] = (gamePcm[idxR].toInt() + m)
                                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    .toShort()
                            }
                        }
                    }
                }

                val bytesToWrite = readShorts * 2
                for (i in 0 until readShorts) {
                    val s = gamePcm[i].toInt()
                    byteScratch[i * 2] = (s and 0xFF).toByte()
                    byteScratch[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
                }

                val inputIndex = encoder.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex)
                    inputBuffer?.clear()
                    inputBuffer?.put(byteScratch, 0, bytesToWrite)
                    val ptsUs = System.nanoTime() / 1_000L
                    encoder.queueInputBuffer(inputIndex, 0, bytesToWrite, ptsUs, 0)
                }

                drainEncoder(encoder, bufferInfo, endOfStream = false)
            }

            // Signal EOS cleanly
            val eosIndex = encoder.dequeueInputBuffer(10_000)
            if (eosIndex >= 0) {
                encoder.queueInputBuffer(
                    eosIndex,
                    0,
                    0,
                    System.nanoTime() / 1_000L,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainEncoder(encoder, bufferInfo, endOfStream = true)
        } catch (t: Throwable) {
            Log.e(TAG, "Audio capture error", t)
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        endOfStream: Boolean
    ) {
        while (true) {
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onFormatChanged(encoder.outputFormat)
                }
                outIndex >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outIndex)
                    if (encodedData != null &&
                        bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        onSampleEncoded(encodedData, bufferInfo)
                    }
                    encoder.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try {
            workerThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        workerThread = null

        runCatching { gameRecord?.stop() }
        runCatching { gameRecord?.release() }
        gameRecord = null

        runCatching { micRecord?.stop() }
        runCatching { micRecord?.release() }
        micRecord = null

        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null
    }
}
