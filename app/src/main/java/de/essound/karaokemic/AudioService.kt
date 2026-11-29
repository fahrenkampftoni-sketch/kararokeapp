package de.essound.karaokemic

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Vordergrund-Dienst: hält das Mikrofon aktiv, auch wenn im Vordergrund eine andere App
 * (z. B. YouTube oder ein Karaoke-Player) läuft.
 */
class AudioService : Service() {

    companion object {
        const val ACTION_STOP = "de.essound.karaokemic.STOP"
        const val EXTRA_IN = "in"
        const val EXTRA_OUT = "out"
        const val EXTRA_CH = "ch"
        private const val CHANNEL = "audio"
        private const val NOTIFICATION_ID = 1
    }

    private val handler = Handler(Looper.getMainLooper())

    private val watchdog = object : Runnable {
        override fun run() {
            if (NativeEngine.isDisconnected()) {
                EngineState.message = "Audiogerät wurde getrennt – Audio gestoppt."
                stopSelf()
            } else {
                handler.postDelayed(this, 1000)
            }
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
            startForeground(
                NOTIFICATION_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: Exception) {
            EngineState.message = "Dienst konnte nicht gestartet werden: ${e.message}"
            stopSelf()
            return START_NOT_STICKY
        }

        MicSettings.load(this)
        handler.removeCallbacks(watchdog)
        val rc = NativeEngine.start(
            intent.getIntExtra(EXTRA_IN, 0),
            intent.getIntExtra(EXTRA_OUT, 0),
            intent.getIntExtra(EXTRA_CH, 2)
        )
        if (rc == 0) {
            EngineState.info = NativeEngine.info()
            EngineState.message = null
            EngineState.running = true
            handler.postDelayed(watchdog, 1000)
        } else {
            EngineState.message = "Audio konnte nicht gestartet werden (${NativeEngine.info()})"
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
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
            .setContentTitle("Karaoke Mic läuft")
            .setContentText("Mikrofon ist aktiv")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stopp", stop)
            .build()
    }
}
