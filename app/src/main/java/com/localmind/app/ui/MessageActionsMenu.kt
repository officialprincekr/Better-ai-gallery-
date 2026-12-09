package com.localmind.app.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.localmind.app.R

/** What a single message can offer, with the icon shown beside it. */
enum class MessageAction(val label: String, val icon: Int) {
    COPY("Copy text", R.drawable.ic_copy),
    EDIT("Edit and send again", R.drawable.ic_edit),
    REGENERATE("Regenerate this reply", R.drawable.ic_refresh),
    SHARE_REPLY("Share this reply", R.drawable.ic_share),
    READ_ALOUD("Read aloud", R.drawable.ic_volume),
    STOP_READING("Stop reading", R.drawable.ic_volume_off),

    /**
     * Kept defined but no longer offered: sharing the prompt together with the
     * reply read oddly in practice. Removing the constant outright would break
     * handling elsewhere for no gain, so it is simply never listed.
     */
    SHARE_PAIR("Share prompt and reply", R.drawable.ic_share),
    SHARE_CHAT("Share the whole chat", R.drawable.ic_share_chat),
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

    fun actionsFor(role: String, isSpeaking: Boolean): List<MessageAction> = when (role) {
        "user" -> listOf(
            MessageAction.COPY,
            MessageAction.EDIT,
            MessageAction.SHARE_CHAT,
        )
        else -> listOf(
            MessageAction.COPY,
            MessageAction.REGENERATE,
            if (isSpeaking) MessageAction.STOP_READING else MessageAction.READ_ALOUD,
            MessageAction.SHARE_REPLY,
            MessageAction.SHARE_CHAT,
        )
    }

    fun show(
        context: Context,
        role: String,
        isSpeaking: Boolean,
        onAction: (MessageAction) -> Unit,
    ) {
        val actions = actionsFor(role, isSpeaking)
        val adapter = object : ArrayAdapter<MessageAction>(
            context, android.R.layout.simple_list_item_1, actions
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = LayoutInflater.from(context)
                    .inflate(R.layout.item_action, parent, false)
                val item = actions[position]
                row.findViewById<ImageView>(R.id.actionIcon).setImageResource(item.icon)
                row.findViewById<TextView>(R.id.actionLabel).text = item.label
                return row
            }
        }
        // Theme.LocalMind.Dialog is the style declared in themes.xml; Kotlin
        // addresses a dotted style name with underscores.
        AlertDialog.Builder(context, R.style.Theme_LocalMind_Dialog)
            .setAdapter(adapter) { _, which -> onAction(actions[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
