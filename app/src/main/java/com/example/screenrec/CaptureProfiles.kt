package com.example.screenrec

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.roundToInt

/** Режим записи: высота короткой стороны кадра и FPS. Ширину задаёт ориентация экрана. */
data class CaptureProfile(
    val shortSide: Int,
    val fps: Int,
    val label: String
)

/**
 * Собирает режимы записи, которые энкодер тянет и в альбомной, и в книжной ориентации,
 * потому что запись переворачивается вместе с экраном.
 */
object CaptureProfiles {

    private val shortSides = listOf("720p" to 720, "1080p" to 1080, "1440p" to 1440, "4K" to 2160)
    private val fpsOptions = listOf(60, 90, 120)
    private const val MIME = "video/avc"

    fun supportedProfiles(context: Context): List<CaptureProfile> {
        val (natShort, natLong) = naturalSize(context)
        val caps = encoderCaps() ?: return emptyList()
        val result = mutableListOf<CaptureProfile>()

        for ((name, shortSide) in shortSides) {
            // Растягивать экран до большего разрешения бессмысленно
            if (shortSide > natShort) continue
            val (lw, lh) = sizeFor(natShort, natLong, shortSide, landscape = true)
            val (pw, ph) = sizeFor(natShort, natLong, shortSide, landscape = false)
            for (fps in fpsOptions) {
                val ok = caps.areSizeAndRateSupported(lw, lh, fps.toDouble()) &&
                    caps.areSizeAndRateSupported(pw, ph, fps.toDouble())
                if (ok) result += CaptureProfile(shortSide, fps, "$name · $fps fps")
            }
        }
        return result
    }

    /** Размер кадра под текущую ориентацию экрана. */
    fun sizeForCurrentDisplay(context: Context, shortSide: Int): Pair<Int, Int> {
        val (natShort, natLong) = naturalSize(context)
        return sizeFor(natShort, natLong, shortSide, landscape = isLandscape(context))
    }

    fun isLandscape(context: Context): Boolean {
        val m = displayMetrics(context)
        return m.widthPixels > m.heightPixels
    }

    fun bitrateFor(w: Int, h: Int, fps: Int): Int =
        (w.toLong() * h * fps * 0.12).toInt().coerceIn(6_000_000, 80_000_000)

    private fun sizeFor(natShort: Int, natLong: Int, shortSide: Int, landscape: Boolean): Pair<Int, Int> {
        val long = evenize(natLong.toDouble() * shortSide / natShort)
        return if (landscape) long to shortSide else shortSide to long
    }

    private fun naturalSize(context: Context): Pair<Int, Int> {
        val m = displayMetrics(context)
        return minOf(m.widthPixels, m.heightPixels) to maxOf(m.widthPixels, m.heightPixels)
    }

    private fun displayMetrics(context: Context): DisplayMetrics {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private fun evenize(v: Double): Int = (v.roundToInt() / 2) * 2

    private fun encoderCaps(): MediaCodecInfo.VideoCapabilities? {
        val codec = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
        } ?: return null
        return codec.getCapabilitiesForType(MIME).videoCapabilities
    }
}
