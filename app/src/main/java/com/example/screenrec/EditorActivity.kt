package com.example.screenrec

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import kotlin.concurrent.thread

class EditorActivity : Activity() {

    private lateinit var input: File
    private lateinit var video: VideoView
    private lateinit var subtitle: TextView
    private lateinit var startBar: SeekBar
    private lateinit var endBar: SeekBar
    private lateinit var captionInput: EditText
    private lateinit var captionList: TextView
    private lateinit var status: TextView

    private val captions = mutableListOf<Caption>()
    private var durationMs = 0
    private val handler = Handler(Looper.getMainLooper())

    /** Показывает подписи поверх видео, синхронно с позицией плеера. */
    private val refresh = object : Runnable {
        override fun run() {
            val pos = video.currentPosition.toLong()
            subtitle.text = captions.firstOrNull { pos in it.startMs..it.endMs }?.text ?: ""
            handler.postDelayed(this, 200)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = getSharedPreferences("rec", MODE_PRIVATE).getString("last", null)
        val file = path?.let { File(it) }
        if (file == null || !file.exists()) {
            Toast.makeText(this, "Сначала запишите видео", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        input = file
        buildUi()

        video.setOnPreparedListener { mp ->
            durationMs = mp.duration
            startBar.max = durationMs
            endBar.max = durationMs
            endBar.progress = durationMs
            mp.start()
        }
        video.setVideoPath(file.absolutePath)
        handler.post(refresh)
    }

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        super.onDestroy()
    }

    private fun buildUi() {
        video = VideoView(this)
        subtitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x88000000.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
        }
        val frame = FrameLayout(this)
        frame.addView(
            video,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        frame.addView(
            subtitle,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )

        startBar = SeekBar(this).apply { onUserChange { video.seekTo(it) } }
        endBar = SeekBar(this).apply { onUserChange { video.seekTo(it) } }
        captionInput = EditText(this).apply { hint = "Текст подписи" }
        captionList = TextView(this)
        status = TextView(this)

        val screenH = resources.displayMetrics.heightPixels
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, screenH * 2 / 5))
            addView(label("Начало обрезки"))
            addView(startBar)
            addView(label("Конец обрезки"))
            addView(endBar)
            addView(button("Сохранить обрезку") { cut() })
            addView(label("Подписи"))
            addView(captionInput)
            addView(button("Добавить подпись на текущий момент (3 сек)") { addCaption() })
            addView(captionList)
            addView(button("Сохранить подписи (.srt)") { saveSrt() })
            addView(status)
        }
        setContentView(ScrollView(this).apply { addView(panel) })
    }

    private fun cut() {
        val start = startBar.progress.toLong()
        val end = endBar.progress.toLong()
        if (end <= start) {
            status.text = "Конец должен быть позже начала"
            return
        }
        val out = File(input.parentFile, "cut_${System.currentTimeMillis()}.mp4")
        status.text = "Обрезаю..."
        thread {
            try {
                Trimmer.trim(input, out, start, end)
                runOnUiThread {
                    status.text = "Готово: ${out.name}. Начало могло сдвинуться к ключевому кадру."
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Ошибка обрезки: ${e.message}" }
            }
        }
    }

    private fun addCaption() {
        val text = captionInput.text.toString().trim()
        if (text.isEmpty()) return
        val start = video.currentPosition.toLong()
        val end = minOf(start + 3_000, durationMs.toLong())
        captions += Caption(start, end, text)
        captionInput.text.clear()
        captionList.text = captions.sortedBy { it.startMs }
            .joinToString("\n") { "${formatMs(it.startMs)}  ${it.text}" }
    }

    private fun saveSrt() {
        val out = File(input.parentFile, input.nameWithoutExtension + ".srt")
        out.writeText(Captions.toSrt(captions))
        status.text = "Подписи сохранены: ${out.name}. Вшить их в видео пока нельзя, файл лежит рядом."
    }

    private fun formatMs(ms: Long): String = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

    private fun SeekBar.onUserChange(action: (Int) -> Unit) {
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) action(progress)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        setPadding(0, 24, 0, 8)
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }
}
