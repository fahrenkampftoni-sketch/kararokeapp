package de.essound.goldkehle

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** JNI-Brücke zur C++-Engine (engine.cpp). */
object NativeEngine {
    init {
        System.loadLibrary("goldkehle")
    }

    external fun start(
        inputDeviceId: Int, outputDeviceId: Int, inputChannels: Int, sdkInt: Int,
        inputPreset: Int, lowLatency: Boolean,
        sampleRate: Int, usbBufferMs: Int, usbBlockMs: Int
    ): Int

    external fun restartInput(): Int
    external fun usbAttach(fd: Int, descriptors: ByteArray): Int
    external fun usbDetach()
    external fun usbDescribe(): String
    external fun stats(): String
    external fun stop()
    external fun setParam(id: Int, value: Float)
    external fun readMeters(out: FloatArray)
    external fun readPitch(): Float
    external fun inputState(): Int
    external fun inputChannels(): Int
    external fun outputDeviceId(): Int
    external fun inputDeviceId(): Int
    external fun readChannelMeters(out: FloatArray)
    external fun isDisconnected(): Boolean
    external fun info(): String
}

/**
 * Alle Parameter. ACHTUNG: Reihenfolge muss mit enum Param in dsp.h übereinstimmen
 * (ordinal = Parameter-ID).
 */
enum class P(val def: Float, val min: Float, val max: Float) {
    GAIN1(0f, -20f, 30f),
    GAIN2(0f, -20f, 30f),
    SRC1(1f, 0f, 8f),
    SRC2(2f, 0f, 8f),
    LOWCUT_HZ(80f, 0f, 300f),
    EQ_ON(1f, 0f, 1f),
    EQ_LOW(0f, -12f, 12f),
    EQ_MID(0f, -12f, 12f),
    EQ_MID_HZ(1000f, 200f, 5000f),
    EQ_HIGH(0f, -12f, 12f),
    COMP_ON(1f, 0f, 1f),
    COMP_THRESH(-18f, -50f, 0f),
    COMP_RATIO(3f, 1f, 20f),
    COMP_ATTACK(10f, 1f, 100f),
    COMP_RELEASE(150f, 20f, 1000f),
    COMP_MAKEUP(0f, 0f, 24f),
    DELAY_ON(0f, 0f, 1f),
    DELAY_TIME(300f, 20f, 1500f),
    DELAY_FEEDBACK(0.3f, 0f, 0.9f),
    DELAY_MIX(0.25f, 0f, 1f),
    REVERB_ON(1f, 0f, 1f),
    REVERB_SIZE(0.6f, 0f, 1f),
    REVERB_DAMP(0.5f, 0f, 1f),
    REVERB_MIX(0.25f, 0f, 1f),
    MASTER(0f, -40f, 12f),
    MUTE(0f, 0f, 1f),
    TEST_TONE(0f, 0f, 1f),
}

/** Aktuelle Parameterwerte (Compose-State) + Speicherung in SharedPreferences. */
object MicSettings {
    private const val PREFS = "goldkehle"
    private var loaded = false

    val values = mutableStateListOf<Float>().apply { P.entries.forEach { add(it.def) } }

    /** Tonhöhen-Overlay über anderen Apps anzeigen */
    var overlay by mutableStateOf(false)

    /** Deutsche Notennamen (H statt B) */
    var germanNames by mutableStateOf(true)

    /** Aufnahme-Modus (AAudio-Input-Preset): -1 = automatisch, 0 = ohne Vorgabe */
    var inputPreset by mutableStateOf(-1)

    /** Niedrige Latenz (schneller Audiopfad); aus = normaler, oft stabilerer Pfad */
    var lowLatency by mutableStateOf(true)

    /** Nur Eingänge 1 und 2 des Interface öffnen */
    var only2ch by mutableStateOf(false)

    /** USB-Interface mit eigenem Treiber ansprechen (an Android vorbei) */
    var usbDirect by mutableStateOf(false)

    /** Audio automatisch starten, wenn die App geöffnet wird */
    var autoStart by mutableStateOf(false)

    /** Audio beim Einschalten des Geräts starten */
    var bootStart by mutableStateOf(false)

    /** Für "USB direkt" gewähltes Gerät als "vid:pid" (leer = automatisch) */
    var usbDeviceKey by mutableStateOf("")

    /** Abtastrate in Hz, 0 = automatisch (wie das Ausgabegerät) */
    var sampleRate by mutableStateOf(48000)

    /** Ziel-Puffer des USB-Treibers in ms, 0 = automatisch */
    var usbBufferMs by mutableStateOf(0)

    /** Dauer einer USB-Übertragung in ms (1, 2, 4, 8) */
    var usbBlockMs by mutableStateOf(2)

    operator fun get(p: P): Float = values[p.ordinal]

    fun set(p: P, v: Float) {
        val c = v.coerceIn(p.min, p.max)
        values[p.ordinal] = c
        NativeEngine.setParam(p.ordinal, c)
    }

    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Stumm wird bewusst nicht wiederhergestellt
        P.entries.forEach { p -> set(p, if (p == P.MUTE || p == P.TEST_TONE) 0f else sp.getFloat(p.name, p.def)) }
        overlay = sp.getBoolean("overlay", false)
        germanNames = sp.getBoolean("germanNames", true)
        inputPreset = sp.getInt("inputPreset", -1)
        lowLatency = sp.getBoolean("lowLatency", true)
        only2ch = sp.getBoolean("only2ch", false)
        usbDirect = sp.getBoolean("usbDirect", false)
        sampleRate = sp.getInt("sampleRate", 48000)
        usbDeviceKey = sp.getString("usbDeviceKey", "") ?: ""
        autoStart = sp.getBoolean("autoStart", false)
        bootStart = sp.getBoolean("bootStart", false)
        usbBufferMs = sp.getInt("usbBufferMs", 0)
        usbBlockMs = sp.getInt("usbBlockMs", 2)
    }

    fun save(ctx: Context) {
        val e = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        P.entries.forEach { e.putFloat(it.name, values[it.ordinal]) }
        e.putBoolean("overlay", overlay)
        e.putBoolean("germanNames", germanNames)
        e.putInt("inputPreset", inputPreset)
        e.putBoolean("lowLatency", lowLatency)
        e.putBoolean("only2ch", only2ch)
        e.putBoolean("usbDirect", usbDirect)
        e.putInt("sampleRate", sampleRate)
        e.putString("usbDeviceKey", usbDeviceKey)
        e.putBoolean("autoStart", autoStart)
        e.putBoolean("bootStart", bootStart)
        e.putInt("usbBufferMs", usbBufferMs)
        e.putInt("usbBlockMs", usbBlockMs)
        e.apply()
    }

    fun reset() {
        P.entries.forEach { set(it, it.def) }
    }
}

/** Zustand der Engine, wird von Service und Oberfläche geteilt. */
object EngineState {
    var running by mutableStateOf(false)
    var info by mutableStateOf("")
    var message by mutableStateOf<String?>(null)
}
