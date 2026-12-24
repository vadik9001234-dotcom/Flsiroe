package com.example.screenrec

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File

/**
 * Фоновый сервис записи. Работа с кодеками и звуком в [CaptureEngine].
 * Кнопок на экране нет: остановка через уведомление.
 */
class RecordingService : Service() {

    private var projection: MediaProjection? = null
    private var engine: CaptureEngine? = null
    private var outputFile: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture(intent)
            ACTION_STOP -> stopCapture()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        if (engine != null) return
        createChannel()

        val gameAudio = intent.getBooleanExtra(EXTRA_GAME_AUDIO, false)
        val mic = intent.getBooleanExtra(EXTRA_MIC, false)
        val audioAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if ((gameAudio || mic) && audioAllowed) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        // На Android 14+ сервис нужного типа должен стартовать до getMediaProjection
        startForeground(NOTIF_ID, buildNotification(), types)

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
        if (resultCode != Activity.RESULT_OK || data == null) {
            stopCapture()
            return
        }

        val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        // На Android 14+ колбэк регистрируется до создания VirtualDisplay
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = stopCapture()
        }, Handler(Looper.getMainLooper()))
        projection = mp

        val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir, "ScreenRec")
        dir.mkdirs()
        val file = File(dir, "rec_${System.currentTimeMillis()}.mp4")

        val capture = CaptureEngine(
            context = this,
            projection = mp,
            width = intent.getIntExtra(EXTRA_W, 1280),
            height = intent.getIntExtra(EXTRA_H, 720),
            fps = intent.getIntExtra(EXTRA_FPS, 60),
            bitrate = intent.getIntExtra(EXTRA_BITRATE, 8_000_000),
            wantGameAudio = gameAudio,
            wantMic = mic,
            output = file
        )
        try {
            capture.start()
            engine = capture
            outputFile = file
        } catch (e: Exception) {
            capture.stop()
            stopCapture()
        }
    }

    private fun stopCapture() {
        val capture = engine
        engine = null
        capture?.stop()

        outputFile?.let {
            getSharedPreferences("rec", MODE_PRIVATE).edit().putString("last", it.absolutePath).apply()
        }
        outputFile = null

        val mp = projection
        projection = null
        mp?.stop()

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Запись экрана", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Идёт запись экрана")
            .setContentText("Чтобы остановить, нажмите «Остановить»")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(android.R.drawable.ic_media_pause, "Остановить", stopIntent).build()
            )
            .build()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.example.screenrec.START"
        const val ACTION_STOP = "com.example.screenrec.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_W = "w"
        const val EXTRA_H = "h"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_GAME_AUDIO = "game_audio"
        const val EXTRA_MIC = "mic"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1
    }
}
