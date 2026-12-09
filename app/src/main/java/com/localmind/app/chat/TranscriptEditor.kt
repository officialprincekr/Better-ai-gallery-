package com.localmind.app.chat

import com.localmind.app.engine.Turn

/**
 * Rules for reshaping a transcript when a turn is edited or a reply is
 * regenerated.
 *
 * Deliberately free of Android and of the engine: the whole policy is a pure
 * function of the turn list, so it can be reasoned about, reused by a future
 * screen, and changed without touching generation or the renderer.
 */
object TranscriptEditor {

    const val ROLE_USER = "user"
    const val ROLE_ASSISTANT = "assistant"

    /** Only a turn the person actually wrote may be edited. */
    fun canEdit(history: List<Turn>, index: Int): Boolean =
        index in history.indices && history[index].role == ROLE_USER

    /**
     * A reply can be regenerated when it is a model turn and some user turn
     * precedes it. Without a preceding prompt there is nothing to answer.
     */
    fun canRegenerate(history: List<Turn>, index: Int): Boolean =
        index in history.indices &&
            history[index].role == ROLE_ASSISTANT &&
            history.take(index).any { it.role == ROLE_USER }

    /**
     * History to continue from after a user turn is rewritten.
     *
     * Everything after the edited turn is dropped. Keeping later turns would
     * leave replies that answer a question that no longer exists, and would
     * feed that contradiction back into the model on the next prompt.
     */
    fun withEditedUserTurn(history: List<Turn>, index: Int, text: String): List<Turn> =
        history.take(index) + Turn(ROLE_USER, text)

    /** History to answer from again when a reply is regenerated. */
    fun forRegenerate(history: List<Turn>, index: Int): List<Turn> = history.take(index)
}
