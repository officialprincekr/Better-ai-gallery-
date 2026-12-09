package com.localmind.app.share

import android.content.Context
import android.content.Intent
import com.localmind.app.engine.Turn

/**
 * Hands text to Android's share sheet.
 *
 * Sharing is always started by the person tapping a share action, so it is
 * the one place where chat text may leave the app, including text written
 * while incognito was on. Nothing is sent anywhere by LocalMind itself: the
 * app only passes the text to the chooser the user picks from.
 */
object ShareHelper {

    fun shareText(context: Context, text: String, chooserTitle: String = "Share from LocalMind") {
        if (text.isBlank()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle))
    }

    fun reply(history: List<Turn>, index: Int): String =
        history.getOrNull(index)?.content.orEmpty()

    /** The reply with the question it answers, which is the nearest user turn. */
    fun promptAndReply(history: List<Turn>, index: Int): String {
        val answer = history.getOrNull(index) ?: return ""
        val question = history.take(index).lastOrNull { it.role == "user" }
        return buildString {
            if (question != null) {
                append("Prompt:\n")
                append(question.content)
                append("\n\n")
            }
            append("Reply:\n")
            append(answer.content)
        }
    }

    fun wholeChat(history: List<Turn>): String = history.joinToString("\n\n") { turn ->
        val who = if (turn.role == "user") "You:" else "LocalMind:"
        "$who\n${turn.content}"
    }
}
