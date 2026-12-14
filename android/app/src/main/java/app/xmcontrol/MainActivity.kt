package app.xmcontrol

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.xmcontrol.core.DeviceSession
import app.xmcontrol.core.GestureSettings
import app.xmcontrol.core.Status
import app.xmcontrol.service.GestureService
import app.xmcontrol.ui.MainScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Make sure the background service runs if it is switched on (e.g. after a force-stop).
        if (GestureSettings.config.value.background && hasBluetoothPermission()) GestureService.start(this)

        setContent {
            val context = LocalContext.current
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            MaterialTheme(colorScheme = colors) {
                Surface {
                    val state by DeviceSession.state.collectAsStateWithLifecycle()
                    val gestures by GestureSettings.config.collectAsStateWithLifecycle()

                    val bluetoothPermission = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission(),
                    ) { granted -> if (granted) DeviceSession.poke() }
                    var callPermissionMissing by remember { mutableStateOf(!hasCallPermission()) }
                    val callPermission = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission(),
                    ) { granted -> callPermissionMissing = !granted }
                    val notificationPermission = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission(),
                    ) { /* the service runs either way; this only makes its notification visible */ }

                    // The screen holds the connection while it is visible.
                    LifecycleStartEffect(Unit) {
                        DeviceSession.acquire(DeviceSession.OWNER_UI)
                        onStopOrDispose { DeviceSession.release(DeviceSession.OWNER_UI) }
                    }
                    LaunchedEffect(state.status) {
                        if (state.status == Status.NeedsPermission) {
                            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                    }

                    MainScreen(
                        state = state,
                        gestures = gestures,
                        onRetry = DeviceSession::connectHere,
                        onRequestPermission = { bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                        onNoise = DeviceSession::setNoise,
                        onTouch = DeviceSession::setTouch,
                        onBackground = { enabled ->
                            GestureSettings.setBackground(enabled)
                            if (enabled) {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                                    != PackageManager.PERMISSION_GRANTED
                                ) {
                                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                GestureService.start(context)
                            } else {
                                GestureService.stop(context)
                            }
                        },
                        onAnnounce = GestureSettings::setAnnounce,
                        onGestureAction = GestureSettings::setAction,
                        onAssistant = DeviceSession::setAssistant,
                        callPermissionMissing = callPermissionMissing,
                        onRequestCallPermission = { callPermission.launch(Manifest.permission.ANSWER_PHONE_CALLS) },
                        onLock = DeviceSession::setLocked,
                        onPromptVolume = DeviceSession::setPromptVolume,
                        onVoiceGuidance = DeviceSession::setVoiceGuidance,
                        onSelectDevice = DeviceSession::selectDevice,
                        onEqPreset = DeviceSession::setEqPreset,
                        onEqBands = DeviceSession::setEqBands,
                    )
                }
            }
        }
    }

    private fun hasCallPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED

    private fun hasBluetoothPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
