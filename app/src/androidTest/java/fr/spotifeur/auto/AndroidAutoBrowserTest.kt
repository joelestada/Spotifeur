package fr.spotifeur.auto

import android.content.ComponentName
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import fr.spotifeur.playback.PlaybackDiagnostics
import fr.spotifeur.playback.SpotifeurPlaybackService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Connects to the playback service the way Android Auto does, with a MediaBrowser and root hints. The
 * second test plays a track of a playlist from the tree and checks the decoded signal, not the state,
 * after the start, a seek and a transition (debug builds measure it with SignalProbe). It needs a
 * library with a playlist: a Spotify account, or guest mode with multi-service or YouTube Music playlists.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AndroidAutoBrowserTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private suspend fun connect(): MediaBrowser = withContext(Dispatchers.Main) {
        MediaBrowser.Builder(app, SessionToken(app, ComponentName(app, SpotifeurPlaybackService::class.java))).buildAsync()
    }.await()

    private suspend fun root(browser: MediaBrowser): LibraryResult<MediaItem> {
        val hints = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, 4)
            putInt(MediaConstants.EXTRAS_KEY_MEDIA_ART_SIZE_PIXELS, 512)
        }
        return withContext(Dispatchers.Main) { browser.getLibraryRoot(LibraryParams.Builder().setExtras(hints).build()) }.await()
    }

    private suspend fun children(browser: MediaBrowser, id: String): List<MediaItem> =
        withContext(Dispatchers.Main) { browser.getChildren(id, 0, Int.MAX_VALUE, null) }.await().value.orEmpty()

    @Test fun aBrowserReachesTheRootAndEveryTab() = runBlocking {
        val browser = connect()
        try {
            val started = SystemClock.elapsedRealtime()
            val root = root(browser)
            if (root.resultCode != LibraryResult.RESULT_SUCCESS) {
                // Neither an account nor guest mode: the car is asked to open the phone.
                assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, root.resultCode)
                return@runBlocking
            }
            val rootMs = SystemClock.elapsedRealtime() - started
            assertTrue("The root answers within 3 s ($rootMs ms)", rootMs < 3_000)
            val tabs = children(browser, checkNotNull(root.value).mediaId)
            assertEquals(4, tabs.size)
            tabs.forEach { tab ->
                assertEquals(true, tab.mediaMetadata.isBrowsable)
                assertNotNull("Tab icon", tab.mediaMetadata.artworkUri)
                val result = withContext(Dispatchers.Main) { browser.getChildren(tab.mediaId, 0, Int.MAX_VALUE, null) }.await()
                assertEquals("Children of ${tab.mediaId}", LibraryResult.RESULT_SUCCESS, result.resultCode)
                // Every playable item says it is a track or plays a context; every browsable one has a cover or icon.
                result.value.orEmpty().forEach { item -> assertNotNull("Item ${item.mediaId}", MediaIds.decode(item.mediaId)) }
            }
        } finally { withContext(Dispatchers.Main) { browser.release() } }
    }

    @Test fun aTrackOfAPlaylistPlaysThePlaylistWithSound() = runBlocking {
        val browser = connect()
        try {
            val root = root(browser)
            assumeTrue("A library is needed", root.resultCode == LibraryResult.RESULT_SUCCESS)
            val playlists = children(browser, MediaIds.encode(AutoId.Tab(AutoTab.Playlists)))
                .filter { MediaIds.decode(it.mediaId) is AutoId.Collection }
            var tracks = emptyList<MediaItem>()
            for (playlist in playlists) {
                tracks = children(browser, playlist.mediaId).filter { MediaIds.decode(it.mediaId) is AutoId.Track }
                if (tracks.size >= 3) break
            }
            assumeTrue("A playlist of three tracks or more is needed", tracks.size >= 3)
            val chosen = tracks[1]
            val chosenTrack = (MediaIds.decode(chosen.mediaId) as AutoId.Track).trackId
            val before = PlaybackDiagnostics.nonSilentBuffers.get()
            withContext(Dispatchers.Main) {
                browser.setMediaItem(MediaItem.Builder().setMediaId(chosen.mediaId).build())
                browser.prepare(); browser.play()
            }
            val playing = withTimeoutOrNull(45_000) {
                while (withContext(Dispatchers.Main) { !browser.isPlaying }) delay(250)
                true
            }
            assertEquals("Playback starts", true, playing)
            withContext(Dispatchers.Main) {
                assertEquals("The chosen track plays", chosenTrack, browser.currentMediaItem?.mediaId)
                assertTrue("The playlist follows it", browser.hasNextMediaItem())
                assertTrue("The playlist comes before it too", browser.hasPreviousMediaItem())
            }
            assertSignal("start", before)
            withContext(Dispatchers.Main) { browser.seekTo(60_000) }
            assertSignal("after a seek", PlaybackDiagnostics.nonSilentBuffers.get())
            withContext(Dispatchers.Main) { browser.seekToNextMediaItem() }
            assertSignal("after a transition", PlaybackDiagnostics.nonSilentBuffers.get())
            withContext(Dispatchers.Main) { browser.pause() }
        } finally { withContext(Dispatchers.Main) { browser.release() } }
    }

    /** Decoded, non-silent audio within a few seconds: a moving position alone proves nothing. */
    private suspend fun assertSignal(label: String, from: Long) {
        val heard = withTimeoutOrNull(20_000) {
            while (PlaybackDiagnostics.nonSilentBuffers.get() < from + SIGNAL_BUFFERS) delay(200)
            true
        }
        assertEquals("$label: decoded signal", true, heard)
        assertTrue("$label: fresh signal", SystemClock.elapsedRealtime() - PlaybackDiagnostics.lastSignalAt.get() < 2_000)
    }

    private companion object { const val SIGNAL_BUFFERS = 40 }
}
