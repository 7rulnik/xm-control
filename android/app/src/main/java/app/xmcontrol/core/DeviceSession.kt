package app.xmcontrol.core

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import app.xmcontrol.bt.SonyConnection
import app.xmcontrol.bt.DeviceFinder
import app.xmcontrol.protocol.EqCapability
import app.xmcontrol.protocol.Event
import app.xmcontrol.protocol.Gesture
import app.xmcontrol.protocol.NoiseControl
import app.xmcontrol.protocol.NoiseFormat
import app.xmcontrol.protocol.NoiseMode
import app.xmcontrol.protocol.Request
import app.xmcontrol.protocol.Requests
import app.xmcontrol.protocol.Side
import app.xmcontrol.protocol.TouchFunction
import app.xmcontrol.protocol.TouchModes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "XmControl"

sealed interface Status {
    data object Idle : Status
    data object NeedsPermission : Status
    data object BluetoothOff : Status
    data object NoDevice : Status
    /** Paired, but not connected to this phone right now (in the case, or only on another device). */
    data object NotConnected : Status
    /**
     * Connected to this phone, but another device took the control connection (the earbuds keep
     * only one). Never taken back by itself: only on Use here, or when the earbuds reconnect.
     */
    data object InUseElsewhere : Status
    data object Connecting : Status
    data object Connected : Status
    data class Failed(val reason: String) : Status
}

data class Battery(val level: Int, val charging: Boolean)

data class DeviceInfo(val address: String, val name: String, val connected: Boolean)

data class DeviceState(
    val status: Status = Status.Idle,
    val deviceName: String? = null,
    val deviceAddress: String? = null,
    /** Over-ear headphones (WH-…): one battery, touch panel; else earbuds. */
    val overEar: Boolean = false,
    /** Over-ear touch panel on/off; null if unknown. */
    val panelEnabled: Boolean? = null,
    /** Paired Sony devices to choose from. */
    val devices: List<DeviceInfo> = emptyList(),
    /** Single battery (over-ear headphones). */
    val battery: Battery? = null,
    val left: Battery? = null,
    val right: Battery? = null,
    val case: Battery? = null,
    val noise: NoiseControl? = null,
    val touch: TouchModes? = null,
    /** Touch-and-hold voice assistant code (ff = off); it needs a Playback sensor to live on. */
    val assistant: Int? = null,
    val voiceGuidance: Boolean? = null,
    val promptVolume: Int? = null,
    val eqCaps: app.xmcontrol.protocol.EqCapability? = null,
    val eq: app.xmcontrol.protocol.EqState? = null,
    val eqHz: List<Int>? = null,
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
object DeviceSession {
    const val OWNER_UI = "ui"
    const val OWNER_SERVICE = "service"
    private const val OWNER_DEBUG = "debug"
    const val ASSISTANT_OFF = 0xff
    private const val ASSISTANT_PHONE = 0x30

    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(DeviceState())
    val state: StateFlow<DeviceState> = _state.asStateFlow()

    private val holders = mutableSetOf<String>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var loopJob: Job? = null
    private var connection: SonyConnection? = null
    private var noiseFormat: NoiseFormat? = null
    private var oldProtocol = false
    private var debugRelease: Job? = null
    /** A gesture changed noise control; announce the earbuds' confirmation if it comes before this. */
    private var announceUntil = 0L
    /** Earbuds another device took the control connection from; left alone until asked or until they disconnect. */
    private var yielded: String? = null
    /** Counts [connectHere] calls, so a request made while a lost link is being checked wins. */
    private var connectRequests = 0

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    /**
     * Devices for the picker: the ones connected to the phone now, plus the one in use or chosen.
     * Old pairings (a WF-1000XM4 from years ago) stay hidden until they connect.
     */
    @SuppressLint("MissingPermission")
    private fun pickerDevices(
        adapter: android.bluetooth.BluetoothAdapter,
        connected: Set<android.bluetooth.BluetoothDevice>,
    ): List<DeviceInfo> {
        val keep = setOfNotNull(_state.value.deviceAddress, GestureSettings.preferredDevice)
        return DeviceFinder.candidates(adapter)
            .filter { it in connected || it.address in keep }
            .map { DeviceInfo(it.address, it.alias ?: it.name ?: it.address, it in connected) }
    }

    /** Re-reads which devices are connected, for the picker (screen opened, Bluetooth event). */
    @SuppressLint("MissingPermission")
    fun refreshDevices() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) return
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        if (!adapter.isEnabled) return
        scope.launch {
            val connected = DeviceFinder.connectedAudioDevices(context, adapter)
            _state.update { it.copy(devices = pickerDevices(adapter, connected)) }
        }
    }

    fun acquire(owner: String) {
        if (owner == OWNER_UI) refreshDevices()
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

    /** Bluetooth told us something changed: worth trying again, unless another device has the earbuds. */
    fun poke() {
        refreshDevices()
        wake.trySend(Unit)
    }

    /** Asked for on this phone (Retry, Use here): connect, taking the control connection back from another device. */
    fun connectHere() {
        yielded = null
        connectRequests++
        poke()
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
        val connectedNow = DeviceFinder.connectedAudioDevices(context, adapter)
        _state.update { it.copy(devices = pickerDevices(adapter, connectedNow)) }
        val device = DeviceFinder.find(context, adapter, GestureSettings.preferredDevice)
        if (device == null) {
            _state.update { it.copy(status = Status.NoDevice) }
            return false
        }
        if (_state.value.deviceAddress != device.address) {
            noiseFormat = null
            _state.update { DeviceState(devices = it.devices, lastGesture = it.lastGesture) }
        }
        _state.update {
            it.copy(
                deviceName = device.alias ?: device.name,
                deviceAddress = device.address,
                overEar = app.xmcontrol.bt.isOverEar(device.name),
            )
        }
        if (device !in connectedNow) {
            if (yielded == device.address) yielded = null // the next time they connect, they're ours again
            _state.update { it.copy(status = Status.NotConnected) }
            return false
        }
        if (yielded == device.address) {
            _state.update { it.copy(status = Status.InUseElsewhere) }
            return false
        }
        _state.update { it.copy(status = Status.Connecting, message = null) }

        val conn = SonyConnection(device, scope)
        connection = conn
        val collector = scope.launch(start = CoroutineStart.UNDISPATCHED) { conn.events.collect(::onEvent) }
        var connected = false
        try {
            conn.open()
            connected = true
            _state.update { it.copy(status = Status.Connected) }
            if (GestureSettings.config.value.announce) Announcer.warmUp()
            if (conn.oldProtocol) startOldProtocol(conn) else startNewProtocol(conn)

            val error = conn.closed.await()
            if (error != null) {
                Log.i(TAG, "link lost: ${error.message}")
                _state.update { it.copy(status = Status.NotConnected) }
                if (takenByAnotherDevice(adapter, device)) {
                    Log.i(TAG, "another device has the control connection: not taking it back")
                    yielded = device.address
                    _state.update { it.copy(status = Status.InUseElsewhere) }
                }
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

    /**
     * The earbuds keep one control connection and close ours when another device opens one. If they
     * are still connected to this phone a moment later, that is what happened: powering off or going
     * in the case drops the audio connection too, within a second or so.
     */
    @SuppressLint("MissingPermission")
    private suspend fun takenByAnotherDevice(
        adapter: android.bluetooth.BluetoothAdapter,
        device: android.bluetooth.BluetoothDevice,
    ): Boolean {
        val requests = connectRequests
        delay(3_000)
        return requests == connectRequests && device in DeviceFinder.connectedAudioDevices(context, adapter)
    }

    /** Asks with each known variant until the earbuds answer one; the answer fixes the format. */
    private suspend fun probeNoiseControl(conn: SonyConnection) = coroutineScope {
        val candidates = (listOfNotNull(noiseFormat) + NoiseFormat.candidates(_state.value.overEar)).distinct()
        val answered = candidates.any { format ->
            val reply = async(start = CoroutineStart.UNDISPATCHED) { conn.events.first { it is Event.Noise } }
            conn.send(Requests.getNoiseControl(format.kind))
            val got = withTimeoutOrNull(1000) { reply.await() }
            reply.cancel()
            got != null
        }
        if (!answered) Log.w(TAG, "earbuds answered no noise-control variant")
    }

    /** Old protocol (WH-1000XM3): only what is known to be safe; the rest is explored first. */
    private suspend fun startOldProtocol(conn: SonyConnection) {
        oldProtocol = true
        conn.send(Requests.batteryV1(0x00))
        noiseFormat = NoiseFormat.V1
        conn.send(Requests.getNoiseControl(0x02))
        // No capability query on the old protocol: Clear Bass + 5 bands is fixed.
        _state.update { it.copy(eqCaps = EqCapability.V1, eqHz = EqCapability.V1_HZ) }
        conn.send(Requests.getEq(0x01))
        conn.send(Requests.getPanel(old = true))
        applyLock(conn, announce = false)
    }

    private suspend fun startNewProtocol(conn: SonyConnection) {
        oldProtocol = false
        if (_state.value.overEar) {
            conn.send(Requests.singleBattery())
            conn.send(Requests.getPanel())
        } else {
            conn.send(Requests.budsBattery())
            conn.send(Requests.caseBattery())
            conn.send(Requests.getTouchModes())
        }
        conn.send(Requests.getVoiceAssistant())
        conn.send(Requests.getVoiceGuidance())
        conn.send(Requests.getPromptVolume())
        probeNoiseControl(conn)
        probeEqualizer(conn)
        applyLock(conn, announce = false)
    }

    /** Asks which equalizer the device has (type 04 on the XM6, 00 on older models), then its state. */
    private suspend fun probeEqualizer(conn: SonyConnection) = coroutineScope {
        for (type in listOf(0x04, 0x00)) {
            val reply = async(start = CoroutineStart.UNDISPATCHED) { conn.events.first { it is Event.EqCaps } }
            conn.send(Requests.getEqCapability(type))
            val caps = withTimeoutOrNull(1000) { reply.await() }
            reply.cancel()
            if (caps != null) {
                conn.send(Requests.getEqFrequencies(type))
                conn.send(Requests.getEq(type))
                return@coroutineScope
            }
        }
    }

    private fun onEvent(event: Event) {
        when (event) {
            is Event.EarbudsBattery -> _state.update {
                it.copy(
                    left = Battery(event.left, event.leftCharging).takeIf { event.left > 0 },
                    right = Battery(event.right, event.rightCharging).takeIf { event.right > 0 },
                )
            }
            is Event.SingleBattery -> _state.update {
                it.copy(battery = Battery(event.level, event.charging))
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
            is Event.Assistant -> _state.update { it.copy(assistant = event.code) }
            is Event.PanelState -> _state.update { it.copy(panelEnabled = event.enabled) }
            is Event.EqCaps -> _state.update { it.copy(eqCaps = event.capability) }
            is Event.Eq -> _state.update { it.copy(eq = event.state) }
            is Event.EqFrequencies -> _state.update { it.copy(eqHz = event.hz) }
            is Event.VoiceGuidance -> _state.update { it.copy(voiceGuidance = event.enabled) }
            is Event.PromptVolume -> _state.update { it.copy(promptVolume = event.volume) }
            is Event.Key -> onGesture(event.side, event.gesture)
            Event.InitReply, is Event.Other -> Unit
        }
    }

    /** Only gestures on a sensor set to None are ours; the others already did their firmware action. */
    private fun onGesture(side: Side, gesture: Gesture) {
        if (GestureSettings.config.value.locked) {
            Log.i(TAG, "gesture $side $gesture ignored: locked")
            _state.update { it.copy(lastGesture = "${side.name.lowercase()} ${gesture.name.lowercase()} ignored (locked)") }
            return
        }
        if (!isFreeGesture(side, gesture)) return
        val action = GestureSettings.config.value.action(side, gesture)
        Log.i(TAG, "gesture $side $gesture -> $action")
        GestureActions.perform(context, action)
        val sideName = if (side == Side.LEFT) "Left" else "Right"
        val gestureName = when (gesture) {
            Gesture.TAP -> "tap"
            Gesture.DOUBLE_TAP -> "double tap"
            Gesture.TRIPLE_TAP -> "triple tap"
            Gesture.HOLD -> "hold"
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
                val accepted = applyTouch(conn, left.code, right.code)
                _state.update {
                    it.copy(
                        touchBusy = false,
                        message = if (accepted) null else "The earbuds didn't accept this combination",
                    )
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(touchBusy = false, message = e.message) }
            }
        }
    }

    /** Sets the touch layout and waits for the earbuds' answer. Returns whether they took it. */
    private suspend fun applyTouch(conn: SonyConnection, left: Int, right: Int): Boolean = coroutineScope {
        // The firmware refuses layouts without Playback while touch-and-hold assistant is on
        // (the assistant lives on the Playback sensor), so switch the assistant off first.
        val playback = TouchFunction.PLAYBACK.code
        if (left != playback && right != playback && _state.value.assistant != ASSISTANT_OFF) {
            setAssistantAndWait(conn, ASSISTANT_OFF)
        }
        val echo = async(start = CoroutineStart.UNDISPATCHED) {
            conn.events.first { it is Event.Touch } as Event.Touch
        }
        conn.send(Requests.setTouchModes(left, right))
        val reported = withTimeoutOrNull(2500) { echo.await() }?.modes
        echo.cancel()
        if (reported == null) conn.send(Requests.getTouchModes())
        reported != null && reported.leftCode == left && reported.rightCode == right
    }

    /**
     * Touch lock for rain: the app ignores all gestures, and any sensor the firmware would act on
     * is switched to None for the duration. The previous layout comes back on unlock.
     */
    fun setLocked(locked: Boolean) {
        if (GestureSettings.config.value.locked == locked) return
        GestureSettings.setLocked(locked)
        val conn = connection
        if (conn == null) {
            // The layout part is applied on the next connection.
            if (GestureSettings.config.value.announce) Announcer.say(if (locked) "Touch locked" else "Touch unlocked")
            return
        }
        scope.launch {
            try {
                applyLock(conn, announce = true)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(message = e.message) }
            }
        }
    }

    /**
     * Gestures the firmware does nothing with, so the app may act on them. Earbuds: any gesture on a
     * sensor set to None. Over-ear: only touch-and-hold, and only while the assistant is off.
     */
    private fun isFreeGesture(side: Side, gesture: Gesture): Boolean {
        val s = _state.value
        if (s.overEar) return gesture == Gesture.HOLD && s.assistant == ASSISTANT_OFF
        val touch = s.touch ?: return false
        return (if (side == Side.LEFT) touch.left else touch.right) == TouchFunction.NONE
    }

    private suspend fun applyLock(conn: SonyConnection, announce: Boolean) {
        val locked = GestureSettings.config.value.locked
        val address = _state.value.deviceAddress ?: return
        if (_state.value.overEar) {
            // The panel off is a firmware lock: no touch does anything, and none is reported.
            if (locked && _state.value.panelEnabled == true) {
                if (setPanelAndWait(conn, enabled = false)) GestureSettings.setPanelOffByLock(address, true)
            } else if (!locked && GestureSettings.panelOffByLock(address)) {
                if (setPanelAndWait(conn, enabled = true)) GestureSettings.setPanelOffByLock(address, false)
            }
        } else {
            val none = TouchFunction.NONE.code
            if (locked) {
                val touch = _state.value.touch // null unless the device reported an earbud touch layout
                if (touch != null && (touch.leftCode != none || touch.rightCode != none)) {
                    GestureSettings.saveLayout(address, Triple(touch.leftCode, touch.rightCode, _state.value.assistant ?: ASSISTANT_OFF))
                    applyTouch(conn, none, none)
                }
            } else if (_state.value.touch != null) {
                GestureSettings.savedLayout(address)?.let { (left, right, assistant) ->
                    if (applyTouch(conn, left, right) && assistant != ASSISTANT_OFF) setAssistantAndWait(conn, assistant)
                    GestureSettings.saveLayout(address, null)
                }
            }
        }
        if (announce && GestureSettings.config.value.announce) {
            Announcer.say(if (locked) "Touch locked" else "Touch unlocked")
        }
    }

    fun setEqPreset(preset: Int) {
        val caps = _state.value.eqCaps ?: return
        send(Requests.setEqPreset(caps.type, preset))
    }

    /** Any band change makes the curve Manual, as in Sony's app. */
    fun setEqBands(values: List<Int>) {
        val caps = _state.value.eqCaps ?: return
        val clamped = values.map { it.coerceIn(0, caps.steps - 1) }
        _state.update { it.copy(eq = app.xmcontrol.protocol.EqState(caps.type, caps.manualCode, clamped)) }
        send(Requests.setEqBands(caps.type, clamped, caps.manualCode))
    }

    fun setVoiceGuidance(enabled: Boolean) {
        _state.update { it.copy(voiceGuidance = enabled) }
        send(Requests.setVoiceGuidance(enabled))
    }

    fun setPromptVolume(volume: Int) {
        _state.update { it.copy(promptVolume = volume) }
        send(Requests.setPromptVolume(volume))
    }

    /** Debug: pick a paired Sony device by address or by part of its name. */
    @SuppressLint("MissingPermission")
    fun selectDeviceByAddressOrName(query: String) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val match = DeviceFinder.candidates(adapter).firstOrNull {
            it.address.equals(query, ignoreCase = true) ||
                (it.alias ?: it.name).orEmpty().contains(query, ignoreCase = true)
        }
        if (match == null) {
            Log.w(TAG, "debug: no paired Sony device matches '$query'")
            return
        }
        selectDevice(match.address)
    }

    /** Switch to another paired Sony device; the session reconnects to it. */
    fun selectDevice(address: String) {
        if (address == _state.value.deviceAddress) return
        GestureSettings.preferredDevice = address
        connection?.close()
        connectHere()
    }

    /** Turns touch-and-hold voice assistant on (phone's assistant) or off. */
    fun setAssistant(enabled: Boolean) {
        val conn = connection ?: return
        scope.launch {
            try {
                setAssistantAndWait(conn, if (enabled) ASSISTANT_PHONE else ASSISTANT_OFF)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _state.update { it.copy(message = e.message) }
            }
        }
    }

    private suspend fun setPanelAndWait(conn: SonyConnection, enabled: Boolean): Boolean = coroutineScope {
        val echo = async(start = CoroutineStart.UNDISPATCHED) {
            conn.events.first { it is Event.PanelState } as Event.PanelState
        }
        conn.send(Requests.setPanel(enabled, old = oldProtocol))
        val reported = withTimeoutOrNull(2000) { echo.await() }
        echo.cancel()
        reported?.enabled == enabled
    }

    private suspend fun setAssistantAndWait(conn: SonyConnection, code: Int) = coroutineScope {
        val echo = async(start = CoroutineStart.UNDISPATCHED) { conn.events.first { it is Event.Assistant } }
        conn.send(Requests.setVoiceAssistant(code))
        withTimeoutOrNull(2000) { echo.await() }
        echo.cancel()
    }

    /**
     * Debug: send a raw COMMAND_1 payload (hex) and keep the link up for two minutes so replies are
     * logged. Factory reset (f8 09) and power (24) are refused.
     */
    fun debugSend(hex: String) {
        // "2:" prefix sends a COMMAND_2 message (e.g. voice notifications), otherwise COMMAND_1.
        val type = if (hex.startsWith("2:")) app.xmcontrol.protocol.MessageType.COMMAND_2 else app.xmcontrol.protocol.MessageType.COMMAND_1
        val clean = hex.removePrefix("2:").lowercase().filter { it.isLetterOrDigit() }
        if (clean.length % 2 != 0 || clean.isEmpty() || !clean.all { it in "0123456789abcdef" }) {
            Log.w(TAG, "raw: bad hex '$hex'")
            return
        }
        if (clean.startsWith("f809") || clean.startsWith("24")) {
            Log.w(TAG, "raw: refusing $clean (factory reset / power)")
            return
        }
        val payload = ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        acquire(OWNER_DEBUG)
        debugRelease?.cancel()
        debugRelease = scope.launch {
            kotlinx.coroutines.delay(120_000)
            release(OWNER_DEBUG)
        }
        scope.launch {
            val connected = withTimeoutOrNull(15_000) { state.first { it.status == Status.Connected } }
            val conn = connection
            if (connected == null || conn == null) {
                Log.w(TAG, "raw: not connected (${state.value.status})")
                return@launch
            }
            try {
                conn.send(Request(type, payload, "raw ${type.name}"))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "raw: ${e.message}")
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
