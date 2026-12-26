package com.codmrecorder.app.recorder

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

data class HardwareEncoderReport(
    val encoderName: String,
    val mimeType: String,
    val isHardwareAccelerated: Boolean,
    val supports4k30: Boolean,
    val supports4k60: Boolean,
    val maxSupportedWidth: Int,
    val maxSupportedHeight: Int,
    val max4kFps: Int
)

object DeviceEncoderCapabilities {

    fun inspectBestVideoEncoder(preferredMime: String = MediaFormat.MIMETYPE_VIDEO_HEVC): HardwareEncoderReport {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val candidates = list.codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(preferredMime, ignoreCase = true) }
        }

        // Prefer true hardware-accelerated encoders over software fallbacks (c2.android.*)
        val best = candidates.firstOrNull { isHardware(it) }
            ?: candidates.firstOrNull()
            ?: return fallbackLookup(preferredMime)

        return buildReport(best, preferredMime)
    }

    private fun fallbackLookup(failedMime: String): HardwareEncoderReport {
        val fallbackMime = if (failedMime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            MediaFormat.MIMETYPE_VIDEO_AVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        }
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val fallback = list.codecInfos.firstOrNull { info ->
            info.isEncoder &&
                info.supportedTypes.any { it.equals(fallbackMime, ignoreCase = true) } &&
                isHardware(info)
        } ?: list.codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(fallbackMime, ignoreCase = true) }
        }

        return if (fallback != null) {
            buildReport(fallback, fallbackMime)
        } else {
            HardwareEncoderReport(
                encoderName = "Unknown",
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
                isHardwareAccelerated = false,
                supports4k30 = false,
                supports4k60 = false,
                maxSupportedWidth = 1920,
                maxSupportedHeight = 1080,
                max4kFps = 0
            )
        }
    }

    private fun buildReport(info: MediaCodecInfo, mimeType: String): HardwareEncoderReport {
        val caps = info.getCapabilitiesForType(mimeType).videoCapabilities
        val supports4k30 = caps.areSizeAndRateSupported(3840, 2160, 30.0)
        val supports4k60 = caps.areSizeAndRateSupported(3840, 2160, 60.0)
        val max4kFps = if (caps.isSizeSupported(3840, 2160)) {
            caps.getSupportedFrameRatesFor(3840, 2160).upper.toInt()
        } else {
            0
        }

        return HardwareEncoderReport(
            encoderName = info.name,
            mimeType = mimeType,
            isHardwareAccelerated = isHardware(info),
            supports4k30 = supports4k30,
            supports4k60 = supports4k60,
            maxSupportedWidth = caps.supportedWidths.upper,
            maxSupportedHeight = caps.supportedHeights.upper,
            max4kFps = max4kFps
        )
    }

    private fun isHardware(info: MediaCodecInfo): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            info.isHardwareAccelerated
        } else {
            val name = info.name.lowercase()
            !name.startsWith("omx.google.") && !name.startsWith("c2.android.")
        }
    }
}
