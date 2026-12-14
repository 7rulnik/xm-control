package app.xmcontrol.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.util.Log
import android.view.KeyEvent
import app.xmcontrol.protocol.Gesture
import app.xmcontrol.protocol.NoiseMode
import app.xmcontrol.protocol.Side
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class GestureAction(val label: String) {
    NOTHING("Nothing"),
    VOLUME_UP("Volume up"),
    VOLUME_DOWN("Volume down"),
    PLAY_PAUSE("Play / pause · answer / end call"),
    NEXT_TRACK("Next track"),
    PREVIOUS_TRACK("Previous track"),
    NOISE_AMBIENT_TOGGLE("Noise cancelling ↔ ambient"),
    NOISE_CYCLE("Cancelling → ambient → off"),
    VOICE_ASSISTANT("Voice assistant"),
}

/** Left: volume and noise control. Right: what Sony's Playback function does. */
private val DEFAULTS = mapOf(
    (Side.LEFT to Gesture.TAP) to GestureAction.VOLUME_UP,
    (Side.LEFT to Gesture.DOUBLE_TAP) to GestureAction.VOLUME_DOWN,
    (Side.LEFT to Gesture.TRIPLE_TAP) to GestureAction.NOISE_AMBIENT_TOGGLE,
    (Side.LEFT to Gesture.HOLD) to GestureAction.NOTHING,
    (Side.RIGHT to Gesture.TAP) to GestureAction.PLAY_PAUSE,
    (Side.RIGHT to Gesture.DOUBLE_TAP) to GestureAction.NEXT_TRACK,
    (Side.RIGHT to Gesture.TRIPLE_TAP) to GestureAction.PREVIOUS_TRACK,
    (Side.RIGHT to Gesture.HOLD) to GestureAction.VOICE_ASSISTANT,
)

data class GestureConfig(
    val background: Boolean = false,
    /** Speak the new mode when a gesture changes noise control. */
    val announce: Boolean = true,
    /** Touch lock (rain): every touch is ignored. */
    val locked: Boolean = false,
    val actions: Map<Pair<Side, Gesture>, GestureAction> = emptyMap(),
) {
    fun action(side: Side, gesture: Gesture): GestureAction =
        actions[side to gesture] ?: DEFAULTS.getValue(side to gesture)

    val usesCalls: Boolean
        get() = Side.entries.any { side -> Gesture.entries.any { action(side, it) == GestureAction.PLAY_PAUSE } }
}

/** Persisted gesture mapping and the background-mode switch. */
object GestureSettings {
    private lateinit var prefs: SharedPreferences
    private val _config = MutableStateFlow(GestureConfig())
    val config: StateFlow<GestureConfig> = _config.asStateFlow()

    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.getSharedPreferences("gestures", Context.MODE_PRIVATE)
        val actions = buildMap {
            for (side in Side.entries) for (gesture in Gesture.entries) {
                val stored = prefs.getString(key(side, gesture), null) ?: continue
                GestureAction.entries.firstOrNull { it.name == stored }?.let { put(side to gesture, it) }
            }
        }
        _config.value = GestureConfig(
            background = prefs.getBoolean("background", false),
            announce = prefs.getBoolean("announce", true),
            locked = prefs.getBoolean("locked", false),
            actions = actions,
        )
    }

    fun setBackground(enabled: Boolean) {
        prefs.edit().putBoolean("background", enabled).apply()
        _config.value = _config.value.copy(background = enabled)
    }

    fun setAnnounce(enabled: Boolean) {
        prefs.edit().putBoolean("announce", enabled).apply()
        _config.value = _config.value.copy(announce = enabled)
        if (enabled) Announcer.warmUp()
    }

    fun setLocked(locked: Boolean) {
        prefs.edit().putBoolean("locked", locked).apply()
        _config.value = _config.value.copy(locked = locked)
    }

    /** Bluetooth address of the device the user picked; null = choose automatically. */
    var preferredDevice: String?
        get() = prefs.getString("device", null)
        set(value) = prefs.edit().putString("device", value).apply()

    /** Earbuds: touch layout (left, right, assistant) to restore on unlock; null = nothing to restore. */
    fun savedLayout(device: String): Triple<Int, Int, Int>? =
        prefs.getString("savedLayout:$device", null)
            ?.split(",")?.mapNotNull { it.toIntOrNull() }
            ?.takeIf { it.size == 3 }
            ?.let { Triple(it[0], it[1], it[2]) }

    fun saveLayout(device: String, value: Triple<Int, Int, Int>?) {
        prefs.edit().apply {
            if (value == null) remove("savedLayout:$device")
            else putString("savedLayout:$device", "${value.first},${value.second},${value.third}")
        }.apply()
    }

    /** Over-ear: the lock turned this device's touch panel off and must turn it back on. */
    fun panelOffByLock(device: String): Boolean = prefs.getBoolean("panelOff:$device", false)

    fun setPanelOffByLock(device: String, off: Boolean) {
        prefs.edit().putBoolean("panelOff:$device", off).apply()
    }

    fun setAction(side: Side, gesture: Gesture, action: GestureAction) {
        prefs.edit().putString(key(side, gesture), action.name).apply()
        _config.value = _config.value.copy(actions = _config.value.actions + ((side to gesture) to action))
    }

    private fun key(side: Side, gesture: Gesture) = "${side.name}.${gesture.name}"
}

object GestureActions {
    fun perform(context: Context, action: GestureAction) {
        val audio = context.getSystemService(AudioManager::class.java)
        when (action) {
            GestureAction.NOTHING -> Unit
            GestureAction.VOLUME_UP -> audio.adjustSuggestedStreamVolume(
                AudioManager.ADJUST_RAISE, AudioManager.USE_DEFAULT_STREAM_TYPE, 0,
            )
            GestureAction.VOLUME_DOWN -> audio.adjustSuggestedStreamVolume(
                AudioManager.ADJUST_LOWER, AudioManager.USE_DEFAULT_STREAM_TYPE, 0,
            )
            GestureAction.PLAY_PAUSE ->
                if (!handleCall(context, audio)) mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            GestureAction.NEXT_TRACK -> mediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
            GestureAction.PREVIOUS_TRACK -> mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            GestureAction.NOISE_AMBIENT_TOGGLE -> DeviceSession.changeNoise { mode ->
                if (mode == NoiseMode.NOISE_CANCELLING) NoiseMode.AMBIENT else NoiseMode.NOISE_CANCELLING
            }
            GestureAction.VOICE_ASSISTANT -> voiceAssistant(audio)
            GestureAction.NOISE_CYCLE -> DeviceSession.changeNoise { mode ->
                when (mode) {
                    NoiseMode.NOISE_CANCELLING -> NoiseMode.AMBIENT
                    NoiseMode.AMBIENT -> NoiseMode.OFF
                    NoiseMode.OFF -> NoiseMode.NOISE_CANCELLING
                }
            }
        }
    }

    /** Ringing: answer. In a call: hang up. Returns false when there is no call. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun handleCall(context: Context, audio: AudioManager): Boolean {
        val mode = audio.mode
        if (mode != AudioManager.MODE_RINGTONE && mode != AudioManager.MODE_IN_CALL &&
            mode != AudioManager.MODE_IN_COMMUNICATION
        ) {
            return false
        }
        if (context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) {
            Log.w("XmControl", "call gesture ignored: ANSWER_PHONE_CALLS not granted")
            return true
        }
        val telecom = context.getSystemService(TelecomManager::class.java)
        if (mode == AudioManager.MODE_RINGTONE) telecom.acceptRingingCall() else telecom.endCall()
        return true
    }

    /**
     * A long press of the headset hook, as a wired headset sends it: the system's media key
     * handling starts the voice assistant itself, so this works from the background.
     */
    private fun voiceAssistant(audio: AudioManager) {
        val code = KeyEvent.KEYCODE_HEADSETHOOK
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(
            KeyEvent(now, now + 1000, KeyEvent.ACTION_DOWN, code, 1, 0, 0, 0, KeyEvent.FLAG_LONG_PRESS),
        )
        audio.dispatchMediaKeyEvent(KeyEvent(now, now + 1100, KeyEvent.ACTION_UP, code, 0))
    }

    private fun mediaKey(audio: AudioManager, code: Int) {
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }
}
