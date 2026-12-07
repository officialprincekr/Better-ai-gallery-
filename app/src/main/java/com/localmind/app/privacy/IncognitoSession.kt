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

    fun reset() {
        enabled = false
        privateTurnIndexes.clear()
    }
}
