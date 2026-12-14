package app.xmcontrol.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import kotlin.math.roundToInt
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.xmcontrol.core.Battery
import app.xmcontrol.core.DeviceSession
import app.xmcontrol.core.DeviceState
import app.xmcontrol.core.GestureAction
import app.xmcontrol.core.GestureConfig
import app.xmcontrol.core.Status
import app.xmcontrol.protocol.EqPresets
import app.xmcontrol.protocol.Gesture
import app.xmcontrol.protocol.NoiseControl
import app.xmcontrol.protocol.NoiseMode
import app.xmcontrol.protocol.Side
import app.xmcontrol.protocol.TouchFunction
import app.xmcontrol.protocol.TouchModes

@Composable
fun MainScreen(
    state: DeviceState,
    gestures: GestureConfig,
    onRetry: () -> Unit,
    onRequestPermission: () -> Unit,
    onNoise: (NoiseControl) -> Unit,
    onTouch: (TouchFunction, TouchFunction) -> Unit,
    onBackground: (Boolean) -> Unit,
    onAnnounce: (Boolean) -> Unit,
    onGestureAction: (Side, Gesture, GestureAction) -> Unit,
    onAssistant: (Boolean) -> Unit,
    callPermissionMissing: Boolean,
    onRequestCallPermission: () -> Unit,
    onLock: (Boolean) -> Unit,
    onPromptVolume: (Int) -> Unit,
    onVoiceGuidance: (Boolean) -> Unit,
    onSelectDevice: (String) -> Unit,
    onEqPreset: (Int) -> Unit,
    onEqBands: (List<Int>) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Header(state, onRetry, onRequestPermission, onSelectDevice)
        LockRow(gestures.locked, onLock)
        if (state.status == Status.Connected) {
            state.noise?.let { NoiseCard(it, onNoise) }
            if (state.eqCaps != null && state.eq != null) EqualizerCard(state, onEqPreset, onEqBands)
            state.touch?.let { TouchCard(it, state.assistant, state.touchBusy, gestures.locked, onTouch, onAssistant) }
        }
        if (state.status == Status.Connected && (state.promptVolume != null || state.voiceGuidance != null)) {
            SoundsCard(state, onPromptVolume, onVoiceGuidance)
        }
        GesturesCard(state, gestures, onBackground, onAnnounce, onGestureAction, callPermissionMissing, onRequestCallPermission)
        state.message?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Header(
    state: DeviceState,
    onRetry: () -> Unit,
    onRequestPermission: () -> Unit,
    onSelectDevice: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DevicePicker(state, onSelectDevice)
        when (val s = state.status) {
            Status.Connected -> BatteryRow(state)
            Status.Connecting, Status.Idle -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.width(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text("Connecting…")
            }
            Status.NeedsPermission -> {
                Text("Needs the Nearby devices permission to talk to the earbuds.")
                Button(onClick = onRequestPermission) { Text("Grant permission") }
            }
            Status.BluetoothOff -> RetryText("Bluetooth is off.", onRetry)
            Status.NoDevice -> RetryText("No paired Sony earbuds found.", onRetry)
            Status.NotConnected -> RetryText("The earbuds aren't connected to this phone.", onRetry)
            Status.InUseElsewhere -> RetryText("Another device is using the controls.", onRetry, button = "Use here")
            is Status.Failed -> RetryText(
                "Couldn't connect: ${s.reason}\nIf Sound Connect or Gadgetbridge is connected to the earbuds, close it.",
                onRetry,
            )
        }
    }
}

@Composable
private fun EqualizerCard(state: DeviceState, onPreset: (Int) -> Unit, onBands: (List<Int>) -> Unit) {
    val caps = state.eqCaps ?: return
    val eq = state.eq ?: return
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Equalizer", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                var open by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton(onClick = { open = true }) { Text(EqPresets.name(eq.preset)) }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        for (code in caps.presets) {
                            DropdownMenuItem(
                                text = { Text(EqPresets.name(code)) },
                                onClick = {
                                    open = false
                                    onPreset(code)
                                },
                            )
                        }
                    }
                }
            }
            eq.bands.forEachIndexed { i, raw ->
                var value by remember(raw, i) { mutableFloatStateOf(raw.toFloat()) }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(36.dp)) {
                    Text(
                        bandLabel(state.eqHz?.getOrNull(i)),
                        modifier = Modifier.width(40.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Slider(
                        value = value,
                        onValueChange = { value = it },
                        onValueChangeFinished = {
                            onBands(eq.bands.toMutableList().also { it[i] = value.roundToInt() })
                        },
                        valueRange = 0f..(caps.steps - 1).toFloat(),
                        steps = (caps.steps - 2).coerceAtLeast(0),
                        modifier = Modifier.weight(1f),
                    )
                    val offset = value.roundToInt() - caps.flat
                    Text(
                        if (offset > 0) "+$offset" else "$offset",
                        modifier = Modifier.width(28.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (eq.preset != caps.manualCode) {
                Text("Moving a band switches to Manual.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun bandLabel(hz: Int?): String = when {
    hz == null -> ""
    hz == 0 -> "Bass" // Clear Bass on the old protocol
    hz % 1000 != 0 && hz > 1000 -> "%.1fk".format(hz / 1000.0)
    hz >= 1000 -> "${hz / 1000}k"
    else -> "$hz"
}

@Composable
private fun SoundsCard(state: DeviceState, onPromptVolume: (Int) -> Unit, onVoiceGuidance: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Earbud sounds", style = MaterialTheme.typography.titleMedium)
            state.promptVolume?.let { current ->
                var volume by remember(current) { mutableFloatStateOf(current.toFloat()) }
                Text(
                    "Tap and notification sound volume: ${volume.toInt().let { if (it > 0) "+$it" else "$it" }}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = volume,
                    onValueChange = { volume = it },
                    onValueChangeFinished = { onPromptVolume(volume.toInt()) },
                    valueRange = -2f..2f,
                    steps = 3,
                )
                Text(
                    "Also sets the voice guidance volume. −2 is the lowest the earbuds accept; taps can't be fully silenced.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            state.voiceGuidance?.let { enabled ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Voice guidance", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Earbuds' own voice prompts (battery, connection, mode names).",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(checked = enabled, onCheckedChange = onVoiceGuidance)
                }
            }
        }
    }
}

@Composable
private fun LockRow(locked: Boolean, onLock: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Touch lock", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (locked) "All touches are ignored. Unlock here, in the notification or the XM lock tile."
                    else "For rain: ignore every touch. Also in Quick Settings (XM lock tile).",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(checked = locked, onCheckedChange = onLock)
        }
    }
}

@Composable
private fun DevicePicker(state: DeviceState, onSelect: (String) -> Unit) {
    val title = state.deviceName ?: "Sony headphones"
    if (state.devices.size <= 1) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        return
    }
    var open by remember { mutableStateOf(false) }
    Box {
        androidx.compose.material3.TextButton(onClick = { open = true }) {
            Text("$title ▾", style = MaterialTheme.typography.headlineSmall)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (device in state.devices) {
                DropdownMenuItem(
                    text = { Text(device.name + if (device.connected) "  · connected" else "") },
                    onClick = {
                        open = false
                        onSelect(device.address)
                    },
                )
            }
        }
    }
}

@Composable
private fun RetryText(text: String, onRetry: () -> Unit, button: String = "Retry") {
    Text(text, style = MaterialTheme.typography.bodyMedium)
    Button(onClick = onRetry) { Text(button) }
}

@Composable
private fun BatteryRow(state: DeviceState) {
    fun label(name: String, b: Battery?) = b?.let { "$name ${it.level}%${if (it.charging) " ⚡" else ""}" }
    val parts = listOfNotNull(
        label("Battery", state.battery),
        label("L", state.left),
        label("R", state.right),
        label("Case", state.case),
    )
    Text(
        if (parts.isEmpty()) "Battery: …" else parts.joinToString("   "),
        style = MaterialTheme.typography.titleMedium,
    )
}

@Composable
private fun NoiseCard(noise: NoiseControl, onNoise: (NoiseControl) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Noise control", style = MaterialTheme.typography.titleMedium)
            val modes = listOf(
                NoiseMode.NOISE_CANCELLING to "Cancelling",
                NoiseMode.AMBIENT to "Ambient",
                NoiseMode.OFF to "Off",
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                modes.forEachIndexed { i, (mode, label) ->
                    SegmentedButton(
                        selected = noise.mode == mode,
                        onClick = { onNoise(noise.copy(mode = mode)) },
                        shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                    ) { Text(label) }
                }
            }
            if (noise.mode == NoiseMode.AMBIENT) {
                var level by remember(noise.ambientLevel) { mutableFloatStateOf(noise.ambientLevel.toFloat()) }
                Text("Ambient level: ${level.toInt()}", style = MaterialTheme.typography.bodyMedium)
                Slider(
                    value = level,
                    onValueChange = { level = it },
                    onValueChangeFinished = { onNoise(noise.copy(ambientLevel = level.toInt())) },
                    valueRange = 1f..20f,
                    steps = 18,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Focus on voice", modifier = Modifier.weight(1f))
                    Switch(
                        checked = noise.focusOnVoice,
                        onCheckedChange = { onNoise(noise.copy(focusOnVoice = it)) },
                    )
                }
            }
        }
    }
}

private val touchOptions = listOf(
    TouchFunction.NOISE_CONTROL to "Noise",
    TouchFunction.PLAYBACK to "Playback",
    TouchFunction.NONE to "None (custom)",
)

@Composable
private fun TouchCard(
    modes: TouchModes,
    assistant: Int?,
    busy: Boolean,
    locked: Boolean,
    onTouch: (TouchFunction, TouchFunction) -> Unit,
    onAssistant: (Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Touch controls", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (busy) CircularProgressIndicator(modifier = Modifier.width(20.dp), strokeWidth = 2.dp)
            }
            if (locked) Text("Locked: both earbuds are set to None until you unlock.", style = MaterialTheme.typography.bodySmall)
            TouchRow("Left", modes.left, modes.leftCode, enabled = !busy && !locked) { f ->
                onTouch(f, modes.right ?: TouchFunction.PLAYBACK)
            }
            TouchRow("Right", modes.right, modes.rightCode, enabled = !busy && !locked) { f ->
                onTouch(modes.left ?: TouchFunction.NOISE_CONTROL, f)
            }
            val hasPlayback = modes.left == TouchFunction.PLAYBACK || modes.right == TouchFunction.PLAYBACK
            if (hasPlayback) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Hold Playback earbud for assistant", modifier = Modifier.weight(1f))
                    Switch(
                        checked = assistant != null && assistant != DeviceSession.ASSISTANT_OFF,
                        onCheckedChange = onAssistant,
                        enabled = !busy && !locked && assistant != null,
                    )
                }
            } else {
                Text(
                    "No earbud has Playback, so touch-and-hold for the assistant is off.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun TouchRow(
    side: String,
    current: TouchFunction?,
    rawCode: Int,
    enabled: Boolean,
    onSelect: (TouchFunction) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            if (current == null) "$side (unknown function 0x%02x)".format(rawCode) else side,
            style = MaterialTheme.typography.bodyMedium,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            touchOptions.forEachIndexed { i, (function, label) ->
                SegmentedButton(
                    selected = current == function,
                    onClick = { if (current != function) onSelect(function) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(i, touchOptions.size),
                    icon = {},
                ) { Text(label, maxLines = 1) }
            }
        }
    }
}

private val gestureNames = listOf(
    Gesture.TAP to "Tap",
    Gesture.DOUBLE_TAP to "Double tap",
    Gesture.TRIPLE_TAP to "Triple tap",
    Gesture.HOLD to "Touch and hold",
)

@Composable
private fun GesturesCard(
    state: DeviceState,
    config: GestureConfig,
    onBackground: (Boolean) -> Unit,
    onAnnounce: (Boolean) -> Unit,
    onAction: (Side, Gesture, GestureAction) -> Unit,
    callPermissionMissing: Boolean,
    onRequestCallPermission: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Custom gestures", style = MaterialTheme.typography.titleMedium)
            Text(
                if (state.overEar) {
                    "Swipes and double tap stay with the headphones; touch and hold is yours " +
                        "while the headphones' own assistant is off."
                } else {
                    "An earbud set to None (custom) runs these actions instead. " +
                        "Both can be None; the app then turns off touch-and-hold assistant."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Work in background", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Keeps a connection with a notification. Off: only while this screen is open.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = config.background, onCheckedChange = onBackground)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Announce noise control", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Says the new mode in the earbuds when a gesture changes it.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = config.announce, onCheckedChange = onAnnounce)
            }

            val touch = state.touch
            val customSides = listOfNotNull(
                Side.LEFT.takeIf { touch?.left == TouchFunction.NONE },
                Side.RIGHT.takeIf { touch?.right == TouchFunction.NONE },
            )
            if (state.overEar) {
                Text("Touch panel", style = MaterialTheme.typography.labelLarge)
                ActionPicker("Touch and hold", config.action(Side.RIGHT, Gesture.HOLD)) {
                    onAction(Side.RIGHT, Gesture.HOLD, it)
                }
                if (state.assistant != null && state.assistant != DeviceSession.ASSISTANT_OFF) {
                    Text(
                        "The headphones' assistant uses hold right now; turn it off in Sony's settings to use this.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (touch != null && customSides.isEmpty()) {
                Text(
                    "Set one earbud to None (custom) above to use these.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            for (side in customSides) {
                Text(if (side == Side.LEFT) "Left earbud" else "Right earbud", style = MaterialTheme.typography.labelLarge)
                for ((gesture, name) in gestureNames) {
                    ActionPicker(name, config.action(side, gesture)) { onAction(side, gesture, it) }
                }
            }
            if (customSides.isNotEmpty() && config.usesCalls && callPermissionMissing) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Allow the app to answer and end calls with Play / pause.",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onRequestCallPermission) { Text("Allow") }
                }
            }
            state.lastGesture?.let {
                Text("Last: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun ActionPicker(label: String, current: GestureAction, onSelect: (GestureAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            OutlinedButton(onClick = { open = true }) { Text(current.label, maxLines = 1) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (action in GestureAction.entries) {
                    DropdownMenuItem(
                        text = { Text(action.label) },
                        onClick = {
                            open = false
                            onSelect(action)
                        },
                    )
                }
            }
        }
    }
}
