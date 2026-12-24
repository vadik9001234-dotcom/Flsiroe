package com.example.screenrec

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

object Trimmer {

    /**
     * Вырезает отрезок [startMs, endMs] из [input] в [output] без перекодирования.
     * Начало сдвигается назад до ближайшего ключевого кадра, поэтому обрезка
     * может захватить немного раньше заданного момента.
     */
    fun trim(input: File, output: File, startMs: Long, endMs: Long) {
        require(endMs > startMs) { "Конец должен быть позже начала" }

        val extractor = MediaExtractor()
        extractor.setDataSource(input.absolutePath)
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        try {
            val outTrackOf = HashMap<Int, Int>()
            val audioTracks = HashSet<Int>()
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    outTrackOf[i] = muxer.addTrack(format)
                    if (mime.startsWith("audio/")) audioTracks += i
                }
            }

            val startUs = startMs * 1000
            val endUs = endMs * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val buffer = ByteBuffer.allocate(8 shl 20)
            val info = MediaCodec.BufferInfo()
            var baseUs = -1L

            muxer.start()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break

                val track = extractor.sampleTrackIndex
                val t = extractor.sampleTime
                if (baseUs < 0) baseUs = t
                if (t > endUs) break

                val outTrack = outTrackOf[track]
                val isAudio = track in audioTracks
                // Аудио до начала выреза не нужно; видео берём с ключевого кадра
                if (outTrack != null && !(isAudio && t < startUs)) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = t - baseUs
                    val sync = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    info.flags = if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(outTrack, buffer, info)
                }
                extractor.advance()
            }
            muxer.stop()
        } finally {
            muxer.release()
            extractor.release()
        }
    }
}
