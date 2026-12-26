package com.codmrecorder.app.model

import android.media.MediaFormat
import java.io.Serializable

enum class VideoResolution(val label: String, val longEdge: Int, val shortEdge: Int) {
    UHD_4K("4K UHD (2160p)", 3840, 2160),
    QHD_1440P("2K QHD (1440p)", 2560, 1440),
    FHD_1080P("1080p Full HD", 1920, 1080)
}

enum class VideoCodecOption(val label: String, val mimeType: String) {
    HEVC("H.265 / HEVC (Best for 4K)", MediaFormat.MIMETYPE_VIDEO_HEVC),
    AVC("H.264 / AVC (Max Compatibility)", MediaFormat.MIMETYPE_VIDEO_AVC)
}

enum class AudioCaptureMode(val label: String) {
    INTERNAL_GAME_ONLY("Internal Game Audio"),
    INTERNAL_AND_MIC("Internal + Mic"),
    MUTE("No Audio")
}

data class RecordingConfig(
    val resolution: VideoResolution = VideoResolution.UHD_4K,
    val fps: Int = 60,
    val bitrateMbps: Int = 40,
    val codec: VideoCodecOption = VideoCodecOption.HEVC,
    val audioMode: AudioCaptureMode = AudioCaptureMode.INTERNAL_GAME_ONLY,
    val landscapeLock: Boolean = true
) : Serializable {
    val bitrateBps: Int get() = bitrateMbps * 1_000_000

    /**
     * Aligns target dimensions to 16-pixel macroblock boundaries required by
     * Qualcomm/MediaTek/Exynos hardware video encoders.
     */
    fun alignedDimensions(screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
        val rawW = if (landscapeLock) resolution.longEdge else resolution.shortEdge
        val rawH = if (landscapeLock) resolution.shortEdge else resolution.longEdge

        // Preserve native aspect ratio when screen is wider than 16:9 (e.g. 20:9 gaming phones)
        val screenLong = maxOf(screenWidth, screenHeight).coerceAtLeast(1)
        val screenShort = minOf(screenWidth, screenHeight).coerceAtLeast(1)
        val screenAspect = screenLong.toFloat() / screenShort.toFloat()

        val targetW: Int
        val targetH: Int
        if (landscapeLock) {
            targetH = rawH
            targetW = (rawH * screenAspect).toInt().coerceAtMost(rawW)
        } else {
            targetW = rawW
            targetH = (rawW * screenAspect).toInt().coerceAtMost(rawH)
        }

        val alignedW = (targetW / 16) * 16
        val alignedH = (targetH / 16) * 16
        return Pair(alignedW.coerceAtLeast(1280), alignedH.coerceAtLeast(720))
    }
}

enum class RecordingPreset(val title: String, val subtitle: String, val config: RecordingConfig) {
    CODM_4K_ULTRA(
        title = "4K Ultra",
        subtitle = "2160p • 60 FPS • HEVC • 40 Mbps",
        config = RecordingConfig(
            resolution = VideoResolution.UHD_4K,
            fps = 60,
            bitrateMbps = 40,
            codec = VideoCodecOption.HEVC,
            audioMode = AudioCaptureMode.INTERNAL_GAME_ONLY,
            landscapeLock = true
        )
    ),
    CODM_2K_COMPETITIVE(
        title = "2K Ranked",
        subtitle = "1440p • 60 FPS • HEVC • 24 Mbps",
        config = RecordingConfig(
            resolution = VideoResolution.QHD_1440P,
            fps = 60,
            bitrateMbps = 24,
            codec = VideoCodecOption.HEVC,
            audioMode = AudioCaptureMode.INTERNAL_GAME_ONLY,
            landscapeLock = true
        )
    ),
    CODM_1080P_ESPORTS(
        title = "1080p Zero-Lag",
        subtitle = "1080p • 90 FPS • HEVC • 20 Mbps",
        config = RecordingConfig(
            resolution = VideoResolution.FHD_1080P,
            fps = 90,
            bitrateMbps = 20,
            codec = VideoCodecOption.HEVC,
            audioMode = AudioCaptureMode.INTERNAL_GAME_ONLY,
            landscapeLock = true
        )
    )
}
