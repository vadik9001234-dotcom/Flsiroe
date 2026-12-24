package com.example.screenrec

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.roundToInt

data class CaptureProfile(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val label: String
)

/**
 * Собирает только те режимы записи (разрешение + FPS),
 * которые реально поддерживает аппаратный H.264-энкодер этого устройства.
 */
object CaptureProfiles {

    private val shortSides = listOf("720p" to 720, "1080p" to 1080, "1440p" to 1440, "4K" to 2160)
    private val fpsOptions = listOf(60, 90, 120)
    private const val MIME = "video/avc"

    fun supportedProfiles(context: Context): List<CaptureProfile> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        val screenShort = minOf(metrics.widthPixels, metrics.heightPixels)

        val caps = encoderCaps() ?: return emptyList()
        val result = mutableListOf<CaptureProfile>()

        for ((name, shortSide) in shortSides) {
            // Растягивать экран до большего разрешения бессмысленно, такие режимы пропускаем
            if (shortSide > screenShort) continue
            val (w, h) = dimensionsFor(metrics.widthPixels, metrics.heightPixels, shortSide)
            for (fps in fpsOptions) {
                if (caps.areSizeAndRateSupported(w, h, fps.toDouble())) {
                    result += CaptureProfile(
                        width = w,
                        height = h,
                        fps = fps,
                        bitrate = bitrateFor(w, h, fps),
                        label = "$name · $fps fps"
                    )
                }
            }
        }
        return result
    }

    fun dimensionsFor(screenW: Int, screenH: Int, shortSide: Int): Pair<Int, Int> {
        val scale = shortSide.toDouble() / minOf(screenW, screenH)
        return evenize(screenW * scale) to evenize(screenH * scale)
    }

    fun bitrateFor(w: Int, h: Int, fps: Int): Int =
        (w.toLong() * h * fps * 0.12).toInt().coerceIn(6_000_000, 80_000_000)

    private fun evenize(v: Double): Int = (v.roundToInt() / 2) * 2

    private fun encoderCaps(): MediaCodecInfo.VideoCapabilities? {
        val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
        } ?: return null
        return codec.getCapabilitiesForType(MIME).videoCapabilities
    }
}
