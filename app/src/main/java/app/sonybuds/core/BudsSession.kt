package app.sonybuds.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import app.sonybuds.bt.BudsConnection
import app.sonybuds.bt.DeviceFinder
import app.sonybuds.protocol.Event
import app.sonybuds.protocol.Gesture
import app.sonybuds.protocol.NoiseControl
import app.sonybuds.protocol.NoiseFormat
import app.sonybuds.protocol.NoiseMode
import app.sonybuds.protocol.Request
import app.sonybuds.protocol.Requests
import app.sonybuds.protocol.Side
import app.sonybuds.protocol.TouchFunction
import app.sonybuds.protocol.TouchModes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    /** Paired, but not connected to this phone right now (in the case, or only on another device). */
    data object NotConnected : Status
    data object Connecting : Status
    data object Connected : Status
    data class Failed(val reason: String) : Status
}

data class Battery(val level: Int, val charging: Boolean)

data class BudsState(
    val status: Status = Status.Idle,
    val deviceName: String? = null,
    val left: Battery? = null,
    val right: Battery? = null,
    val case: Battery? = null,
    val noise: NoiseControl? = null,
    val touch: TouchModes? = null,
    val touchBusy: Boolean = false,
    val message: String? = null,
    val lastGesture: String? = null,
)

/**
 * The one control connection to the earbuds, shared by the screen and the background service.
 * It is open while anyone holds it ([acquire]/[release]). With the background service holding it,
 * it reconnects by itself whenever the earbuds come back.
 */
@SuppressLint("StaticFieldLeak") // application context only
object BudsSession {
    const val OWNER_UI = "ui"
    const val OWNER_SERVICE = "service"

    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(BudsState())
    val state: StateFlow<BudsState> = _state.asStateFlow()

    private val holders = mutableSetOf<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null
    private var connection: BudsConnection? = null
    private var noiseFormat: NoiseFormat? = null
    /** A gesture changed noise control; announce the earbuds' confirmation if it comes before this. */
    private var announceUntil = 0L

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    fun acquire(owner: String) {
        holders += owner
        if (loopJob?.isActive == true) wake.trySend(Unit) else loopJob = scope.launch { loop() }
    }

    fun release(owner: String) {
        holders -= owner
        if (holders.isNotEmpty()) return
        loopJob?.cancel()
        loopJob = null
        connection?.close()
        connection = null
        _state.update { it.copy(status = Status.Idle) }
    }

    /** Try to connect now: retry button, or Bluetooth told us the earbuds showed up. */
    fun poke() {
        wake.trySend(Unit)
    }

    private suspend fun loop() {
        var failures = 0
        while (holders.isNotEmpty()) {
            wake.tryReceive() // drop stale pokes
            if (runOnce()) failures = 0 else failures++
            if (OWNER_SERVICE in holders) {
                // Background: come back on a Bluetooth event, or poll slowly as a fallback.
                val wait = if (failures == 0) 2_000L else if (failures <= 3) 10_000L else 5 * 60_000L
                withTimeoutOrNull(wait) { wake.receive() }
            } else {
                wake.receive() // screen only: wait for Retry
            }
        }
    }

    /** One connection attempt and session. Returns true if it got connected at all. */
    private suspend fun runOnce(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _state.update { it.copy(status = Status.NeedsPermission) }
            return false
        }
        return connectAndServe()
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndServe(): Boolean {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _state.update { it.copy(status = Status.BluetoothOff) }
            return false
        }
        val device = DeviceFinder.find(context, adapter)
        if (device == null) {
            _state.update { it.copy(status = Status.NoDevice) }
            return false
        }
        _state.update { it.copy(deviceName = device.alias ?: device.name) }
        if (device !in DeviceFinder.connectedAudioDevices(context, adapter)) {
            _state.update { it.copy(status = Status.NotConnected) }
            return false
        }
        _state.update { it.copy(status = Status.Connecting, message = null) }

        val conn = BudsConnection(device, scope)
        connection = conn
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) { conn.events.collect(::onEvent) }
        var connected = false
        try {
            conn.open()
            connected = true
            _state.update { it.copy(status = Status.Connected) }
            if (GestureSettings.config.value.announce) Announcer.warmUp()
            conn.send(Requests.budsBattery())
            conn.send(Requests.caseBattery())
            conn.send(Requests.getTouchModes())
            probeNoiseControl(conn)

            val error = conn.closed.await()
            if (error != null) {
                Log.i(TAG, "link lost: ${error.message}")
                _state.update { it.copy(status = Status.NotConnected) }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w(TAG, "session failed", e)
            _state.update { it.copy(status = Status.Failed(e.message ?: e.javaClass.simpleName)) }
        } finally {
            collector.cancel()
            conn.close()
            if (connection === conn) connection = null
        }
        return connected
    }

    /** Asks with each known variant until the earbuds answer one; the answer fixes the format. */
    private suspend fun probeNoiseControl(conn: BudsConnection) = coroutineScope {
        val candidates = (listOfNotNull(noiseFormat) + NoiseFormat.CANDIDATES).distinct()
        val answered = candidates.any { format ->
            val reply = async(start = CoroutineStart.UNDISPATCHED) { conn.events.first { it is Event.Noise } }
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
                if (SystemClock.elapsedRealtime() < announceUntil) {
                    announceUntil = 0
                    if (GestureSettings.config.value.announce) Announcer.say(spoken(event.control.mode))
                }
            }
            is Event.Touch -> _state.update { it.copy(touch = event.modes) }
            is Event.Key -> onGesture(event.side, event.gesture)
            Event.InitReply, is Event.Other -> Unit
        }
    }

    /** Only gestures on a sensor set to None are ours; the others already did their firmware action. */
    private fun onGesture(side: Side, gesture: Gesture) {
        val touch = _state.value.touch ?: return
        val function = if (side == Side.LEFT) touch.left else touch.right
        if (function != TouchFunction.NONE) return
        val action = GestureSettings.config.value.action(side, gesture)
        Log.i(TAG, "gesture $side $gesture -> $action")
        GestureActions.perform(context, action)
        val sideName = if (side == Side.LEFT) "Left" else "Right"
        val gestureName = when (gesture) {
            Gesture.TAP -> "tap"
            Gesture.DOUBLE_TAP -> "double tap"
            Gesture.TRIPLE_TAP -> "triple tap"
        }
        _state.update { it.copy(lastGesture = "$sideName $gestureName → ${action.label}") }
    }

    fun setNoise(control: NoiseControl) {
        val format = noiseFormat ?: return
        _state.update { it.copy(noise = control) } // optimistic; the earbuds echo the real value
        send(Requests.setNoiseControl(control, format))
    }

    /** Used by gestures: switches mode and announces the result once the earbuds confirm it. */
    fun changeNoise(next: (NoiseMode) -> NoiseMode) {
        val current = _state.value.noise ?: return
        announceUntil = SystemClock.elapsedRealtime() + 2_000
        setNoise(current.copy(mode = next(current.mode)))
    }

    private fun spoken(mode: NoiseMode) = when (mode) {
        NoiseMode.NOISE_CANCELLING -> "Noise cancelling"
        NoiseMode.AMBIENT -> "Ambient sound"
        NoiseMode.OFF -> "Noise control off"
    }

    fun setTouch(left: TouchFunction, right: TouchFunction) {
        val conn = connection ?: return
        _state.update { it.copy(touchBusy = true, message = null) }
        scope.launch {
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
                if (e is CancellationException) throw e
                _state.update { it.copy(touchBusy = false, message = e.message) }
            }
        }
    }

    private fun send(request: Request) {
        val conn = connection ?: return
        scope.launch {
            try {
                conn.send(request)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(message = e.message) }
            }
        }
    }
}
