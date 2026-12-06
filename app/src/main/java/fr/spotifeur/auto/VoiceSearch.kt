package fr.spotifeur.auto

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import fr.spotifeur.playback.SpotifeurPlaybackService

/**
 * "Play … on Spotifeur" reaching the app as MEDIA_PLAY_FROM_SEARCH. The request goes to the playback
 * session as a search, like Android Auto's own voice requests, so both follow the same rules.
 */
object VoiceSearch {
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun play(context: Context, query: String?, extras: Bundle?) {
        val app = context.applicationContext
        val future = MediaController.Builder(app, SessionToken(app, ComponentName(app, SpotifeurPlaybackService::class.java))).buildAsync()
        future.addListener({
            val controller = try { future.get() } catch (_: Exception) { return@addListener }
            controller.setMediaItem(MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setSearchQuery(query.orEmpty()).setExtras(extras).build()).build())
            controller.prepare()
            controller.play()
            // The controller only carries the request: the session keeps playing without it.
            Handler(Looper.getMainLooper()).postDelayed({ MediaController.releaseFuture(future) }, RELEASE_AFTER_MS)
        }, ContextCompat.getMainExecutor(app))
    }

    private const val RELEASE_AFTER_MS = 15_000L
}
