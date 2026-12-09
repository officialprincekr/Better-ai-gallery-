package com.localmind.app.history

import android.content.Context

/**
 * Which chats are pinned to the top of the drawer.
 *
 * Pins live in their own preferences file rather than inside the chat JSON on
 * purpose. The history file is already written by every saved turn, and
 * adding a field to it would mean a format change, a migration path and a
 * risk to chats that already exist on the phone. A separate store makes
 * pinning additive: history written by older builds keeps loading unchanged,
 * and deleting this file would lose nothing but the pins.
 */
class ChatPinStore(context: Context) {

    private val prefs = context.getSharedPreferences("localmind_pins", Context.MODE_PRIVATE)

    private fun ids(): MutableSet<String> =
        prefs.getStringSet(KEY, emptySet())?.toMutableSet() ?: mutableSetOf()

    fun isPinned(id: String): Boolean = ids().contains(id)

    fun setPinned(id: String, pinned: Boolean) {
        val set = ids()
        if (pinned) set.add(id) else set.remove(id)
        // A new set instance is required: SharedPreferences does not copy the
        // set it is given, so mutating the stored one in place can be lost.
        prefs.edit().putStringSet(KEY, HashSet(set)).apply()
    }

    /** Called when a chat is deleted so its id cannot linger as a stale pin. */
    fun forget(id: String) = setPinned(id, false)

    /**
     * Pinned items first, with the caller's existing order preserved inside
     * each group because sortedByDescending is stable.
     */
    fun <T> sortPinnedFirst(items: List<T>, id: (T) -> String): List<T> {
        val pinned = ids()
        if (pinned.isEmpty()) return items
        return items.sortedByDescending { pinned.contains(id(it)) }
    }

    private companion object {
        const val KEY = "pinned_ids"
    }
}
