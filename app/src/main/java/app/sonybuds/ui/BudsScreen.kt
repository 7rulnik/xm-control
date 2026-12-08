package app.sonybuds.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.sonybuds.protocol.NoiseControl
import app.sonybuds.protocol.NoiseMode
import app.sonybuds.protocol.TouchFunction
import app.sonybuds.protocol.TouchModes

@Composable
fun BudsScreen(
    state: UiState,
    onRetry: () -> Unit,
    onRequestPermission: () -> Unit,
    onNoise: (NoiseControl) -> Unit,
    onTouch: (TouchFunction, TouchFunction) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Header(state, onRetry, onRequestPermission)
        if (state.status == Status.Connected) {
            state.noise?.let { NoiseCard(it, onNoise) }
            state.touch?.let { TouchCard(it, state.touchBusy, onTouch) }
        }
        state.message?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Header(state: UiState, onRetry: () -> Unit, onRequestPermission: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(state.deviceName ?: "Earbuds", style = MaterialTheme.typography.headlineSmall)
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
            is Status.Failed -> RetryText(
                "Couldn't connect: ${s.reason}\nIf Sound Connect or Gadgetbridge is connected to the earbuds, close it.",
                onRetry,
            )
        }
    }
}

@Composable
private fun RetryText(text: String, onRetry: () -> Unit) {
    Text(text, style = MaterialTheme.typography.bodyMedium)
    Button(onClick = onRetry) { Text("Retry") }
}

@Composable
private fun BatteryRow(state: UiState) {
    fun label(name: String, b: Battery?) = b?.let { "$name ${it.level}%${if (it.charging) " ⚡" else ""}" }
    val parts = listOfNotNull(label("L", state.left), label("R", state.right), label("Case", state.case))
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
    TouchFunction.VOLUME to "Volume",
    TouchFunction.NONE to "None",
)

@Composable
private fun TouchCard(modes: TouchModes, busy: Boolean, onTouch: (TouchFunction, TouchFunction) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Touch controls", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (busy) CircularProgressIndicator(modifier = Modifier.width(20.dp), strokeWidth = 2.dp)
            }
            TouchRow("Left", modes.left, modes.leftCode, enabled = !busy) { f ->
                onTouch(f, modes.right ?: TouchFunction.PLAYBACK)
            }
            TouchRow("Right", modes.right, modes.rightCode, enabled = !busy) { f ->
                onTouch(modes.left ?: TouchFunction.NOISE_CONTROL, f)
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
