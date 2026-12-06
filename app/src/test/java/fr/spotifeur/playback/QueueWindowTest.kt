package fr.spotifeur.playback

import fr.spotifeur.data.Music
import fr.spotifeur.data.MusicKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QueueWindowTest {
    private val context = (0 until 320).toList()

    @Test fun theWindowHoldsTwentyBehindAndAHundredAhead() {
        val (window, before, after) = QueueWindow.split(context, 150)
        assertEquals(130, window.first())
        assertEquals(250, window.last())
        assertEquals((0 until 130).toList(), before)
        assertEquals((251 until 320).toList(), after)
        assertEquals(context, before + window + after)
    }

    @Test fun theWindowStopsAtTheEdgesOfTheContext() {
        val (window, before, after) = QueueWindow.split(context, 5)
        assertEquals(0, window.first())
        assertTrue(before.isEmpty())
        assertEquals(106, window.size)
        assertEquals(320 - 106, after.size)
        assertEquals(context, QueueWindow.split(context, 319).let { (w, b, a) -> b + w + a })
    }

    @Test fun shuffleKeepsTheChosenTrackFirstAndEveryOtherTrack() {
        val (order, start) = QueueWindow.order(context, 42, shuffle = true, random = Random(7))
        assertEquals(0, start)
        assertEquals(42, order.first())
        assertEquals(context.toSet(), order.toSet())
        assertEquals(context.size, order.size)
        assertEquals(context to 42, QueueWindow.order(context, 42, shuffle = false))
    }

    @Test fun nearTheEndTheNextChunkIsAppended() {
        val plan = QueueWindow.refill(count = 121, current = 115, before = 0, after = 200, repeatAll = false)
        assertEquals(QueueWindow.CHUNK, plan.append)
        assertFalse(plan.appendFromBefore)
        assertEquals(0, plan.prepend)
    }

    @Test fun aPlaylistPastTrack120KeepsGrowingUntilItsEnd() {
        // A 320-track context played from the start, track after track, refilled as the engine does.
        var before = 0
        var count = 101
        var after = 320 - 101
        var current = 0
        var played = 0
        while (played < 319) {
            current++; played++
            if (current >= count) break
            repeat(3) {
                val plan = QueueWindow.refill(count, current, before, after, repeatAll = false)
                after -= plan.append; count += plan.append
                if (plan.prepend > 0) { before -= plan.prepend; count += plan.prepend; current += plan.prepend }
                else if (plan.drop > 0) { before += plan.drop; count -= plan.drop; current -= plan.drop }
            }
            assertTrue("the player keeps tracks ahead of track $played", count - 1 - current >= minOf(QueueWindow.REFILL_AT, 319 - played))
            assertTrue("the player stays small", count <= QueueWindow.BEHIND + QueueWindow.CHUNK + QueueWindow.AHEAD + QueueWindow.CHUNK + 1)
        }
        assertEquals(319, played)
        assertEquals(0, after)
    }

    @Test fun withRepeatAllTheStartFollowsTheEnd() {
        val plan = QueueWindow.refill(count = 30, current = 25, before = 200, after = 0, repeatAll = true)
        assertTrue(plan.appendFromBefore)
        assertEquals(QueueWindow.CHUNK, plan.append)
        assertEquals(QueueWindow.refill(count = 30, current = 25, before = 200, after = 0, repeatAll = false).append, 0)
    }

    @Test fun earlierTracksComeBackWhenGoingBack() {
        val plan = QueueWindow.refill(count = 121, current = 3, before = 80, after = 0, repeatAll = false)
        assertEquals(QueueWindow.CHUNK, plan.prepend)
        val far = QueueWindow.refill(count = 121, current = 90, before = 0, after = 300, repeatAll = false)
        assertEquals(90 - QueueWindow.BEHIND, far.drop)
    }

    @Test fun theUserQueueIsNeverPartOfTheShuffledContext() {
        val window = listOf("a", "b", "q1", "q2", "c", "d")
        val (items, current) = QueueWindow.withoutUserQueue(listOf("x"), window, local = 1, queued = 2, after = listOf("y"))
        assertEquals(listOf("x", "a", "b", "c", "d", "y"), items)
        assertEquals("b", items[current])
    }

    @Test fun aPreparedContextSettlesOnlyOnItsOwnWindow() {
        assertTrue(QueueWindow.settles(listOf("1", "2"), listOf("1", "2")))
        assertFalse(QueueWindow.settles(listOf("1", "2", "3"), listOf("1", "2")))
        assertFalse(QueueWindow.settles(listOf("old"), listOf("1", "2")))
    }

    @Test fun snapshotsSurviveEncoding() {
        val tracks = listOf(
            Music("spotify:track:a", "A", "Artist", MusicKind.Track, imageUrl = "https://i.scdn.co/image/a", durationMs = 1000, album = "Album"),
            Music("ytm:track:b", "B", "Artist", MusicKind.Track, durationMs = 2000),
        )
        val snapshot = QueueSnapshot(tracks, 1, 4500, shuffle = true, repeat = 2, contextId = "spotify:playlist:p", contextTitle = "Road")
        assertEquals(snapshot, decodeSnapshot(encodeSnapshot(snapshot)))
        assertEquals(snapshot.copy(contextId = null), decodeSnapshot(encodeSnapshot(snapshot.copy(contextId = null))))
    }

    @Test fun brokenSnapshotsAreIgnored() {
        assertNull(decodeSnapshot(null))
        assertNull(decodeSnapshot("{"))
        assertNull(decodeSnapshot("""{"version":1,"tracks":"[]","index":0}"""))
        assertNull(decodeSnapshot("""{"version":2,"tracks":"[]","index":0}"""))
    }
}
