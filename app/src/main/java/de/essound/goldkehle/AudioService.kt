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
        /** EXTRA_IN-Wert für den eigenen USB-Treiber */
        const val IN_USB_DIRECT = -1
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
    private val restartTimes = ArrayDeque<Long>()   // Zeitpunkte der letzten Neustarts
    private var inputReconnects = 0
    private var fullRestarts = 0
    private var baseInfo = ""

    private fun startEngine(inId: Int, outId: Int): Int = NativeEngine.start(
        inId, outId, startCh, android.os.Build.VERSION.SDK_INT,
        MicSettings.inputPreset, MicSettings.lowLatency,
        MicSettings.sampleRate, MicSettings.usbBufferMs, MicSettings.usbBlockMs
    )

    private var ticks = 0

    private fun showInfo() {
        baseInfo = NativeEngine.info()
        val reconnect = if (inputReconnects + fullRestarts == 0) "" else " · Eingang neu verbunden: ${inputReconnects + fullRestarts}×"
        EngineState.info = "$baseInfo$reconnect\n${NativeEngine.stats()}"
    }

    /**
     * Überwacht Ein- und Ausgang alle 200 ms.
     * - Eingang hängt / liefert exakt Stille / meldet Fehler: nur den Eingang neu öffnen
     *   (dauert Sekundenbruchteile, der Ausgang läuft weiter).
     * - Ausgang weg oder Eingang-Neustart klappt nicht: alles neu starten.
     * - Mehr als 15 Neustarts in 30 s: aufgeben.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            val outLost = NativeEngine.isDisconnected()
            val inState = NativeEngine.inputState()
            if (outLost || inState != 0) {
                while (restartTimes.isNotEmpty() && now - restartTimes.first() > 30_000) restartTimes.removeFirst()
                restartTimes.addLast(now)
                if (restartTimes.size > 15) {
                    EngineState.message = "Audio gestoppt: Der Eingang bricht ständig ab. Unter " +
                        "„Erweitert“ einen anderen Aufnahme-Modus oder „Niedrige Latenz“ aus probieren."
                    stopSelf()
                    return
                }
                var ok = false
                if (!outLost) {
                    ok = NativeEngine.restartInput() == 0
                    if (ok) inputReconnects++
                }
                if (!ok) {
                    var rc = startEngine(startIn, startOut)
                    if (rc != 0 && startIn == IN_USB_DIRECT) {
                        // USB-Gerät neu übernehmen (z. B. nach Ab- und Anstecken)
                        if (UsbDirect.open(this@AudioService) == null) rc = startEngine(IN_USB_DIRECT, startOut)
                    } else if (rc != 0) {
                        // Gerät hat nach dem Wiederanstecken evtl. eine neue ID: Systemstandard versuchen
                        rc = startEngine(0, 0)
                    }
                    if (rc != 0) {
                        EngineState.message = "Audio gestoppt, Neustart fehlgeschlagen (${NativeEngine.info()})"
                        stopSelf()
                        return
                    }
                    fullRestarts++
                }
                showInfo()
            }
            if (++ticks % 5 == 0) showInfo()        // Aussetzer-Zähler jede Sekunde aktualisieren
            handler.postDelayed(this, 200)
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
        restartTimes.clear()
        inputReconnects = 0
        fullRestarts = 0
        NativeEngine.stop()
        if (startIn == IN_USB_DIRECT) {
            val err = UsbDirect.open(this)
            if (err != null) {
                EngineState.message = "USB direkt: $err"
                stopSelf()
                return START_NOT_STICKY
            }
        } else {
            UsbDirect.close()     // Interface ggf. an Android zurückgeben
        }
        val rc = startEngine(startIn, startOut)
        if (rc == 0) {
            showInfo()
            EngineState.message = null
            EngineState.running = true
            instance = this
            updateOverlay()
            handler.postDelayed(watchdog, 500)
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
        UsbDirect.close()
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
