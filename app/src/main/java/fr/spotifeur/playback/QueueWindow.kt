package fr.spotifeur.playback

import kotlin.random.Random

/**
 * The queue's arithmetic, without Android: which part of the context the player holds, how that window
 * moves as playback advances, and how shuffle reorders a context. [QueueEngine] applies the results.
 */
internal object QueueWindow {
    const val BEHIND = 20
    const val AHEAD = 100
    const val REFILL_AT = 10
    const val CHUNK = 50

    /** Index, in the context, of the first track the player holds when [index] plays. */
    fun start(index: Int) = (index - BEHIND).coerceAtLeast(0)

    /** The window the player holds when [index] plays, and what stays out before and after it. */
    fun <T> split(tracks: List<T>, index: Int): Triple<List<T>, List<T>, List<T>> {
        val from = start(index)
        val to = (index + AHEAD + 1).coerceAtMost(tracks.size)
        return Triple(tracks.subList(from, to).toList(), tracks.subList(0, from).toList(), tracks.subList(to, tracks.size).toList())
    }

    /**
     * The play order of [tracks] when [index] is chosen, and the chosen track's position in it.
     * Shuffled, the chosen track comes first and every other one follows in a random order.
     */
    fun <T> order(tracks: List<T>, index: Int, shuffle: Boolean, random: Random = Random.Default): Pair<List<T>, Int> =
        if (!shuffle) tracks to index
        else (listOf(tracks[index]) + (tracks.take(index) + tracks.drop(index + 1)).shuffled(random)) to 0

    /**
     * What a refill does to a player holding [count] items with [current] playing, given what waits
     * [before] and [after] the window. With "repeat all", the start of the context follows its end.
     */
    data class Refill(val append: Int, val appendFromBefore: Boolean, val prepend: Int, val drop: Int) {
        val none: Boolean get() = append == 0 && prepend == 0 && drop == 0
    }

    fun refill(count: Int, current: Int, before: Int, after: Int, repeatAll: Boolean): Refill {
        if (count == 0) return Refill(0, false, 0, 0)
        var append = 0
        var fromBefore = false
        var beforeLeft = before
        if (count - 1 - current < REFILL_AT) {
            fromBefore = after == 0 && repeatAll
            val source = if (fromBefore) before else after
            append = minOf(CHUNK, source)
            if (fromBefore) beforeLeft -= append
        }
        return when {
            current < REFILL_AT && beforeLeft > 0 -> Refill(append, fromBefore, minOf(CHUNK, beforeLeft), 0)
            current > BEHIND + CHUNK -> Refill(append, fromBefore, 0, current - BEHIND)
            else -> Refill(append, fromBefore, 0, 0)
        }
    }

    /**
     * Shuffle around the playing track: the context without the user's queue, and the playing track's
     * position in it. The user's queue ([queued] items right after [local]) is never shuffled.
     */
    fun <T> withoutUserQueue(before: List<T>, window: List<T>, local: Int, queued: Int, after: List<T>): Pair<List<T>, Int> =
        (before + window.take(local + 1) + window.drop(local + 1 + queued) + after) to before.size + local

    /** Whether the player shows exactly the window a controller was handed. */
    fun settles(shown: List<String>, expected: List<String>): Boolean = shown == expected
}
