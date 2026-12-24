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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import java.io.File

/**
 * Фоновый сервис записи.
 * Один VirtualDisplay на весь сеанс. Если экран повернули, текущая часть закрывается
 * и начинается новая в новой ориентации: MP4 не умеет менять размер внутри файла.
 */
class RecordingService : Service() {

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var engine: CaptureEngine? = null
    private var lastFile: File? = null
    private var sessionStamp = 0L
    private var partNumber = 0
    private var segmentLandscape = false
    private var dpi = 0
    private var shortSide = 1080
    private var fps = 60
    private var gameAudio = false
    private var mic = false
    private var listening = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) onScreenMaybeRotated()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCapture(intent)
            ACTION_STOP -> stopCapture()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(intent: Intent) {
        if (projection != null) return
        createChannel()

        gameAudio = intent.getBooleanExtra(EXTRA_GAME_AUDIO, false)
        mic = intent.getBooleanExtra(EXTRA_MIC, false)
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

        shortSide = intent.getIntExtra(EXTRA_SHORT_SIDE, 1080)
        fps = intent.getIntExtra(EXTRA_FPS, 60)
        dpi = resources.displayMetrics.densityDpi
        sessionStamp = System.currentTimeMillis()
        partNumber = 0

        val (w, h) = CaptureProfiles.sizeForCurrentDisplay(this, shortSide)
        display = try {
            mp.createVirtualDisplay(
                "ScreenRec",
                w,
                h,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null,
                null,
                null
            )
        } catch (e: Exception) {
            null
        }
        if (display == null) {
            stopCapture()
            return
        }

        getSystemService(DisplayManager::class.java).registerDisplayListener(
            displayListener,
            Handler(Looper.getMainLooper())
        )
        listening = true

        if (!startPart(w, h)) stopCapture()
    }

    /** Начинает новую часть записи нужного размера. */
    private fun startPart(w: Int, h: Int): Boolean {
        val mp = projection ?: return false
        val vd = display ?: return false
        val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir, "ScreenRec")
        dir.mkdirs()
        partNumber++
        val file = File(dir, "rec_${sessionStamp}_$partNumber.mp4")

        val capture = CaptureEngine(
            context = this,
            projection = mp,
            display = vd,
            dpi = dpi,
            width = w,
            height = h,
            fps = fps,
            bitrate = CaptureProfiles.bitrateFor(w, h, fps),
            wantGameAudio = gameAudio,
            wantMic = mic,
            output = file
        )
        return try {
            capture.start()
            engine = capture
            lastFile = file
            segmentLandscape = w > h
            updateNotification()
            true
        } catch (e: Exception) {
            capture.stop()
            false
        }
    }

    /** Экран повернули: закрываем текущую часть и начинаем новую в новой ориентации. */
    private fun onScreenMaybeRotated() {
        val current = engine ?: return
        // Поворот на 180° ориентацию не меняет, и запись продолжается как есть
        if (CaptureProfiles.isLandscape(this) == segmentLandscape) return
        current.stop()
        engine = null
        val (w, h) = CaptureProfiles.sizeForCurrentDisplay(this, shortSide)
        if (!startPart(w, h)) stopCapture()
    }

    private fun stopCapture() {
        if (listening) {
            runCatching { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
            listening = false
        }

        val capture = engine
        engine = null
        capture?.stop()

        lastFile?.let {
            getSharedPreferences("rec", MODE_PRIVATE).edit().putString("last", it.absolutePath).apply()
        }
        lastFile = null

        display?.let { runCatching { it.release() } }
        display = null

        val mp = projection
        projection = null
        runCatching { mp?.stop() }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Запись экрана", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val title = if (partNumber > 1) "Идёт запись · часть $partNumber" else "Идёт запись экрана"
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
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
        const val EXTRA_SHORT_SIDE = "short_side"
        const val EXTRA_FPS = "fps"
        const val EXTRA_GAME_AUDIO = "game_audio"
        const val EXTRA_MIC = "mic"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1
    }
}
