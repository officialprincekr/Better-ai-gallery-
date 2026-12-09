package com.localmind.app.ui

import android.content.Context
import androidx.appcompat.app.AlertDialog

/** What a single message can offer. */
enum class MessageAction(val label: String) {
    COPY("Copy text"),
    EDIT("Edit and send again"),
    REGENERATE("Regenerate this reply"),
    SHARE_REPLY("Share this reply"),
    SHARE_PAIR("Share prompt and reply"),
    SHARE_CHAT("Share the whole chat"),
}

/**
 * The per-message action list.
 *
 * Kept apart from MainActivity so the set of actions, and the order they are
 * offered in, can change without touching chat, history or generation code.
 * Actions that cannot apply to a role are never listed rather than listed and
 * refused.
 */
object MessageActionsMenu {

    fun actionsFor(role: String): List<MessageAction> = if (role == "user") {
        listOf(MessageAction.COPY, MessageAction.EDIT, MessageAction.SHARE_CHAT)
    } else {
        listOf(
            MessageAction.COPY,
            MessageAction.REGENERATE,
            MessageAction.SHARE_REPLY,
            MessageAction.SHARE_PAIR,
            MessageAction.SHARE_CHAT,
        )
    }

    fun show(context: Context, role: String, onPick: (MessageAction) -> Unit) {
        val actions = actionsFor(role)
        val labels = actions.map { it.label }.toTypedArray()
        AlertDialog.Builder(context)
            .setTitle(if (role == "user") "Your message" else "Model reply")
            .setItems(labels) { _, which -> onPick(actions[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
