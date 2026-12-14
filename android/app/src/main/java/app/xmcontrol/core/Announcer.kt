package app.xmcontrol.core

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Locale

/**
 * Spoken confirmations through the earbuds, standing in for Sony's own voice prompt, which the
 * earbuds only play when the change comes from their own touch sensor.
 */
@SuppressLint("StaticFieldLeak") // application context only
object Announcer {
    private const val TAG = "XmControl"

    private lateinit var context: Context
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    /** Starts the speech engine ahead of time so the first announcement isn't delayed. */
    fun warmUp() {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            if (status != TextToSpeech.SUCCESS) {
                Log.w(TAG, "text-to-speech unavailable: $status")
                tts = null
                return@TextToSpeech
            }
            val engine = tts ?: return@TextToSpeech
            if (engine.isLanguageAvailable(Locale.US) >= TextToSpeech.LANG_AVAILABLE) engine.language = Locale.US
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            ready = true
            pending?.let { say(it) }
            pending = null
        }
    }

    fun say(text: String) {
        val engine = tts
        if (engine == null || !ready) {
            pending = text
            warmUp()
            return
        }
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "buds")
    }
}
