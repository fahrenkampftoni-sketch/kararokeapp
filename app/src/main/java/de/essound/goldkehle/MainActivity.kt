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

@Composable
private fun App() {
    val ctx = LocalContext.current
    val inputs = rememberDevices(AudioManager.GET_DEVICES_INPUTS)
    val outputs = rememberDevices(AudioManager.GET_DEVICES_OUTPUTS)

    // -1 = noch nichts gewählt (automatische Vorauswahl), 0 = Systemstandard
    var inSel by rememberSaveable { mutableStateOf(-1) }
    var outSel by rememberSaveable { mutableStateOf(-1) }
    val inId = effectiveInput(inputs, inSel)
    val outId = effectiveOutput(outputs, outSel)
    val devChannels = inputs.firstOrNull { it.id == inId }?.channels ?: 2
    val inChannels = if (MicSettings.only2ch) devChannels.coerceAtMost(2) else devChannels
    val outDev = outputs.firstOrNull { it.id == outId }

    val running = EngineState.running
    val usbDirect = MicSettings.usbDirect
    val start: () -> Unit = {
        if (usbDirect) {
            val dev = UsbDirect.find(ctx)
            if (dev == null) {
                EngineState.message = "Kein USB-Audiointerface gefunden. Ist es angesteckt?"
            } else {
                UsbDirect.requestPermission(ctx, dev) { ok ->
                    if (ok) startAudio(ctx, AudioService.IN_USB_DIRECT, outId, 8)
                    else EngineState.message = "Ohne USB-Berechtigung kann der eigene Treiber das Interface nicht nutzen."
                }
            }
        } else {
            startAudio(ctx, inId, outId, inChannels)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasMicPermission(ctx)) start()
        else EngineState.message = "Ohne Mikrofon-Berechtigung kann die App nichts aufnehmen."
    }

    // Pegelanzeigen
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Goldkehle", style = MaterialTheme.typography.headlineSmall)

        // ---- Start/Stopp + Pegel
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        if (running) {
                            stopAudio(ctx)
                        } else if (hasMicPermission(ctx)) {
                            start()
                        } else {
                            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
                            permissionLauncher.launch(perms.toTypedArray())
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = if (running) ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828), contentColor = Color.White)
                    else ButtonDefaults.buttonColors()
                ) {
                    Text(if (running) "STOPP" else "START", style = MaterialTheme.typography.titleMedium)
                }
                val status = EngineState.message ?: if (running) EngineState.info else "Gestoppt"
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (EngineState.message != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Meter("Ein", levelFraction(meterIn), levelColor(meterIn))
                Meter("Aus", levelFraction(meterOut), levelColor(meterOut))
                Meter("Komp", (-meterGr / 20f), Color(0xFFFFB74D))
            }
        }

        // ---- Tonhöhe
        Section("Tonhöhe") {
            AndroidView(
                factory = { PitchView(it, false) },
                update = { it.germanNames = MicSettings.germanNames },
                modifier = Modifier.fillMaxWidth().height(170.dp)
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Overlay über anderen Apps (z. B. YouTube)", modifier = Modifier.weight(1f))
                Switch(
                    checked = MicSettings.overlay,
                    onCheckedChange = { on ->
                        MicSettings.overlay = on
                        if (on && !Settings.canDrawOverlays(ctx)) {
                            try {
                                ctx.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:" + ctx.packageName)
                                    )
                                )
                            } catch (e: Exception) {
                                EngineState.message = "Dieses Gerät hat keine Einstellung „Über anderen Apps einblenden“. Freischalten per ADB: adb shell appops set de.essound.goldkehle SYSTEM_ALERT_WINDOW allow"
                            }
                        }
                        AudioService.instance?.updateOverlay()
                    }
                )
            }
            Text(
                "Das Overlay erscheint, sobald Audio läuft. Ziehen = verschieben, antippen = Kurve ein-/ausklappen, × = schließen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Deutsche Notennamen (H statt B)", modifier = Modifier.weight(1f))
                Switch(
                    checked = MicSettings.germanNames,
                    onCheckedChange = {
                        MicSettings.germanNames = it
                        AudioService.instance?.updateOverlay()
                    }
                )
            }
        }

        // ---- Ein-/Ausgang
        Section("Ein- / Ausgang") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("USB-Interface direkt (eigener Treiber)", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Android gibt das Interface frei – andere Apps wie YouTube spielen dann über die normalen Ausgänge des Geräts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = usbDirect, onCheckedChange = {
                    MicSettings.usbDirect = it
                    MicSettings.save(ctx)
                    if (running) {
                        stopAudio(ctx)
                        if (!it) EngineState.message = "Für die Rückgabe an Android das Interface einmal ab- und wieder anstecken."
                    }
                })
            }
            if (usbDirect) {
                val name = UsbDirect.openName ?: UsbDirect.find(ctx)?.let { UsbDirect.label(it) }
                Text(
                    "Eingang: " + (name ?: "kein USB-Audiointerface gefunden"),
                    style = MaterialTheme.typography.bodyMedium
                )
            } else {
                DevicePicker("Eingang (Mikrofon)", inputs, inId) {
                    inSel = it
                    if (running) startAudio(ctx, it, outId, (inputs.firstOrNull { d -> d.id == it }?.channels ?: 2).let { c -> if (MicSettings.only2ch) c.coerceAtMost(2) else c })
                }
            }
            DevicePicker("Ausgang", outputs, outId) {
                outSel = it
                if (running) {
                    if (usbDirect) startAudio(ctx, AudioService.IN_USB_DIRECT, it, 8)
                    else startAudio(ctx, inId, it, inChannels)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val inName = if (actualIn == AudioService.IN_USB_DIRECT) "USB direkt" else inputs.firstOrNull { it.id == actualIn }?.label
                val outName = outputs.firstOrNull { it.id == actualOut }?.label
                Text(
                    if (running) "Läuft: ${inName ?: "?"}  →  ${outName ?: "Gerät #$actualOut"}"
                    else "Ausgang mit Testton prüfen (vorher START)",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (running && outId > 0 && actualOut > 0 && actualOut != outId) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    enabled = running && MicSettings[P.TEST_TONE] < 0.5f,
                    onClick = {
                        MicSettings.set(P.TEST_TONE, 1f)
                        scope.launch {
                            delay(1500)
                            MicSettings.set(P.TEST_TONE, 0f)
                        }
                    }
                ) { Text("Testton") }
            }
            if (running && outId > 0 && actualOut > 0 && actualOut != outId) {
                Text(
                    "Android hat den gewählten Ausgang nicht übernommen und spielt woanders ab.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            if (outDev?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                Text(
                    "Achtung: Über den Gerätelautsprecher kann es pfeifen (Rückkopplung), wenn das Mikrofon nah am Gerät ist.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (outDev?.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                Text(
                    "Hinweis: Bluetooth verzögert den Ton deutlich (oft über 100 ms) – zum Mitsingen besser Kabel verwenden.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            // ---- Eingänge des Interface den Mikrofonen zuordnen
            val channelCount = if (openChannels > 0) openChannels else inChannels
            Text(
                if (openChannels > 0) "Eingänge des Interface ($openChannels geöffnet)"
                else "Eingänge des Interface (laut Gerät $devChannels)",
                style = MaterialTheme.typography.bodyMedium
            )
            for (c in 0 until channelCount.coerceAtMost(8)) {
                Meter("In ${c + 1}", levelFraction(chMeters[c]), levelColor(chMeters[c]))
            }
            ChannelPicker("Mikrofon 1 – Eingang", P.SRC1, channelCount)
            ChannelPicker("Mikrofon 2 – Eingang", P.SRC2, channelCount)
            if (openChannels in 1 until inChannels) {
                Text(
                    "Das Gerät meldet $inChannels Eingänge, Android liefert aber nur $openChannels.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            ParamSlider("Mikrofon 1 – Gain", P.GAIN1, "dB", 1)
            ParamSlider("Mikrofon 2 – Gain", P.GAIN2, "dB", 1)
            ParamSlider("Master-Lautstärke", P.MASTER, "dB", 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Stumm", modifier = Modifier.weight(1f))
                Switch(
                    checked = MicSettings[P.MUTE] > 0.5f,
                    onCheckedChange = { MicSettings.set(P.MUTE, if (it) 1f else 0f) }
                )
            }
        }

        // ---- Erweitert: Aufnahme-Einstellungen (wirken beim nächsten Start, laufend = Neustart)
        Section("Erweitert (Aufnahme)") {
            val restart = {
                if (running) {
                    if (usbDirect) startAudio(ctx, AudioService.IN_USB_DIRECT, outId, 8)
                    else startAudio(ctx, inId, outId, if (MicSettings.only2ch) devChannels.coerceAtMost(2) else devChannels)
                }
            }
            PresetPicker(MicSettings.inputPreset) {
                MicSettings.inputPreset = it
                MicSettings.save(ctx)
                restart()
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Niedrige Latenz", modifier = Modifier.weight(1f))
                Switch(checked = MicSettings.lowLatency, onCheckedChange = {
                    MicSettings.lowLatency = it
                    MicSettings.save(ctx)
                    restart()
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Nur Eingänge 1 und 2 öffnen", modifier = Modifier.weight(1f))
                Switch(checked = MicSettings.only2ch, onCheckedChange = {
                    MicSettings.only2ch = it
                    MicSettings.save(ctx)
                    if (running && !usbDirect) startAudio(ctx, inId, outId, if (it) devChannels.coerceAtMost(2) else devChannels)
                })
            }
            Text(
                "Bricht der Eingang ab oder kommt kein Signal, hier nacheinander andere Einstellungen probieren. " +
                    "Die Statuszeile oben zeigt, wie oft der Eingang neu verbunden werden musste.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ---- EQ
        Section("Equalizer", P.EQ_ON) {
            ParamSlider("Bässe (120 Hz)", P.EQ_LOW, "dB", 1)
            ParamSlider("Mitten", P.EQ_MID, "dB", 1)
            ParamSlider("Mitten-Frequenz", P.EQ_MID_HZ, "Hz", 0)
            ParamSlider("Höhen (8 kHz)", P.EQ_HIGH, "dB", 1)
        }
        Section("Low-Cut (Trittschall)") {
            ParamSlider("Grenzfrequenz (unter 20 Hz = aus)", P.LOWCUT_HZ, "Hz", 0)
        }

        // ---- Kompressor
        Section("Kompressor", P.COMP_ON) {
            ParamSlider("Threshold", P.COMP_THRESH, "dB", 1)
            ParamSlider("Ratio", P.COMP_RATIO, ": 1", 1)
            ParamSlider("Attack", P.COMP_ATTACK, "ms", 0)
            ParamSlider("Release", P.COMP_RELEASE, "ms", 0)
            ParamSlider("Make-up-Gain", P.COMP_MAKEUP, "dB", 1)
        }

        // ---- Delay
        Section("Delay (Echo)", P.DELAY_ON) {
            ParamSlider("Zeit", P.DELAY_TIME, "ms", 0)
            ParamSlider("Feedback", P.DELAY_FEEDBACK, "%", 0, 100f)
            ParamSlider("Anteil", P.DELAY_MIX, "%", 0, 100f)
        }

        // ---- Reverb
        Section("Reverb (Hall)", P.REVERB_ON) {
            ParamSlider("Raumgröße", P.REVERB_SIZE, "%", 0, 100f)
            ParamSlider("Dämpfung", P.REVERB_DAMP, "%", 0, 100f)
            ParamSlider("Anteil", P.REVERB_MIX, "%", 0, 100f)
        }

        TextButton(onClick = { MicSettings.reset() }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
            Text("Alle Einstellungen zurücksetzen")
        }
        Spacer(Modifier.height(24.dp))
    }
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
