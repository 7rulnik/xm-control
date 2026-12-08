package app.sonybuds.core

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import app.sonybuds.protocol.Gesture
import app.sonybuds.protocol.NoiseMode
import app.sonybuds.protocol.Side
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class GestureAction(val label: String) {
    NOTHING("Nothing"),
    VOLUME_UP("Volume up"),
    VOLUME_DOWN("Volume down"),
    PLAY_PAUSE("Play / pause"),
    NEXT_TRACK("Next track"),
    PREVIOUS_TRACK("Previous track"),
    NOISE_AMBIENT_TOGGLE("Noise cancelling ↔ ambient"),
    NOISE_CYCLE("Cancelling → ambient → off"),
}

private val DEFAULTS = mapOf(
    Gesture.TAP to GestureAction.VOLUME_UP,
    Gesture.DOUBLE_TAP to GestureAction.VOLUME_DOWN,
    Gesture.TRIPLE_TAP to GestureAction.NOISE_AMBIENT_TOGGLE,
)

data class GestureConfig(
    val background: Boolean = false,
    /** Speak the new mode when a gesture changes noise control. */
    val announce: Boolean = true,
    val actions: Map<Pair<Side, Gesture>, GestureAction> = emptyMap(),
) {
    fun action(side: Side, gesture: Gesture): GestureAction =
        actions[side to gesture] ?: DEFAULTS.getValue(gesture)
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
            GestureAction.PLAY_PAUSE -> mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            GestureAction.NEXT_TRACK -> mediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
            GestureAction.PREVIOUS_TRACK -> mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            GestureAction.NOISE_AMBIENT_TOGGLE -> BudsSession.changeNoise { mode ->
                if (mode == NoiseMode.NOISE_CANCELLING) NoiseMode.AMBIENT else NoiseMode.NOISE_CANCELLING
            }
            GestureAction.NOISE_CYCLE -> BudsSession.changeNoise { mode ->
                when (mode) {
                    NoiseMode.NOISE_CANCELLING -> NoiseMode.AMBIENT
                    NoiseMode.AMBIENT -> NoiseMode.OFF
                    NoiseMode.OFF -> NoiseMode.NOISE_CANCELLING
                }
            }
        }
    }

    private fun mediaKey(audio: AudioManager, code: Int) {
        val now = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }
}
