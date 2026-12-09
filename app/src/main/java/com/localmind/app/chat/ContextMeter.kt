package com.localmind.app.chat

import com.localmind.app.engine.Turn

/**
 * Rough indication of how much of the model's context window a conversation
 * is using.
 *
 * This is an estimate on purpose. Counting exactly would mean tokenising the
 * whole transcript through the native vocabulary on every keystroke, which
 * costs more than the number is worth, so the label always says "estimate"
 * rather than implying an exact figure. Four characters per token is the
 * usual rule of thumb for English-weighted vocabularies; other scripts land
 * further out, which is another reason the value is never presented as fact.
 */
object ContextMeter {

    private const val CHARS_PER_TOKEN = 4

    /** Small allowance for the role markers a chat template adds per turn. */
    private const val TURN_OVERHEAD_CHARS = 8

    fun estimateTokens(history: List<Turn>, systemPrompt: String = ""): Int {
        var chars = systemPrompt.length
        for (turn in history) chars += turn.content.length + TURN_OVERHEAD_CHARS
        return (chars + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
    }

    /** limit <= 0 means no model is loaded yet, so no window is known. */
    fun label(used: Int, limit: Int): String =
        if (limit <= 0) "context ~$used tokens (estimate)"
        else "context ~$used / $limit (estimate)"
}
