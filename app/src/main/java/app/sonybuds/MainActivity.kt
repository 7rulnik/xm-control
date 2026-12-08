package app.sonybuds

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.sonybuds.ui.BudsScreen
import app.sonybuds.ui.BudsViewModel
import app.sonybuds.ui.Status

class MainActivity : ComponentActivity() {
    private val viewModel: BudsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val context = LocalContext.current
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            MaterialTheme(colorScheme = colors) {
                Surface {
                    val state by viewModel.state.collectAsStateWithLifecycle()
                    val permission = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission(),
                    ) { granted -> if (granted) viewModel.connect() }

                    // Talk to the earbuds only while the app is on screen.
                    LifecycleStartEffect(Unit) {
                        viewModel.connect()
                        onStopOrDispose { viewModel.disconnect() }
                    }
                    LaunchedEffect(state.status) {
                        if (state.status == Status.NeedsPermission) {
                            permission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        }
                    }

                    BudsScreen(
                        state = state,
                        onRetry = viewModel::connect,
                        onRequestPermission = { permission.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                        onNoise = viewModel::setNoise,
                        onTouch = viewModel::setTouch,
                    )
                }
            }
        }
    }
}
