package de.essound.goldkehle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.core.content.ContextCompat

/** Startet Goldkehle beim Einschalten des Geräts, wenn das in den Einstellungen aktiviert ist. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        MicSettings.load(ctx)
        if (!MicSettings.bootStart) return
        startWithSavedSettings(ctx)
    }

    companion object {
        /** Start ohne Oberfläche: Eingang automatisch (USB-Interface bevorzugt), Ausgang wie andere Apps */
        fun startWithSavedSettings(ctx: Context) {
            val am = ctx.getSystemService(AudioManager::class.java)
            val usbIn = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val inId = if (MicSettings.usbDirect) AudioService.IN_USB_DIRECT else usbIn?.id ?: 0
            val ch = if (MicSettings.usbDirect) 8
            else ((usbIn?.channelCounts?.maxOrNull() ?: 2).coerceIn(1, 8)).let { if (MicSettings.only2ch) it.coerceAtMost(2) else it }
            val i = Intent(ctx, AudioService::class.java)
                .putExtra(AudioService.EXTRA_IN, inId)
                .putExtra(AudioService.EXTRA_OUT, 0)
                .putExtra(AudioService.EXTRA_CH, ch)
            try {
                ContextCompat.startForegroundService(ctx, i)
            } catch (e: Exception) {
            }
        }
    }
}
