package de.essound.goldkehle

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat

/**
 * Eigener USB-Audiotreiber, Kotlin-Seite: Gerät finden, Berechtigung holen, die Audio-Interfaces
 * vom Kernel-Treiber übernehmen (damit nutzt Android das Interface nicht mehr als Audiogerät)
 * und den Dateideskriptor an den nativen Treiber (usb_uac.h) übergeben.
 */
object UsbDirect {
    private const val TAG = "Goldkehle"
    private const val ACTION_PERMISSION = "de.essound.goldkehle.USB_PERMISSION"

    private var connection: UsbDeviceConnection? = null
    private val claimed = mutableListOf<UsbInterface>()

    /** Name des gerade übernommenen Interface, sonst null */
    var openName by mutableStateOf<String?>(null)
        private set

    private fun manager(ctx: Context) = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    /** Hat das Gerät einen USB-Audio-Aufnahmestream (isochroner IN-Endpunkt)? */
    fun isAudioCapture(d: UsbDevice): Boolean = (0 until d.interfaceCount).any { k ->
        val i = d.getInterface(k)
        i.interfaceClass == UsbConstants.USB_CLASS_AUDIO && i.interfaceSubclass == 2 &&
            (0 until i.endpointCount).any { e ->
                val ep = i.getEndpoint(e)
                ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC
            }
    }

    fun key(d: UsbDevice): String = String.format("%04x:%04x", d.vendorId, d.productId)

    /**
     * Eingebaute USB-Audiochips des Geräts selbst (z. B. der XMOS-Wandler des Dune, der die
     * Cinch/XLR-Ausgänge speist) dürfen nie automatisch übernommen werden – sonst verstummen
     * die Ausgänge des Players.
     */
    fun isLikelyInternal(d: UsbDevice): Boolean =
        d.vendorId == 0x20b1 || (d.productName ?: "").contains("xCORE", ignoreCase = true)

    /** Alle USB-Geräte mit Audio-Aufnahme, externe Interfaces zuerst */
    fun candidates(ctx: Context): List<UsbDevice> =
        manager(ctx).deviceList.values.filter { isAudioCapture(it) }.sortedBy { isLikelyInternal(it) }

    /** Gewähltes Gerät, sonst das erste externe Interface. Interne Chips nur, wenn ausdrücklich gewählt. */
    fun find(ctx: Context): UsbDevice? {
        val list = candidates(ctx)
        val wanted = MicSettings.usbDeviceKey
        if (wanted.isNotEmpty()) list.firstOrNull { key(it) == wanted }?.let { return it }
        return list.firstOrNull { !isLikelyInternal(it) }
    }

    fun label(d: UsbDevice): String =
        listOfNotNull(d.manufacturerName, d.productName).joinToString(" ").ifBlank { d.deviceName }

    /** Berechtigung anfragen (Android zeigt einen Dialog). cb läuft auf dem Hauptthread. */
    fun requestPermission(ctx: Context, dev: UsbDevice, cb: (Boolean) -> Unit) {
        val um = manager(ctx)
        if (um.hasPermission(dev)) {
            cb(true)
            return
        }
        val app = ctx.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action != ACTION_PERMISSION) return
                try {
                    app.unregisterReceiver(this)
                } catch (e: Exception) {
                }
                cb(i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) || um.hasPermission(dev))
            }
        }
        ContextCompat.registerReceiver(
            app, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(
            app, 0, Intent(ACTION_PERMISSION).setPackage(app.packageName), flags
        )
        um.requestPermission(dev, pi)
    }

    /** Interface übernehmen und an den nativen Treiber binden. Rückgabe: Fehlertext oder null. */
    fun open(ctx: Context): String? {
        close()
        val dev = find(ctx) ?: return "Kein USB-Audiointerface gefunden."
        val um = manager(ctx)
        if (!um.hasPermission(dev)) return "Keine USB-Berechtigung für ${label(dev)}."
        val c = um.openDevice(dev) ?: return "${label(dev)} ließ sich nicht öffnen."
        val ids = mutableSetOf<Int>()
        for (k in 0 until dev.interfaceCount) {
            val i = dev.getInterface(k)
            val audio = i.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                (i.interfaceSubclass == 1 || i.interfaceSubclass == 2)
            if (audio && ids.add(i.id)) {
                // force = true: Kernel-Audiotreiber trennen, damit Android das Interface freigibt
                if (c.claimInterface(i, true)) claimed.add(i)
                else Log.e(TAG, "Interface ${i.id} ließ sich nicht übernehmen")
            }
        }
        val desc = c.rawDescriptors
        if (desc == null) {
            claimed.forEach { c.releaseInterface(it) }
            claimed.clear()
            c.close()
            return "USB-Deskriptoren nicht lesbar."
        }
        connection = c
        val ch = NativeEngine.usbAttach(c.fileDescriptor, desc)
        if (ch <= 0) {
            val msg = NativeEngine.info()
            close()
            return msg
        }
        openName = label(dev)
        Log.i(TAG, "USB direkt: ${label(dev)}, $ch Kanäle – ${NativeEngine.usbDescribe()}")
        return null
    }

    fun close() {
        val c = connection ?: return
        NativeEngine.usbDetach()
        claimed.forEach {
            try {
                c.releaseInterface(it)
            } catch (e: Exception) {
            }
        }
        claimed.clear()
        c.close()
        connection = null
        openName = null
    }
}
