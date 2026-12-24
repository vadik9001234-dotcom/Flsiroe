package com.example.screenrec

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Запись экрана и звука.
 *  Видео: VirtualDisplay -> Surface -> MediaCodec (H.264).
 *  Звук: AudioPlaybackCapture (звук игры) и/или микрофон, смешиваются -> MediaCodec (AAC).
 *  Оба потока пишутся в один MP4 через MediaMuxer.
 *
 * Метки времени видео приходят от системы (монотонные часы), аудио считается от того же старта.
 */
class CaptureEngine(
    private val context: Context,
    private val projection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val wantGameAudio: Boolean,
    private val wantMic: Boolean,
    private val output: File
) {
    @Volatile
    private var running = false

    private val lock = Any()
    private val originUs = System.nanoTime() / 1000

    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var audioEnabled = false
    private var muxerStarted = false
    private var videoStarted = false

    private var videoCodec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var audioCodec: MediaCodec? = null
    private var gameRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    fun start() {
        running = true
        muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        val audioAllowed = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (audioAllowed && wantGameAudio) gameRecord = runCatching { createGameRecord() }.getOrNull()
        if (audioAllowed && wantMic) micRecord = runCatching { createMicRecord() }.getOrNull()
        audioEnabled = gameRecord != null || micRecord != null

        // Видео: энкодер отдаёт Surface, на него VirtualDisplay рисует экран
        val videoFormat = MediaFormat.createVideoFormat(MIME_VIDEO, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val videoEncoder = MediaCodec.createEncoderByType(MIME_VIDEO)
        videoEncoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = videoEncoder.createInputSurface()
        videoEncoder.start()
        videoCodec = videoEncoder
        inputSurface = surface
        virtualDisplay = projection.createVirtualDisplay(
            "ScreenRec",
            width,
            height,
            context.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            null
        )

        if (audioEnabled) {
            val audioFormat = MediaFormat.createAudioFormat(MIME_AUDIO, SAMPLE_RATE, CHANNELS).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val audioEncoder = MediaCodec.createEncoderByType(MIME_AUDIO)
            audioEncoder.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            audioEncoder.start()
            audioCodec = audioEncoder
            gameRecord?.startRecording()
            micRecord?.startRecording()
            audioThread = Thread { runAudio(audioEncoder) }.also { it.start() }
        }

        videoThread = Thread { runVideo(videoEncoder) }.also { it.start() }
    }

    fun stop() {
        running = false
        // Останавливаем захват, чтобы потоки не зависли в read()
        runCatching { gameRecord?.stop() }
        runCatching { micRecord?.stop() }
        runCatching { virtualDisplay?.release() }
        audioThread?.join(3_000)
        videoThread?.join(3_000)

        runCatching { gameRecord?.release() }
        runCatching { micRecord?.release() }
        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        runCatching { inputSurface?.release() }

        synchronized(lock) {
            muxer?.let { m ->
                if (muxerStarted) runCatching { m.stop() }
                runCatching { m.release() }
            }
            muxer = null
        }
    }

    private fun runVideo(encoder: MediaCodec) {
        try {
            while (running) drain(encoder, isVideo = true, timeoutUs = 10_000)
            // Экран остановлен: говорим энкодеру, что кадров больше не будет, и дочитываем хвост
            encoder.signalEndOfInputStream()
            for (i in 0 until 100) {
                if (drain(encoder, isVideo = true, timeoutUs = 50_000)) break
            }
        } catch (e: Exception) {
            running = false
        }
    }

    private fun runAudio(encoder: MediaCodec) {
        try {
            val game = gameRecord
            val mic = micRecord
            val gameBuf = ShortArray(FRAMES * CHANNELS)
            val micBuf = ShortArray(FRAMES)
            val pcm = ShortArray(FRAMES * CHANNELS)
            val startUs = (System.nanoTime() / 1000 - originUs).coerceAtLeast(0L)
            var frames = 0L

            while (running) {
                if (game != null && game.read(gameBuf, 0, gameBuf.size) <= 0) break
                if (mic != null && mic.read(micBuf, 0, micBuf.size) <= 0) break
                mix(game != null, mic != null, gameBuf, micBuf, pcm)
                feedAudio(encoder, pcm, startUs + frames * 1_000_000L / SAMPLE_RATE, endOfStream = false)
                frames += FRAMES
                drain(encoder, isVideo = false, timeoutUs = 0)
            }

            feedAudio(encoder, ShortArray(0), startUs + frames * 1_000_000L / SAMPLE_RATE, endOfStream = true)
            for (i in 0 until 50) {
                if (drain(encoder, isVideo = false, timeoutUs = 50_000)) break
            }
        } catch (e: Exception) {
            running = false
        }
    }

    /** Сводит игровой звук (стерео) и микрофон (моно) в одно стерео-окно. */
    private fun mix(useGame: Boolean, useMic: Boolean, game: ShortArray, mic: ShortArray, out: ShortArray) {
        for (f in 0 until FRAMES) {
            var left = 0
            var right = 0
            if (useGame) {
                left += game[2 * f]
                right += game[2 * f + 1]
            }
            if (useMic) {
                val m = mic[f].toInt()
                left += m
                right += m
            }
            out[2 * f] = left.coerceIn(-32768, 32767).toShort()
            out[2 * f + 1] = right.coerceIn(-32768, 32767).toShort()
        }
    }

    private fun feedAudio(encoder: MediaCodec, pcm: ShortArray, ptsUs: Long, endOfStream: Boolean) {
        while (true) {
            val index = encoder.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buf = encoder.getInputBuffer(index) ?: return
                buf.clear()
                buf.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm)
                val flags = if (endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                encoder.queueInputBuffer(index, 0, pcm.size * 2, ptsUs, flags)
                return
            }
            // Входные буферы заняты: сливаем выход, иначе энкодер не освободит их
            drain(encoder, isVideo = false, timeoutUs = 0)
        }
    }

    /** Забирает готовые выходные буферы. Возвращает true, когда энкодер отдал конец потока. */
    private fun drain(encoder: MediaCodec, isVideo: Boolean, timeoutUs: Long): Boolean {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, timeoutUs)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(isVideo, encoder.outputFormat)
                index >= 0 -> {
                    val buf = encoder.getOutputBuffer(index)
                    val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (buf != null && info.size > 0 && !codecConfig) {
                        write(isVideo, buf, info)
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
                }
            }
        }
    }

    private fun addTrack(isVideo: Boolean, format: MediaFormat) {
        synchronized(lock) {
            val m = muxer ?: return
            if (isVideo) {
                videoTrack = m.addTrack(format)
            } else {
                audioTrack = m.addTrack(format)
            }
            // Запускаем муксер, когда известны все дорожки
            if (!muxerStarted && videoTrack >= 0 && (audioTrack >= 0 || !audioEnabled)) {
                m.start()
                muxerStarted = true
            }
        }
    }

    private fun write(isVideo: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
            val m = muxer ?: return
            if (!muxerStarted) return
            val track = if (isVideo) videoTrack else audioTrack
            if (track < 0) return

            val ptsUs = if (isVideo) info.presentationTimeUs - originUs else info.presentationTimeUs
            if (ptsUs < 0) return

            if (isVideo && !videoStarted) {
                // Ролик должен начинаться с ключевого кадра, иначе плеер его не откроет
                if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) return
                videoStarted = true
            }
            // Аудио до первого видеокадра пропускаем, чтобы дорожки начинались вместе
            if (!isVideo && !videoStarted) return

            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            val out = MediaCodec.BufferInfo()
            out.set(info.offset, info.size, ptsUs, info.flags)
            m.writeSampleData(track, buf, out)
        }
    }

    private fun pcmFormat(stereo: Boolean): AudioFormat = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO)
        .build()

    private fun bufferBytes(stereo: Boolean): Int {
        val channels = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE, channels, AudioFormat.ENCODING_PCM_16BIT)
        return (min * 4).coerceAtLeast(16_384)
    }

    /** Звук игры: система отдаёт то, что играет с перечисленными типами аудио. */
    private fun createGameRecord(): AudioRecord {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        return AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(pcmFormat(stereo = true))
            .setBufferSizeInBytes(bufferBytes(stereo = true))
            .build()
    }

    private fun createMicRecord(): AudioRecord = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.MIC)
        .setAudioFormat(pcmFormat(stereo = false))
        .setBufferSizeInBytes(bufferBytes(stereo = false))
        .build()

    companion object {
        private const val MIME_VIDEO = "video/avc"
        private const val MIME_AUDIO = "audio/mp4a-latm"
        private const val SAMPLE_RATE = 44_100
        private const val CHANNELS = 2
        private const val FRAMES = 1_024
    }
}
