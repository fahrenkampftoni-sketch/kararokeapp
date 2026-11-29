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
    AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line"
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
    am.getDevices(flag).filter { it.type !in hiddenTypes }.map { d ->
        val product = d.productName?.toString().orEmpty()
        val builtin = d.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        val label = if (builtin || product.isBlank()) typeName(d.type) else "${typeName(d.type)}: $product"
        val ch = (d.channelCounts.maxOrNull() ?: 2).coerceIn(1, 2)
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

/** Ausgang: bevorzugt den normalen Geräteausgang (nicht das USB-Interface). */
private fun effectiveOutput(list: List<Dev>, sel: Int): Int {
    if (sel == 0 || list.any { it.id == sel }) return sel
    val order = listOf(
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
    )
    for (t in order) list.firstOrNull { it.type == t }?.let { return it.id }
    return 0
}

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
    val inChannels = inputs.firstOrNull { it.id == inId }?.channels ?: 2
    val outDev = outputs.firstOrNull { it.id == outId }

    val running = EngineState.running
    val start = { startAudio(ctx, inId, outId, inChannels) }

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
    LaunchedEffect(running) {
        val m = FloatArray(3)
        if (!running) {
            meterIn = 0f; meterOut = 0f; meterGr = 0f
        }
        while (running) {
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
            DevicePicker("Eingang (Mikrofon)", inputs, inId) {
                inSel = it
                if (running) startAudio(ctx, it, outId, inputs.firstOrNull { d -> d.id == it }?.channels ?: 2)
            }
            DevicePicker("Ausgang", outputs, outId) {
                outSel = it
                if (running) startAudio(ctx, inId, it, inChannels)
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
            Text("Mikrofon-Kanäle des Interface", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("1 + 2", "nur 1", "nur 2").forEachIndexed { i, label ->
                    val selected = MicSettings[P.INPUT_MODE].toInt() == i
                    if (selected) Button(onClick = {}) { Text(label) }
                    else OutlinedButton(onClick = { MicSettings.set(P.INPUT_MODE, i.toFloat()) }) { Text(label) }
                }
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

@Composable
private fun DevicePicker(title: String, devices: List<Dev>, selectedId: Int, onSelect: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val auto = "Automatisch (Systemstandard)"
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
