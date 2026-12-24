package com.example.screenrec

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

class MainActivity : Activity() {

    private lateinit var profiles: List<CaptureProfile>
    private lateinit var profileSpinner: Spinner
    private lateinit var gameAudioBox: CheckBox
    private lateinit var micBox: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profiles = CaptureProfiles.supportedProfiles(this)

        profileSpinner = Spinner(this)
        profileSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            if (profiles.isEmpty()) listOf("Нет поддерживаемых режимов") else profiles.map { it.label }
        )
        gameAudioBox = CheckBox(this).apply {
            text = "Звук игры"
            isChecked = true
        }
        micBox = CheckBox(this).apply { text = "Микрофон" }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        root.addView(TextView(this).apply {
            text = "ScreenRec"
            textSize = 26f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Запись сама переворачивается вместе с экраном. При повороте открывается новая часть файла."
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 8)
        })
        root.addView(profileSpinner)
        root.addView(gameAudioBox)
        root.addView(micBox)
        root.addView(button("Начать запись") { startRecordingFlow() })
        root.addView(button("Редактор последней записи") {
            startActivity(Intent(this, EditorActivity::class.java))
        })
        root.addView(button("Как монтировать (туториал)") {
            startActivity(Intent(this, TutorialActivity::class.java))
        })
        setContentView(root)
    }

    private fun startRecordingFlow() {
        if (profiles.isEmpty()) {
            toast("На этом устройстве нет доступных режимов записи")
            return
        }
        val needed = mutableListOf<String>()
        if (gameAudioBox.isChecked || micBox.isChecked) needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        } else {
            askScreenCapture()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // Даже если доступ к звуку отказан, запись экрана начинается без звука
        if (requestCode == REQ_PERMS) askScreenCapture()
    }

    private fun askScreenCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            toast("Запись отменена")
            return
        }

        val profile = profiles[profileSpinner.selectedItemPosition]
        val audioOk = audioPermissionGranted()

        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_START
            putExtra(RecordingService.EXTRA_RESULT_CODE, resultCode)
            putExtra(RecordingService.EXTRA_DATA, data)
            putExtra(RecordingService.EXTRA_SHORT_SIDE, profile.shortSide)
            putExtra(RecordingService.EXTRA_FPS, profile.fps)
            putExtra(RecordingService.EXTRA_GAME_AUDIO, gameAudioBox.isChecked && audioOk)
            putExtra(RecordingService.EXTRA_MIC, micBox.isChecked && audioOk)
        }
        ContextCompat.startForegroundService(this, intent)
        moveTaskToBack(true) // свернуть приложение, чтобы не мешать игре
    }

    private fun audioPermissionGranted(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 24 }
        }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_CAPTURE = 2
    }
}
