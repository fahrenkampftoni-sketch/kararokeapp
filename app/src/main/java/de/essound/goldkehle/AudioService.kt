package de.essound.goldkehle

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Vordergrund-Dienst: hält das Mikrofon aktiv, auch wenn im Vordergrund eine andere App
 * (z. B. YouTube oder ein Karaoke-Player) läuft.
 */
class AudioService : Service() {

    companion object {
        const val ACTION_STOP = "de.essound.goldkehle.STOP"
        const val EXTRA_IN = "in"
        const val EXTRA_OUT = "out"
        const val EXTRA_CH = "ch"
        private const val CHANNEL = "audio"
        private const val NOTIFICATION_ID = 1

        /** Laufende Instanz, damit die Oberfläche das Overlay ein-/ausschalten kann */
        var instance: AudioService? = null
            private set
    }

    private var overlayView: PitchView? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private val handler = Handler(Looper.getMainLooper())

    // Startparameter für automatische Neustarts
    private var startIn = 0
    private var startOut = 0
    private var startCh = 2
    private var restarts = 0          // Neustarts in Folge
    private var totalRestarts = 0
    private var lastRestart = 0L

    /**
     * Überwacht Ein- und Ausgang. Hängt der Eingang (kein Signal mehr, Fehler) oder fällt der
     * Ausgang weg, wird die Engine automatisch neu gestartet. Nach 5 erfolglosen Versuchen in
     * Folge wird aufgegeben.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            val outLost = NativeEngine.isDisconnected()
            val inState = NativeEngine.inputState()
            if (outLost || inState != 0) {
                val reason = when {
                    outLost -> "Ausgang getrennt"
                    inState == 2 -> "Eingang-Fehler"
                    else -> "kein Eingangssignal"
                }
                restarts++
                if (restarts > 5) {
                    EngineState.message = "Audio gestoppt: $reason – auch nach 5 Neustarts. " +
                        "Interface ab- und wieder anstecken, dann erneut starten."
                    stopSelf()
                    return
                }
                var rc = NativeEngine.start(startIn, startOut, startCh, android.os.Build.VERSION.SDK_INT)
                if (rc != 0) {
                    // Gerät hat nach dem Wiederanstecken evtl. eine neue ID: Systemstandard versuchen
                    rc = NativeEngine.start(0, 0, startCh, android.os.Build.VERSION.SDK_INT)
                }
                if (rc != 0) {
                    EngineState.message = "Audio gestoppt: $reason, Neustart fehlgeschlagen (${NativeEngine.info()})"
                    stopSelf()
                    return
                }
                totalRestarts++
                lastRestart = now
                EngineState.info = NativeEngine.info()
                EngineState.message = "Audio automatisch neu gestartet ($reason) – bisher ${totalRestarts}×"
            } else if (restarts > 0 && now - lastRestart > 30_000) {
                restarts = 0                 // 30 s stabil: Zähler zurücksetzen
            }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Audio aktiv", NotificationManager.IMPORTANCE_LOW)
            )
            // ServiceCompat übergibt den Dienst-Typ nur ab Android 10, darunter wird er ignoriert
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            EngineState.message = "Dienst konnte nicht gestartet werden: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }

        MicSettings.load(this)
        handler.removeCallbacks(watchdog)
        startIn = intent.getIntExtra(EXTRA_IN, 0)
        startOut = intent.getIntExtra(EXTRA_OUT, 0)
        startCh = intent.getIntExtra(EXTRA_CH, 2)
        restarts = 0
        totalRestarts = 0
        val rc = NativeEngine.start(startIn, startOut, startCh, android.os.Build.VERSION.SDK_INT)
        if (rc == 0) {
            EngineState.info = NativeEngine.info()
            EngineState.message = null
            EngineState.running = true
            instance = this
            updateOverlay()
            handler.postDelayed(watchdog, 1000)
        } else {
            EngineState.message = "Audio konnte nicht gestartet werden (${NativeEngine.info()})"
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        removeOverlay()
        if (instance === this) instance = null
        NativeEngine.stop()
        EngineState.running = false
        EngineState.info = ""
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), immutable
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AudioService::class.java).setAction(ACTION_STOP), immutable
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Goldkehle läuft")
            .setContentText("Mikrofon ist aktiv")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stopp", stop)
            .build()
    }

    // ---------------------------------------------------------------- Tonhöhen-Overlay

    /** Overlay passend zu Einstellung und Berechtigung ein- oder ausblenden. */
    fun updateOverlay() {
        val want = MicSettings.overlay && Settings.canDrawOverlays(this)
        if (want && overlayView == null) addOverlay()
        else if (!want && overlayView != null) removeOverlay()
        overlayView?.germanNames = MicSettings.germanNames
    }

    private fun addOverlay() {
        val wm = getSystemService(WindowManager::class.java)
        val density = resources.displayMetrics.density
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = (16 * density).toInt()
        lp.y = (96 * density).toInt()

        val view = PitchView(this, true)
        var startX = 0
        var startY = 0
        view.onDragStart = {
            startX = lp.x
            startY = lp.y
        }
        view.onDrag = { dx, dy ->
            lp.x = startX + dx
            lp.y = startY + dy
            try {
                wm.updateViewLayout(view, lp)
            } catch (e: Exception) {
            }
        }
        view.onClose = {
            MicSettings.overlay = false
            MicSettings.save(this)
            removeOverlay()
        }
        try {
            wm.addView(view, lp)
            overlayView = view
            overlayParams = lp
        } catch (e: Exception) {
            EngineState.message = "Overlay konnte nicht angezeigt werden: ${e.message}"
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        try {
            getSystemService(WindowManager::class.java).removeView(view)
        } catch (e: Exception) {
        }
        overlayView = null
        overlayParams = null
    }
}
