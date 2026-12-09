package com.localmind.app.privacy

/**
 * Tracks which turns belong to incognito mode without owning chat or UI state.
 *
 * The live engine still receives every turn, so enabling incognito in the
 * middle of a conversation does not reset context. Persistence code asks
 * [publicIndexes] for the safe subset; private text therefore never reaches
 * disk. Turning the mode off resumes persistence for later turns.
 */
class IncognitoSession {
    var enabled: Boolean = false
        private set

    private val privateTurnIndexes = linkedSetOf<Int>()

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun markTurn(index: Int) {
        if (enabled && index >= 0) privateTurnIndexes += index
    }

    fun isPrivate(index: Int): Boolean = index in privateTurnIndexes

    fun hasPrivate(): Boolean = privateTurnIndexes.isNotEmpty()

    fun publicIndexes(turnCount: Int): List<Int> =
        (0 until turnCount).filterNot(::isPrivate)

    /**
     * Forgets marks for turns that no longer exist.
     *
     * Editing or regenerating removes the tail of the conversation. Marks are
     * held by position, so a stale index would later point at whatever new
     * turn took that slot and could withhold a public turn from disk, or, far
     * worse, let a private slot be reused by a turn that then looks public.
     * Truncating at the same moment the turns are dropped keeps the marks and
     * the transcript describing the same conversation.
     */
    fun truncate(turnCount: Int) {
        if (turnCount <= 0) {
            privateTurnIndexes.clear()
            return
        }
        privateTurnIndexes.removeAll { it >= turnCount }
    }

    fun reset() {
        enabled = false
        privateTurnIndexes.clear()
    }
}
