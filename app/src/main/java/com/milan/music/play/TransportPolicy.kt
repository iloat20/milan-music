package com.milan.music.play

/**
 * Where a "next" press lands.
 *
 * Three outcomes, not two: an empty queue must do nothing at all, while a non-empty
 * queue at its end wraps to the first item. Both are easy to conflate with a single
 * boolean, and the transport buttons are the one place where an off-by-one is felt
 * immediately.
 */
internal enum class NextMove {
    NEXT,
    WRAP_TO_FIRST,
    NONE,
}

/** Where a "previous" press lands. */
internal enum class PreviousMove {
    RESTART_CURRENT,
    PREVIOUS_ITEM,
}

/** Restart window shared by the transport button and its tests. */
internal const val RESTART_WINDOW_MS = 3_000L

internal fun nextMove(hasNext: Boolean, itemCount: Int): NextMove = when {
    hasNext -> NextMove.NEXT
    itemCount > 0 -> NextMove.WRAP_TO_FIRST
    else -> NextMove.NONE
}

/**
 * The transport button's three-way rule: past [restartWindowMs] the press means
 * "back to 0:00", otherwise it means "previous track"; with no previous track it
 * still restarts the current one.
 */
internal fun previousMove(
    positionMs: Long,
    hasPrevious: Boolean,
    restartWindowMs: Long = RESTART_WINDOW_MS,
): PreviousMove = when {
    positionMs > restartWindowMs -> PreviousMove.RESTART_CURRENT
    hasPrevious -> PreviousMove.PREVIOUS_ITEM
    else -> PreviousMove.RESTART_CURRENT
}

/**
 * The cover swipe's rule: the previous cover was already under the finger, so the
 * restart window does not apply.
 */
internal fun skipPreviousMove(hasPrevious: Boolean): PreviousMove =
    if (hasPrevious) PreviousMove.PREVIOUS_ITEM else PreviousMove.RESTART_CURRENT
