package com.example.screenrec

import java.util.Locale

data class Caption(val startMs: Long, val endMs: Long, val text: String)

object Captions {

    /** Формат SubRip (.srt), который понимают большинство видеоплееров. */
    fun toSrt(captions: List<Caption>): String = buildString {
        captions.sortedBy { it.startMs }.forEachIndexed { index, caption ->
            append(index + 1).append('\n')
            append(time(caption.startMs)).append(" --> ").append(time(caption.endMs)).append('\n')
            append(caption.text).append("\n\n")
        }
    }

    private fun time(ms: Long): String = String.format(
        Locale.US,
        "%02d:%02d:%02d,%03d",
        ms / 3_600_000,
        ms / 60_000 % 60,
        ms / 1000 % 60,
        ms % 1000
    )
}
