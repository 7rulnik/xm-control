package app.sonybuds.ui

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.util.Log
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.sonybuds.bt.BudsConnection
import app.sonybuds.bt.DeviceFinder
import app.sonybuds.protocol.Event
import app.sonybuds.protocol.NoiseControl
import app.sonybuds.protocol.NoiseFormat
import app.sonybuds.protocol.Request
import app.sonybuds.protocol.Requests
import app.sonybuds.protocol.TouchFunction
import app.sonybuds.protocol.TouchModes
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "SonyBuds"

sealed interface Status {
    data object Idle : Status
    data object NeedsPermission : Status
    data object BluetoothOff : Status
    data object NoDevice : Status
    data object Connecting : Status
    data object Connected : Status
    data class Failed(val reason: String) : Status
}

data class Battery(val level: Int, val charging: Boolean)

data class UiState(
    val status: Status = Status.Idle,
    val deviceName: String? = null,
    val left: Battery? = null,
    val right: Battery? = null,
    val case: Battery? = null,
    val noise: NoiseControl? = null,
    val touch: TouchModes? = null,
    val touchBusy: Boolean = false,
    val message: String? = null,
)

class BudsViewModel(app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var connection: BudsConnection? = null
    private var noiseFormat: NoiseFormat? = null
    private var sessionJob: Job? = null

    fun connect() {
        if (sessionJob?.isActive == true) return
        val context = getApplication<Application>()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _state.update { it.copy(status = Status.NeedsPermission) }
            return
        }
        sessionJob = viewModelScope.launch { runSession() }
    }

    fun disconnect() {
        sessionJob?.cancel()
        sessionJob = null
        connection?.close()
        connection = null
        _state.update { it.copy(status = Status.Idle) }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun runSession() {
        val context = getApplication<Application>()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _state.update { it.copy(status = Status.BluetoothOff) }
            return
        }
        val device = DeviceFinder.find(context, adapter)
        if (device == null) {
            _state.update { it.copy(status = Status.NoDevice) }
            return
        }
        _state.update { it.copy(status = Status.Connecting, deviceName = device.alias ?: device.name, message = null) }

        val conn = BudsConnection(device, viewModelScope)
        connection = conn
        val collector = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            conn.events.collect(::onEvent)
        }
        try {
            conn.open()
            _state.update { it.copy(status = Status.Connected) }
            conn.send(Requests.budsBattery())
            conn.send(Requests.caseBattery())
            conn.send(Requests.getTouchModes())
            probeNoiseControl(conn)

            val error = conn.closed.await()
            if (error != null) _state.update { it.copy(status = Status.Failed(error.message ?: "Disconnected")) }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w(TAG, "session failed", e)
            _state.update { it.copy(status = Status.Failed(e.message ?: e.javaClass.simpleName)) }
        } finally {
            collector.cancel()
            conn.close()
            if (connection === conn) connection = null
        }
    }

    /** Asks with each known variant until the earbuds answer one; the answer fixes the format. */
    private suspend fun probeNoiseControl(conn: BudsConnection) = coroutineScope {
        val candidates = (listOfNotNull(noiseFormat) + NoiseFormat.CANDIDATES).distinct()
        val answered = candidates.any { format ->
            val reply = async(start = CoroutineStart.UNDISPATCHED) {
                conn.events.first { it is Event.Noise }
            }
            conn.send(Requests.getNoiseControl(format.kind))
            val got = withTimeoutOrNull(1000) { reply.await() }
            reply.cancel()
            got != null
        }
        if (!answered) Log.w(TAG, "earbuds answered no noise-control variant")
    }

    private fun onEvent(event: Event) {
        when (event) {
            is Event.BudsBattery -> _state.update {
                it.copy(
                    left = Battery(event.left, event.leftCharging).takeIf { event.left > 0 },
                    right = Battery(event.right, event.rightCharging).takeIf { event.right > 0 },
                )
            }
            is Event.CaseBattery -> _state.update {
                it.copy(case = Battery(event.level, event.charging).takeIf { event.level > 0 })
            }
            is Event.Noise -> {
                noiseFormat = event.format
                _state.update { it.copy(noise = event.control) }
            }
            is Event.Touch -> _state.update { it.copy(touch = event.modes) }
            Event.InitReply, is Event.Other -> Unit
        }
    }

    fun setNoise(control: NoiseControl) {
        val format = noiseFormat ?: return
        _state.update { it.copy(noise = control) } // optimistic; the earbuds echo the real value
        sendInBackground(Requests.setNoiseControl(control, format))
    }

    fun setTouch(left: TouchFunction, right: TouchFunction) {
        val conn = connection ?: return
        _state.update { it.copy(touchBusy = true, message = null) }
        viewModelScope.launch {
            try {
                val echo = async(start = CoroutineStart.UNDISPATCHED) {
                    conn.events.first { it is Event.Touch } as Event.Touch
                }
                conn.send(Requests.setTouchModes(left, right))
                val reported = withTimeoutOrNull(2500) { echo.await() }?.modes
                echo.cancel()
                val accepted = reported != null && reported.left == left && reported.right == right
                _state.update {
                    it.copy(
                        touchBusy = false,
                        message = if (accepted) null else "The earbuds didn't accept this combination",
                    )
                }
                if (reported == null) conn.send(Requests.getTouchModes())
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(touchBusy = false, message = e.message) }
            }
        }
    }

    private fun sendInBackground(request: Request) {
        val conn = connection ?: return
        viewModelScope.launch {
            runCatching { conn.send(request) }.onFailure { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(message = e.message) }
            }
        }
    }

    override fun onCleared() {
        disconnect()
    }
}
