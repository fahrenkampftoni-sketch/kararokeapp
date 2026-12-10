package de.essound.goldkehle

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        MicSettings.load(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) { App() }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // z. B. nach Rückkehr aus den Berechtigungs-Einstellungen
        AudioService.instance?.updateOverlay()
    }

    override fun onStop() {
        super.onStop()
        MicSettings.save(this)
    }
}

// ---------------------------------------------------------------- Geräte

data class Dev(val id: Int, val label: String, val type: Int, val channels: Int) {
    val isUsb: Boolean
        get() = type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET
}

private fun typeName(type: Int): String = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Lautsprecher (Gerät)"
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Internes Mikrofon"
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Kopfhörer (Kabel)"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headset (Kabel)"
    AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB-Headset"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
    AudioDeviceInfo.TYPE_HDMI -> "HDMI"
    AudioDeviceInfo.TYPE_LINE_ANALOG -> "Analog-Ausgang (Line)"
    AudioDeviceInfo.TYPE_AUX_LINE -> "Analog-Ausgang (AUX)"
    AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Digital (S/PDIF)"
    AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
    AudioDeviceInfo.TYPE_DOCK -> "Dock"
    else -> "Gerät Typ $type"
}

private val hiddenTypes = setOf(
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
    AudioDeviceInfo.TYPE_TELEPHONY,
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_FM_TUNER,
    AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
)

private fun listDevices(am: AudioManager, flag: Int): List<Dev> =
    am.getDevices(flag).filter { it.type !in hiddenTypes }.map { d -> rawDev(d) }.let { list ->
        list.map { d -> if (list.count { it.label == d.label } > 1) d.copy(label = "${d.label} (#${d.id})") else d }
    }

private fun rawDev(d: AudioDeviceInfo): Dev = run {
        val product = d.productName?.toString().orEmpty()
        val builtin = d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        val label = if (builtin || product.isBlank()) typeName(d.type) else "${typeName(d.type)}: $product"
        val ch = (d.channelCounts.maxOrNull() ?: 2).coerceIn(1, 8)
        Dev(d.id, label, d.type, ch)
}

@Composable
private fun rememberDevices(flag: Int): List<Dev> {
    val ctx = LocalContext.current
    val am = remember { ctx.getSystemService(AudioManager::class.java) }
    var list by remember { mutableStateOf(listDevices(am, flag)) }
    DisposableEffect(Unit) {
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                list = listDevices(am, flag)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                list = listDevices(am, flag)
            }
        }
        am.registerAudioDeviceCallback(cb, null)
        onDispose { am.unregisterAudioDeviceCallback(cb) }
    }
    return list
}

/** Eingang: bevorzugt das USB-Interface, sonst Systemstandard (0). */
private fun effectiveInput(list: List<Dev>, sel: Int): Int =
    if (sel == 0 || list.any { it.id == sel }) sel
    else list.firstOrNull { it.isUsb }?.id ?: 0

/**
 * Ausgang: standardmäßig "Automatisch" = dorthin, wohin Android auch YouTube & Co. schickt.
 * Ist ein USB-Interface mit Ausgängen angesteckt, ist das das Interface.
 */
private fun effectiveOutput(list: List<Dev>, sel: Int): Int =
    if (sel <= 0 || list.none { it.id == sel }) 0 else sel

private fun startAudio(ctx: Context, inId: Int, outId: Int, channels: Int) {
    val i = Intent(ctx, AudioService::class.java)
        .putExtra(AudioService.EXTRA_IN, inId)
        .putExtra(AudioService.EXTRA_OUT, outId)
        .putExtra(AudioService.EXTRA_CH, channels)
    try {
        ContextCompat.startForegroundService(ctx, i)
    } catch (e: Exception) {
        EngineState.message = "Start fehlgeschlagen: ${e.message}"
    }
}

private fun stopAudio(ctx: Context) {
    ctx.stopService(Intent(ctx, AudioService::class.java))
}

private fun hasMicPermission(ctx: Context): Boolean =
    ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

// ---------------------------------------------------------------- Oberfläche

private val tabs = listOf("Mikrofone", "Effekte", "Tonhöhe", "Einstellungen")

@Composable
private fun App() {
    val ctx = LocalContext.current
    val inputs = rememberDevices(AudioManager.GET_DEVICES_INPUTS)
    val outputs = rememberDevices(AudioManager.GET_DEVICES_OUTPUTS)

    // -1 = noch nichts gewählt (automatische Vorauswahl), 0 = Systemstandard
    var inSel by rememberSaveable { mutableStateOf(-1) }
    var outSel by rememberSaveable { mutableStateOf(-1) }
    var tab by rememberSaveable { mutableStateOf(0) }
    val inId = effectiveInput(inputs, inSel)
    val outId = effectiveOutput(outputs, outSel)
    val devChannels = inputs.firstOrNull { it.id == inId }?.channels ?: 2
    val inChannels = if (MicSettings.only2ch) devChannels.coerceAtMost(2) else devChannels
    val outDev = outputs.firstOrNull { it.id == outId }

    val running = EngineState.running
    val usbDirect = MicSettings.usbDirect

    /** (Neu-)Start mit der aktuellen Auswahl; bei USB direkt vorher die USB-Berechtigung holen */
    fun startNow(inputId: Int = inId, outputId: Int = outId) {
        if (MicSettings.usbDirect) {
            val dev = UsbDirect.find(ctx)
            if (dev == null) {
                EngineState.message = "Kein USB-Audiointerface gefunden. Ist es angesteckt?"
                return
            }
            UsbDirect.requestPermission(ctx, dev) { ok ->
                if (ok) startAudio(ctx, AudioService.IN_USB_DIRECT, outputId, 8)
                else EngineState.message = "Ohne USB-Berechtigung kann der eigene Treiber das Interface nicht nutzen."
            }
        } else {
            val ch = (inputs.firstOrNull { it.id == inputId }?.channels ?: 2)
                .let { if (MicSettings.only2ch) it.coerceAtMost(2) else it }
            startAudio(ctx, inputId, outputId, ch)
        }
    }

    // Automatisch starten, wenn gewünscht (Overlay erscheint dann von selbst)
    LaunchedEffect(Unit) {
        if (MicSettings.autoStart && !EngineState.running && hasMicPermission(ctx)) {
            delay(300)
            startNow()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasMicPermission(ctx)) startNow()
        else EngineState.message = "Ohne Mikrofon-Berechtigung kann die App nichts aufnehmen."
    }

    // Pegel und Laufzeit-Infos
    var meterIn by remember { mutableFloatStateOf(0f) }
    var meterOut by remember { mutableFloatStateOf(0f) }
    var meterGr by remember { mutableFloatStateOf(0f) }
    val chMeters = remember { androidx.compose.runtime.mutableStateListOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f) }
    var openChannels by remember { mutableStateOf(0) }
    var actualOut by remember { mutableStateOf(0) }
    var actualIn by remember { mutableStateOf(0) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    LaunchedEffect(running) {
        val m = FloatArray(3)
        val cm = FloatArray(8)
        if (!running) {
            meterIn = 0f; meterOut = 0f; meterGr = 0f
            for (c in 0 until 8) chMeters[c] = 0f
            openChannels = 0
        }
        while (running) {
            openChannels = NativeEngine.inputChannels()
            actualOut = NativeEngine.outputDeviceId()
            actualIn = NativeEngine.inputDeviceId()
            NativeEngine.readChannelMeters(cm)
            for (c in 0 until 8) chMeters[c] = max(cm[c], chMeters[c] * 0.8f)
            NativeEngine.readMeters(m)
            meterIn = max(m[0], meterIn * 0.8f)
            meterOut = max(m[1], meterOut * 0.8f)
            meterGr = if (m[2] < meterGr) m[2] else meterGr * 0.8f
            delay(50)
        }
    }
    val channelCount = when {
        openChannels > 0 -> openChannels
        usbDirect -> 4
        else -> inChannels
    }
    fun testTone() {
        MicSettings.set(P.TEST_TONE, 1f)
        scope.launch {
            delay(1500)
            MicSettings.set(P.TEST_TONE, 0f)
        }
    }

    Column(modifier = Modifier.fillMaxSize().systemBarsPadding()) {
        // ---- Kopfzeile: Name, Status, Start/Stopp
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Goldkehle", style = MaterialTheme.typography.titleLarge, color = Color(0xFFFFB74D))
            Column(modifier = Modifier.weight(1f)) {
                val status = EngineState.message ?: if (running) EngineState.info else "Gestoppt"
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    color = if (EngineState.message != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Meter("Aus", levelFraction(meterOut), levelColor(meterOut))
            }
            Button(
                onClick = {
                    if (running) {
                        stopAudio(ctx)
                    } else if (hasMicPermission(ctx)) {
                        startNow()
                    } else {
                        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
                        permissionLauncher.launch(perms.toTypedArray())
                    }
                },
                modifier = Modifier.height(48.dp).width(120.dp),
                colors = if (running) ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828), contentColor = Color.White)
                else ButtonDefaults.buttonColors()
            ) {
                Text(if (running) "STOPP" else "START", style = MaterialTheme.typography.titleMedium)
            }
        }

        TabRow(selectedTabIndex = tab) {
            tabs.forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val wide = maxWidth > 700.dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (tab) {
                    // ================================================= Mikrofone
                    0 -> {
                        Section("Eingänge des Interface") {
                            if (!running) {
                                Hint("START drücken – dann zeigen die Balken, auf welchem Eingang Signal ankommt.")
                            }
                            for (c in 0 until channelCount.coerceIn(1, 8)) {
                                Meter("In ${c + 1}", levelFraction(chMeters[c]), levelColor(chMeters[c]))
                            }
                        }
                        Columns(wide) {
                            MicStrip("Mikrofon 1", P.SRC1, P.GAIN1, channelCount, chMeters)
                        }.and {
                            MicStrip("Mikrofon 2", P.SRC2, P.GAIN2, channelCount, chMeters)
                        }
                        Section("Gesamt") {
                            ParamSlider("Master-Lautstärke", P.MASTER, "dB", 1)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Stumm", modifier = Modifier.weight(1f))
                                Switch(
                                    checked = MicSettings[P.MUTE] > 0.5f,
                                    onCheckedChange = { MicSettings.set(P.MUTE, if (it) 1f else 0f) }
                                )
                            }
                            Meter("Ein", levelFraction(meterIn), levelColor(meterIn))
                            Meter("Komp", (-meterGr / 20f), Color(0xFFFFB74D))
                        }
                    }

                    // ================================================= Effekte
                    1 -> {
                        Columns(wide) {
                            Section("Equalizer", P.EQ_ON) {
                                ParamSlider("Bässe (120 Hz)", P.EQ_LOW, "dB", 1)
                                ParamSlider("Mitten", P.EQ_MID, "dB", 1)
                                ParamSlider("Mitten-Frequenz", P.EQ_MID_HZ, "Hz", 0)
                                ParamSlider("Höhen (8 kHz)", P.EQ_HIGH, "dB", 1)
                                ParamSlider("Low-Cut (unter 20 Hz = aus)", P.LOWCUT_HZ, "Hz", 0)
                            }
                            Section("Kompressor", P.COMP_ON) {
                                ParamSlider("Threshold", P.COMP_THRESH, "dB", 1)
                                ParamSlider("Ratio", P.COMP_RATIO, ": 1", 1)
                                ParamSlider("Attack", P.COMP_ATTACK, "ms", 0)
                                ParamSlider("Release", P.COMP_RELEASE, "ms", 0)
                                ParamSlider("Make-up-Gain", P.COMP_MAKEUP, "dB", 1)
                            }
                        }.and {
                            Section("Reverb (Hall)", P.REVERB_ON) {
                                ParamSlider("Raumgröße", P.REVERB_SIZE, "%", 0, 100f)
                                ParamSlider("Dämpfung", P.REVERB_DAMP, "%", 0, 100f)
                                ParamSlider("Anteil", P.REVERB_MIX, "%", 0, 100f)
                            }
                            Section("Delay (Echo)", P.DELAY_ON) {
                                ParamSlider("Zeit", P.DELAY_TIME, "ms", 0)
                                ParamSlider("Feedback", P.DELAY_FEEDBACK, "%", 0, 100f)
                                ParamSlider("Anteil", P.DELAY_MIX, "%", 0, 100f)
                            }
                        }
                        TextButton(onClick = { MicSettings.reset() }) { Text("Effekte und Pegel zurücksetzen") }
                    }

                    // ================================================= Tonhöhe
                    2 -> {
                        Section("Tonhöhe") {
                            AndroidView(
                                factory = { PitchView(it, false) },
                                update = { it.germanNames = MicSettings.germanNames },
                                modifier = Modifier.fillMaxWidth().height(if (wide) 260.dp else 190.dp)
                            )
                            if (!running) Hint("Die Anzeige läuft, sobald Audio gestartet ist.")
                        }
                        Section("Overlay über YouTube & Co.") {
                            val allowed = Settings.canDrawOverlays(ctx)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Overlay anzeigen", modifier = Modifier.weight(1f))
                                Switch(
                                    checked = MicSettings.overlay,
                                    onCheckedChange = { on ->
                                        MicSettings.overlay = on
                                        MicSettings.save(ctx)
                                        if (on && !Settings.canDrawOverlays(ctx)) {
                                            try {
                                                ctx.startActivity(
                                                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
                                                )
                                            } catch (e: Exception) {
                                                // Gerät ohne Einstellungsseite (z. B. TV-Box): Hinweis unten
                                            }
                                        }
                                        AudioService.instance?.updateOverlay()
                                    }
                                )
                            }
                            if (allowed) {
                                Hint("Erlaubnis vorhanden. Overlay erscheint, sobald Audio läuft. Ziehen = verschieben, antippen = Kurve ein-/ausklappen, × = schließen.")
                            } else {
                                Hint(
                                    "Erlaubnis fehlt. Auf Geräten ohne Einstellungsseite einmalig per ADB freischalten – " +
                                        "das bleibt bei Updates erhalten:\nadb shell appops set de.essound.goldkehle SYSTEM_ALERT_WINDOW allow",
                                    error = true
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Deutsche Notennamen (H statt B)", modifier = Modifier.weight(1f))
                                Switch(
                                    checked = MicSettings.germanNames,
                                    onCheckedChange = {
                                        MicSettings.germanNames = it
                                        MicSettings.save(ctx)
                                        AudioService.instance?.updateOverlay()
                                    }
                                )
                            }
                        }
                    }

                    // ================================================= Einstellungen
                    else -> {
                        Columns(wide) {
                            Section("Eingang") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("USB-Interface direkt (eigener Treiber)", style = MaterialTheme.typography.bodyMedium)
                                        Hint("Empfohlen für TV-Boxen: Android gibt das Interface frei, YouTube spielt über die normalen Ausgänge.")
                                    }
                                    Switch(checked = usbDirect, onCheckedChange = {
                                        MicSettings.usbDirect = it
                                        MicSettings.save(ctx)
                                        if (running) {
                                            stopAudio(ctx)
                                            if (!it) EngineState.message = "Damit Android das Interface wieder nutzt: einmal ab- und wieder anstecken."
                                        }
                                    })
                                }
                                if (usbDirect) {
                                    UsbDevicePicker(running) { startNow() }
                                } else {
                                    DevicePicker("Eingabegerät", inputs, inId) {
                                        inSel = it
                                        if (running) startNow(inputId = it)
                                    }
                                    PresetPicker(MicSettings.inputPreset) {
                                        MicSettings.inputPreset = it
                                        MicSettings.save(ctx)
                                        if (running) startNow()
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("Nur Eingänge 1 und 2 öffnen", modifier = Modifier.weight(1f))
                                        Switch(checked = MicSettings.only2ch, onCheckedChange = {
                                            MicSettings.only2ch = it
                                            MicSettings.save(ctx)
                                            if (running) startNow()
                                        })
                                    }
                                }
                            }
                        }.and {
                            Section("Ausgang") {
                                DevicePicker("Ausgabegerät", outputs, outId) {
                                    outSel = it
                                    if (running) startNow(outputId = it)
                                }
                                val inName = if (actualIn == AudioService.IN_USB_DIRECT) "USB direkt"
                                else inputs.firstOrNull { it.id == actualIn }?.label
                                val outName = outputs.firstOrNull { it.id == actualOut }?.label
                                Hint(
                                    if (running) "Läuft: ${inName ?: "?"} → ${outName ?: "Gerät #$actualOut"}"
                                    else "Nach START hier prüfen, wohin der Ton geht.",
                                    error = running && outId > 0 && actualOut > 0 && actualOut != outId
                                )
                                OutlinedButton(enabled = running && MicSettings[P.TEST_TONE] < 0.5f, onClick = { testTone() }) {
                                    Text("Testton abspielen")
                                }
                                if (outDev?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                                    Hint("Bluetooth verzögert den Ton deutlich – zum Mitsingen besser Kabel verwenden.")
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Niedrige Latenz", modifier = Modifier.weight(1f))
                                    Switch(checked = MicSettings.lowLatency, onCheckedChange = {
                                        MicSettings.lowLatency = it
                                        MicSettings.save(ctx)
                                        if (running) startNow()
                                    })
                                }
                            }
                            Section("Audio-Treiber") {
                                OptionPicker(
                                    "Abtastrate",
                                    listOf(0 to "Automatisch", 44100 to "44,1 kHz", 48000 to "48 kHz", 96000 to "96 kHz"),
                                    MicSettings.sampleRate
                                ) {
                                    MicSettings.sampleRate = it
                                    MicSettings.save(ctx)
                                    if (running) startNow()
                                }
                                Hint("48 kHz ist für Interface und Dune meist die beste Wahl. Andere Werte rechnet Android ggf. um.")
                                var buf by remember { mutableStateOf(MicSettings.usbBufferMs.toFloat()) }
                                Column {
                                    Row {
                                        Text("Eingangspuffer", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                        Text(
                                            if (buf.toInt() == 0) "Automatisch" else "${buf.toInt()} ms",
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                    }
                                    Slider(
                                        value = buf,
                                        onValueChange = { buf = it.roundToInt().toFloat() },
                                        onValueChangeFinished = {
                                            MicSettings.usbBufferMs = buf.toInt()
                                            MicSettings.save(ctx)
                                            if (running) startNow()
                                        },
                                        valueRange = 0f..60f,
                                        steps = 59
                                    )
                                }
                                OptionPicker(
                                    "USB-Übertragungsblock",
                                    listOf(1 to "1 ms", 2 to "2 ms", 4 to "4 ms", 8 to "8 ms"),
                                    MicSettings.usbBlockMs
                                ) {
                                    MicSettings.usbBlockMs = it
                                    MicSettings.save(ctx)
                                    if (running && usbDirect) startNow()
                                }
                                Hint(
                                    "Eingangspuffer gilt für beide Wege, der Übertragungsblock nur für „USB direkt“. " +
                                        "Kleiner = weniger Verzögerung, größer = stabiler. Knackt es: Puffer schrittweise erhöhen " +
                                        "(10, 20, 30 ms) und oben in der Statuszeile die Aussetzer beobachten."
                                )
                            }
                            Section("Start") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Beim Öffnen der App automatisch starten", modifier = Modifier.weight(1f))
                                    Switch(checked = MicSettings.autoStart, onCheckedChange = {
                                        MicSettings.autoStart = it
                                        MicSettings.save(ctx)
                                    })
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Beim Einschalten des Geräts starten", modifier = Modifier.weight(1f))
                                    Switch(checked = MicSettings.bootStart, onCheckedChange = {
                                        MicSettings.bootStart = it
                                        MicSettings.save(ctx)
                                    })
                                }
                                Hint("Mit eingeschaltetem Overlay erscheint die Tonhöhenanzeige dann automatisch über YouTube.")
                            }
                            Section("Diagnose") {
                                Hint("Speichert Status und Protokoll in eine Datei, die du mir schicken kannst.")
                                OutlinedButton(onClick = {
                                    val f = saveDiagnose(ctx, inputs, outputs)
                                    EngineState.message = if (f != null)
                                        "Diagnose gespeichert. Holen per: adb pull $f"
                                    else "Diagnose konnte nicht gespeichert werden."
                                }) { Text("Diagnose speichern") }
                                Hint("Version ${appVersion(ctx)}")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** Ein- oder zweispaltig, je nach Bildschirmbreite */
private class TwoColumns(val wide: Boolean, val left: @Composable ColumnScope.() -> Unit) {
    @Composable
    fun and(right: @Composable ColumnScope.() -> Unit) {
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { left() }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) { right() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                left()
                right()
            }
        }
    }
}

private fun Columns(wide: Boolean, left: @Composable ColumnScope.() -> Unit) = TwoColumns(wide, left)

@Composable
private fun MicStrip(title: String, src: P, gain: P, channels: Int, meters: List<Float>) {
    Section(title) {
        ChannelPicker("Eingang", src, channels)
        val s = MicSettings[src].toInt()
        val lvl = if (s in 1..8) meters[s - 1] else 0f
        Meter("Pegel", levelFraction(lvl), levelColor(lvl))
        if (lvl >= 0.98f) Hint("Eingang übersteuert – Gain am Interface zurückdrehen.", error = true)
        ParamSlider("Gain", gain, "dB", 1)
    }
}

@Composable
private fun Hint(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
}

private fun appVersion(ctx: Context): String = try {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
} catch (e: Exception) {
    "?"
}

/** Status, Geräte, Einstellungen und das eigene Protokoll in eine Datei schreiben */
private fun saveDiagnose(ctx: Context, inputs: List<Dev>, outputs: List<Dev>): String? = try {
    val sb = StringBuilder()
    sb.appendLine("Goldkehle ${appVersion(ctx)} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
    sb.appendLine("Läuft: ${EngineState.running} · ${NativeEngine.info()} · ${NativeEngine.stats()}")
    sb.appendLine("Meldung: ${EngineState.message ?: "-"}")
    sb.appendLine("USB direkt: ${MicSettings.usbDirect} · gewählt: ${UsbDirect.find(ctx)?.let { UsbDirect.label(it) } ?: "-"} · ${NativeEngine.usbDescribe()}")
    val um = ctx.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
    um.deviceList.values.forEach { d ->
        val ids = String.format("VID %04x PID %04x", d.vendorId, d.productId)
        sb.appendLine("USB-Gerät: ${UsbDirect.label(d)} ($ids), Audio-Aufnahme: ${UsbDirect.isAudioCapture(d)}, Berechtigung: ${um.hasPermission(d)}")
    }
    sb.appendLine("Eingänge (Android): " + inputs.joinToString { "${it.label} #${it.id} ${it.channels}ch" })
    sb.appendLine("Ausgänge (Android): " + outputs.joinToString { "${it.label} #${it.id}" })
    sb.appendLine("Overlay erlaubt: ${Settings.canDrawOverlays(ctx)}")
    sb.appendLine("Einstellungen: " + P.entries.joinToString { "${it.name}=${MicSettings[it]}" })
    sb.appendLine("Modus=${MicSettings.inputPreset} niedrigeLatenz=${MicSettings.lowLatency} nur2=${MicSettings.only2ch} " +
        "Abtastrate=${MicSettings.sampleRate} usbPuffer=${MicSettings.usbBufferMs}ms usbBlock=${MicSettings.usbBlockMs}ms")
    sb.appendLine()
    sb.appendLine("---- Protokoll ----")
    val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "3000"))
    sb.append(p.inputStream.bufferedReader().readText())
    val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
    val f = java.io.File(dir, "goldkehle-diagnose.txt")
    f.writeText(sb.toString())
    f.absolutePath
} catch (e: Exception) {
    null
}

@Composable
private fun Section(title: String, toggle: P? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (toggle != null) {
                    Switch(
                        checked = MicSettings[toggle] > 0.5f,
                        onCheckedChange = { MicSettings.set(toggle, if (it) 1f else 0f) }
                    )
                }
            }
            content()
        }
    }
}

@Composable
private fun ParamSlider(label: String, p: P, unit: String, decimals: Int, scale: Float = 1f) {
    val v = MicSettings[p]
    Column {
        Row {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("%.${decimals}f %s".format(v * scale, unit), style = MaterialTheme.typography.bodyMedium)
        }
        Slider(value = v, onValueChange = { MicSettings.set(p, it) }, valueRange = p.min..p.max)
    }
}

private val presetOptions = listOf(
    -1 to "Automatisch",
    1 to "Standard-Mikrofon",
    9 to "Unverarbeitet",
    6 to "Spracherkennung",
    5 to "Camcorder",
    10 to "Gesang (ab Android 10)",
    0 to "Ohne Vorgabe",
)

/** Auswahl des USB-Interface für den eigenen Treiber */
@Composable
private fun UsbDevicePicker(running: Boolean, restart: () -> Unit) {
    val ctx = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    val list = UsbDirect.candidates(ctx)
    val current = UsbDirect.find(ctx)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Interface", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            OutlinedButton(onClick = { expanded = true }) {
                Text(current?.let { UsbDirect.label(it) } ?: "keines gefunden", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                list.forEach { d ->
                    val internal = UsbDirect.isLikelyInternal(d)
                    DropdownMenuItem(
                        text = { Text(UsbDirect.label(d) + if (internal) " (im Gerät eingebaut – nicht empfohlen)" else "") },
                        onClick = {
                            expanded = false
                            MicSettings.usbDeviceKey = UsbDirect.key(d)
                            MicSettings.save(ctx)
                            if (running) restart()
                        }
                    )
                }
            }
        }
    }
    if (current != null && UsbDirect.isLikelyInternal(current)) {
        Hint("Achtung: Das ist der eingebaute Audiochip des Players. Übernimmt Goldkehle ihn, verstummen dessen Ausgänge.", error = true)
    }
}

@Composable
private fun OptionPicker(title: String, options: List<Pair<Int, String>>, value: Int, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = options.firstOrNull { it.first == value }?.second ?: value.toString()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            OutlinedButton(onClick = { expanded = true }) { Text(label) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (v, l) ->
                    DropdownMenuItem(text = { Text(l) }, onClick = { expanded = false; onSelect(v) })
                }
            }
        }
    }
}

@Composable
private fun PresetPicker(value: Int, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = presetOptions.firstOrNull { it.first == value }?.second ?: "Modus $value"
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Aufnahme-Modus", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            OutlinedButton(onClick = { expanded = true }) { Text(label) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                presetOptions.forEach { (v, l) ->
                    DropdownMenuItem(text = { Text(l) }, onClick = { expanded = false; onSelect(v) })
                }
            }
        }
    }
}

@Composable
private fun ChannelPicker(title: String, p: P, channels: Int) {
    var expanded by remember { mutableStateOf(false) }
    val v = MicSettings[p].toInt()
    val label = when {
        v == 0 -> "Aus"
        v > channels -> "Eingang $v (nicht verfügbar)"
        else -> "Eingang $v"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Box {
            OutlinedButton(onClick = { expanded = true }) { Text(label) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("Aus") }, onClick = { expanded = false; MicSettings.set(p, 0f) })
                for (c in 1..channels.coerceIn(1, 8)) {
                    DropdownMenuItem(text = { Text("Eingang $c") }, onClick = { expanded = false; MicSettings.set(p, c.toFloat()) })
                }
            }
        }
    }
}

@Composable
private fun DevicePicker(title: String, devices: List<Dev>, selectedId: Int, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val auto = "Automatisch (wie andere Apps)"
    val current = devices.firstOrNull { it.id == selectedId }?.label ?: auto
    Column {
        Text(title, style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                Text(current, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text(auto) }, onClick = { expanded = false; onSelect(0) })
                devices.forEach { d ->
                    DropdownMenuItem(text = { Text(d.label) }, onClick = { expanded = false; onSelect(d.id) })
                }
            }
        }
    }
}

@Composable
private fun Meter(label: String, fraction: Float, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(44.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .height(10.dp)
                .background(Color(0xFF333333))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction.coerceIn(0f, 1f))
                    .background(color)
            )
        }
    }
}

/** Peak (linear) -> Balkenlänge, Skala -60 … 0 dBFS */
private fun levelFraction(peak: Float): Float {
    if (peak <= 0.001f) return 0f
    return ((20f * log10(peak) + 60f) / 60f).coerceIn(0f, 1f)
}

private fun levelColor(peak: Float): Color = when {
    peak >= 0.9f -> Color(0xFFE53935)
    peak >= 0.5f -> Color(0xFFFDD835)
    else -> Color(0xFF43A047)
}
