package com.localmind.app.settings

import android.content.Context

/** User-controlled inference limits. Defaults preserve the current app behaviour. */
data class GenerationSettings(
    val contextSize: Int = DEFAULT_CONTEXT,
    val maxReplyTokens: Int = DEFAULT_MAX_REPLY_TOKENS,
) {
    companion object {
        const val DEFAULT_CONTEXT = 2048
        const val DEFAULT_MAX_REPLY_TOKENS = 1024
        val CONTEXT_OPTIONS = listOf(512, 1024, 2048, 4096, 8192)
        val MAX_REPLY_OPTIONS = listOf(128, 256, 512, 1024, 2048, 4096)
    }
}

/**
 * Owns inference-setting persistence and validation.
 *
 * The UI never writes arbitrary numbers into the engine. Values are selected
 * from bounded options, survive restarts, and Reset returns to the same values
 * the app used before this feature existed.
 */
class GenerationSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): GenerationSettings = GenerationSettings(
        contextSize = prefs.getInt(KEY_CONTEXT, GenerationSettings.DEFAULT_CONTEXT)
            .nearest(GenerationSettings.CONTEXT_OPTIONS),
        maxReplyTokens = prefs.getInt(
            KEY_MAX_REPLY_TOKENS,
            GenerationSettings.DEFAULT_MAX_REPLY_TOKENS,
        ).nearest(GenerationSettings.MAX_REPLY_OPTIONS),
    )

    fun save(settings: GenerationSettings): GenerationSettings {
        val clean = GenerationSettings(
            contextSize = settings.contextSize.nearest(GenerationSettings.CONTEXT_OPTIONS),
            maxReplyTokens = settings.maxReplyTokens.nearest(GenerationSettings.MAX_REPLY_OPTIONS),
        )
        prefs.edit()
            .putInt(KEY_CONTEXT, clean.contextSize)
            .putInt(KEY_MAX_REPLY_TOKENS, clean.maxReplyTokens)
            .apply()
        return clean
    }

    fun reset(): GenerationSettings {
        prefs.edit().remove(KEY_CONTEXT).remove(KEY_MAX_REPLY_TOKENS).apply()
        return GenerationSettings()
    }

    fun previousContext(current: Int): Int =
        GenerationSettings.CONTEXT_OPTIONS.previous(current)

    fun nextContext(current: Int): Int =
        GenerationSettings.CONTEXT_OPTIONS.next(current)

    fun previousMaxReply(current: Int): Int =
        GenerationSettings.MAX_REPLY_OPTIONS.previous(current)

    fun nextMaxReply(current: Int): Int =
        GenerationSettings.MAX_REPLY_OPTIONS.next(current)

    private fun Int.nearest(options: List<Int>): Int =
        options.minByOrNull { kotlin.math.abs(it - this) } ?: this

    private fun List<Int>.previous(current: Int): Int {
        val index = indexOf(current.nearest(this)).coerceAtLeast(0)
        return get((index - 1).coerceAtLeast(0))
    }

    private fun List<Int>.next(current: Int): Int {
        val index = indexOf(current.nearest(this)).coerceAtLeast(0)
        return get((index + 1).coerceAtMost(lastIndex))
    }

    private companion object {
        const val PREFS = "generation_settings"
        const val KEY_CONTEXT = "context_size"
        const val KEY_MAX_REPLY_TOKENS = "max_reply_tokens"
    }
}
