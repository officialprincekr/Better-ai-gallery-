package com.localmind.app.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Reads a reply using the phone's own text-to-speech engine.
 *
 * Nothing is bundled and nothing is downloaded: Android already ships a TTS
 * service, and if the user has installed an offline voice it speaks with no
 * network at all. That keeps the APK the same size and keeps the app's
 * no-internet promise intact.
 *
 * The engine starts lazily, on the first Read aloud, so a user who never asks
 * for speech never pays for the service connection at launch.
 */
class ReadAloud(private val context: Context) {

    private companion object {
        const val PREFS = "localmind_speech"
        const val KEY_RATE = "rate"
        const val UTTERANCE = "localmind-reply"
        const val DEFAULT_RATE = 1.0f
    }

    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: String? = null

    /** True between the first word and the last, so the menu can offer Stop. */
    @Volatile
    var speaking: Boolean = false
        private set

    /** Called when speech starts or ends, so an icon can follow the state. */
    var onStateChange: ((Boolean) -> Unit)? = null

    /** Reading speed, 0.5 to 2.0, kept across restarts. */
    var rate: Float
        get() = prefs.getFloat(KEY_RATE, DEFAULT_RATE)
        set(value) {
            val clamped = value.coerceIn(0.5f, 2.0f)
            prefs.edit().putFloat(KEY_RATE, clamped).apply()
            tts?.setSpeechRate(clamped)
        }

    /**
     * Speaks [markdown] after turning it into words. Returns false when no
     * usable text was left, so the caller can say so rather than fall silent.
     */
    fun speak(markdown: String): Boolean {
        val text = MathToSpeech.speakable(markdown)
        if (text.isBlank()) return false

        val engine = tts
        if (engine != null && ready) {
            say(engine, text)
            return true
        }
        // First use: remember what to say and start the service. Android
        // delivers onInit on the main thread once the connection is up.
        pending = text
        if (engine == null) start()
        return true
    }

    fun stop() {
        runCatching { tts?.stop() }
        pending = null
        setSpeaking(false)
    }

    /** Releases the service. Safe to call when speech was never used. */
    fun shutdown() {
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
        pending = null
        speaking = false
    }

    private fun start() {
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            val engine = tts
            if (!ready || engine == null) {
                pending = null
                setSpeaking(false)
                return@TextToSpeech
            }
            // A missing locale is not fatal: the engine's default voice still
            // speaks, which is better than refusing to read anything.
            runCatching { engine.setLanguage(Locale.getDefault()) }
            engine.setSpeechRate(rate)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = setSpeaking(true)
                override fun onDone(utteranceId: String?) = setSpeaking(false)
                @Deprecated("Required by the platform interface")
                override fun onError(utteranceId: String?) = setSpeaking(false)
                override fun onError(utteranceId: String?, errorCode: Int) = setSpeaking(false)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = setSpeaking(false)
            })
            pending?.let { say(engine, it) }
            pending = null
        }
    }

    private fun say(engine: TextToSpeech, text: String) {
        engine.setSpeechRate(rate)
        setSpeaking(true)
        // FLUSH, not ADD: tapping Read aloud on a second reply replaces the
        // first rather than queueing behind several minutes of speech.
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, UTTERANCE)
    }

    private fun setSpeaking(value: Boolean) {
        if (speaking == value) return
        speaking = value
        onStateChange?.invoke(value)
    }
}
