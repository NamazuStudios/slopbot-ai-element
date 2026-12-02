package dev.slopbot.element.rest

/**
 * The queue management actions (`POST /slop/api/slop/queue/{id}/{action}`).
 */
enum class SlopEngineQueueActions {
    PRESENT,
    DISMISS,
    REJECT,
    APPROVE,
    RESTART,
    CANCEL,
    REMOVE,
    /** The completed build's review: Accept — the slop approves (and plays). */
    ACCEPT,
    /** The completed build's review: Decline — the slop rejects (deleted). */
    DECLINE;

    companion object {
        fun of(action: String): SlopEngineQueueActions? = entries.firstOrNull { it.name.equals(action, ignoreCase = true) }
    }
}
