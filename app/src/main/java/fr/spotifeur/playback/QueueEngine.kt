package fr.spotifeur.playback

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import fr.spotifeur.R
import fr.spotifeur.data.Music
import fr.spotifeur.data.SpotifyAccount
import fr.spotifeur.data.SpotifyFailure
import fr.spotifeur.data.skibidisong.Skibidisong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class Playback(
    val queue: List<Music> = emptyList(), val index: Int = 0, val playing: Boolean = false,
    val buffering: Boolean = false, val positionMs: Int = 0, val durationMs: Int = 0,
    val shuffle: Boolean = false, val repeat: Int = Player.REPEAT_MODE_OFF, val error: String? = null,
    val canNext: Boolean = false,
    val playWhenReady: Boolean = false,
    /** Measured from the selected audio track, for the file information of the player. */
    val audioFormat: String = "",
    /** Tracks the user queued, waiting right after the current one. */
    val queuedCount: Int = 0,
    val spotifyPlaybackRefused: Boolean = false,
) { val track: Music? get() = queue.getOrNull(index) }

/** What the queue plays from. Android Auto shows its title above the queue; resumption reopens it. */
data class QueueContext(val id: String? = null, val title: String = "")

/** Outlives the service, like the choice it remembers. */
private object ShuffleMemory {
    var enabled = false
    private var loaded = false
    /** Restores the last choice once, when the setting asks for it. */
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val settings = fr.spotifeur.data.preferences.SettingsStore.get(context).settings.value
        enabled = settings.persistentShuffle && context.getSharedPreferences("player_state", 0).getBoolean("shuffle", false)
    }
    fun save(context: Context) = context.getSharedPreferences("player_state", 0).edit().putBoolean("shuffle", enabled).apply()
    /** Queue order to restore when shuffle is turned off. */
    var original: List<Music>? = null
}

/**
 * The queue, owned by the playback service and run on the player's thread. The phone's screens reach it
 * through [SpotifyPlayer]; Android Auto and the other controllers through the media session. Both act on
 * the same player, so the queue keeps growing, shuffling and following Skibidisong without any screen.
 *
 * The player holds a window of the context around the current track, as Spotify's own player does: a
 * few thousand media items would make every timeline change slow to copy between the session and its
 * controllers. The rest of the context waits here and is added as playback moves.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class QueueEngine(context: Context, private val player: Player, private val scope: CoroutineScope) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mutableState = MutableStateFlow(Playback())
    val state: StateFlow<Playback> = mutableState.asStateFlow()
    private val snapshots = QueueSnapshotStore(appContext)
    private val mutableContext = MutableStateFlow(QueueContext())
    val context: StateFlow<QueueContext> = mutableContext.asStateFlow()
    /** The queue as [Music], rebuilt only when the timeline changes. */
    private var queue: List<Music> = emptyList()
    private var queueChanged = true
    private var before: List<Music> = emptyList()
    private var after: List<Music> = emptyList()
    private var revision = 0
    /** When a track was last asked for, to log how long it took to be heard. */
    private var requestedAt = 0L
    private var requestedId: String? = null
    /** What [Skibidisong.focus] last received: the current track and the queue revision. */
    private var lastFocus: String? = null
    private var queueRevision = 0
    /** A context handed to a controller's setMediaItems, until the player shows its window. */
    private var prepared: Prepared? = null
    private var pendingLoad: Job? = null
    private var pendingExtension: List<Music> = emptyList()
    private var saveTicker: Job? = null
    private val jobs = mutableListOf<Job>()
    private val accountListener: AutoCloseable

    private class Prepared(val ids: List<String>, val before: List<Music>, val after: List<Music>, val context: QueueContext)

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) { queueChanged = true; settlePrepared() }
            update()
            if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && !player.playWhenReady)) save()
            if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) saveWhilePlaying(player.isPlaying)
        }
    }

    init {
        ShuffleMemory.load(appContext)
        player.addListener(listener)
        // Skibidisong mode switches Spotify tracks between their own audio and their YouTube Music recording.
        jobs += scope.launch { Skibidisong.active.collect { refreshSources() } }
        jobs += scope.launch { Skibidisong.corrections.collect(::reloadCorrected) }
        // A Spotify session restored or replaced after the queue was built changes where its tracks are read.
        jobs += scope.launch { SpotifyAccount.ready.collect { if (it) refreshSources() } }
        accountListener = SpotifyAccount.onSessionReplaced { scope.launch { refreshSources() } }
        update()
    }

    val positionMs: Long get() = player.currentPosition
    var volume: Float
        get() = player.volume
        set(value) { player.volume = value }

    /** Gives every item the source the current mode wants; the current one keeps its position. */
    private fun refreshSources() {
        var changed = 0
        for (index in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(index)
            val wanted = mediaItem(musicOf(item), queued = item.isQueued())
            if (item.source() == null || wanted.source() == item.source()) continue
            changed++
            if (index == player.currentMediaItemIndex) {
                val position = player.currentPosition
                val failed = player.playerError != null
                player.replaceMediaItem(index, wanted)
                player.seekTo(index, position)
                if (failed || player.playbackState == Player.STATE_IDLE) player.prepare()
            } else player.replaceMediaItem(index, wanted)
        }
        if (changed > 0) {
            android.util.Log.i("Skibidisong", "player: $changed items switched to ${if (Skibidisong.isActive) "YouTube Music" else "Spotify"}")
            queueChanged = true; lastFocus = null; update()
        }
    }

    /** The recording of the playing track changed after a later check: read it again where it was, near its start only. */
    private fun reloadCorrected(trackId: String) {
        val index = player.currentMediaItemIndex
        val item = player.currentMediaItem?.takeIf { it.mediaId == trackId } ?: return
        if (player.currentPosition > CORRECTION_WINDOW_MS) return
        val position = player.currentPosition
        player.replaceMediaItem(index, mediaItem(musicOf(item), queued = item.isQueued(), revision = ++revision))
        player.seekTo(index, position)
        player.prepare()
        android.util.Log.i("Skibidisong", "player: reloaded \"${item.mediaMetadata.title}\" at $position ms with its corrected recording")
    }

    private fun requested(id: String?) { requestedAt = SystemClock.elapsedRealtime(); requestedId = id }

    /** The playable tracks in play order and the position of the chosen one. Shuffle reorders the queue itself. */
    private fun order(queue: List<Music>, index: Int): Pair<List<Music>, Int>? {
        val selected = queue.getOrNull(index) ?: return null
        if (!selected.isPlayableTrack()) return null
        val playable = queue.filter(Music::isPlayableTrack)
        val first = queue.take(index).count(Music::isPlayableTrack)
        // The chosen track plays first and every other one follows.
        ShuffleMemory.original = playable.takeIf { ShuffleMemory.enabled }
        return QueueWindow.order(playable, first, ShuffleMemory.enabled)
    }

    /** Turns the queue's own shuffle on or off before a new context, without reordering the current one. */
    fun presetShuffle(enabled: Boolean) {
        if (ShuffleMemory.enabled == enabled) return
        ShuffleMemory.enabled = enabled
        ShuffleMemory.save(appContext)
    }

    fun play(queue: List<Music>, index: Int = 0, context: QueueContext = QueueContext()) {
        val (tracks, start) = order(queue, index) ?: return
        mutableState.value = Playback(window(tracks, start).first, start - windowStart(start), buffering = true,
            durationMs = tracks[start].durationMs, shuffle = ShuffleMemory.enabled, canNext = start < tracks.lastIndex)
        requested(tracks[start].id)
        load(tracks, start, context)
    }

    private fun windowStart(start: Int) = QueueWindow.start(start)
    private fun window(tracks: List<Music>, start: Int) = QueueWindow.split(tracks, start)

    private fun load(tracks: List<Music>, start: Int, context: QueueContext, waited: Boolean = false) {
        pendingLoad?.cancel(); pendingLoad = null
        if (!waited && needsAccount(tracks)) {
            // A cold start: the saved Spotify session decides where these tracks are read from.
            pendingLoad = scope.launch {
                withTimeoutOrNull(ACCOUNT_WAIT_MS) { SpotifyAccount.ready.first { it } }
                pendingLoad = null
                load(tracks, start, context, waited = true)
            }
            return
        }
        val (shown, earlier, later) = window(tracks, start)
        prepared = null
        before = earlier; after = later
        setContext(context)
        queueChanged = true
        // As in Spotify, the tracks the user queued survive a new context and play right after its first track.
        val queued = userQueue()
        val first = start - windowStart(start)
        val items = shown.map { mediaItem(it) }.toMutableList().apply { addAll(first + 1, queued.map { mediaItem(it, queued = true) }) }
        player.setMediaItems(items, first, 0L); player.prepare(); player.play()
    }

    private fun needsAccount(tracks: List<Music>) = !SpotifyAccount.ready.value && tracks.any { it.id.startsWith("spotify:track:") }

    private fun setContext(context: QueueContext) {
        mutableContext.value = context
        player.playlistMetadata = MediaMetadata.Builder().setTitle(context.title.ifBlank { null }).build()
    }

    /**
     * A new context for a controller's setMediaItems: the session applies the returned window and the rest
     * waits here. Refills are held until the player shows that window, so an earlier refill cannot mix the
     * old context with the new one.
     */
    suspend fun prepare(queue: List<Music>, index: Int, context: QueueContext, shuffle: Boolean? = null): MediaSession.MediaItemsWithStartPosition? {
        if (needsAccount(queue)) withTimeoutOrNull(ACCOUNT_WAIT_MS) { SpotifyAccount.ready.first { it } }
        if (shuffle != null) presetShuffle(shuffle)
        val ordered = if (shuffle == true && queue.isNotEmpty()) {
            // A shuffled context starts from any of its tracks.
            val playable = queue.withIndex().filter { it.value.isPlayableTrack() }
            order(queue, playable.randomOrNull()?.index ?: return null)
        } else order(queue, index)
        val (tracks, start) = ordered ?: return null
        return prepareOrdered(tracks, start, context, 0L)
    }

    /** The saved queue, for playback resumption. */
    suspend fun resume(snapshot: QueueSnapshot): MediaSession.MediaItemsWithStartPosition? {
        val tracks = snapshot.tracks.filter(Music::isPlayableTrack)
        val current = snapshot.tracks.getOrNull(snapshot.index) ?: return null
        val start = tracks.indexOfFirst { it.id == current.id }.takeIf { it >= 0 } ?: return null
        if (needsAccount(tracks)) withTimeoutOrNull(ACCOUNT_WAIT_MS) { SpotifyAccount.ready.first { it } }
        ShuffleMemory.enabled = snapshot.shuffle; ShuffleMemory.original = null
        player.repeatMode = snapshot.repeat
        return prepareOrdered(tracks, start, QueueContext(snapshot.contextId, snapshot.contextTitle), snapshot.positionMs)
    }

    private fun prepareOrdered(tracks: List<Music>, start: Int, context: QueueContext, positionMs: Long): MediaSession.MediaItemsWithStartPosition {
        pendingLoad?.cancel(); pendingLoad = null
        val (shown, earlier, later) = window(tracks, start)
        val queued = userQueue()
        val first = start - windowStart(start)
        val items = shown.map { mediaItem(it) }.toMutableList().apply { addAll(first + 1, queued.map { mediaItem(it, queued = true) }) }
        val pending = Prepared(items.map { it.mediaId }, before, after, mutableContext.value)
        prepared = pending
        pendingExtension = emptyList()
        before = earlier; after = later
        setContext(context)
        requested(tracks[start].id)
        scope.launch {
            delay(PREPARED_TIMEOUT_MS)
            if (prepared !== pending) return@launch
            // The controller never applied it: the window in the player keeps its own context.
            prepared = null; pendingExtension = emptyList(); before = pending.before; after = pending.after; setContext(pending.context)
            update()
        }
        return MediaSession.MediaItemsWithStartPosition(items, first, positionMs)
    }

    private fun settlePrepared() {
        val pending = prepared ?: return
        if (player.mediaItemCount != pending.ids.size) return
        if (!QueueWindow.settles((0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }, pending.ids)) return
        prepared = null
        val extension = pendingExtension
        pendingExtension = emptyList()
        if (extension.isNotEmpty()) scope.launch { extendContext(extension) }
    }

    /** The tracks the user queued, waiting right after the current one. */
    private fun userQueue(): List<Music> {
        val count = player.mediaItemCount
        if (count == 0) return emptyList()
        return (player.currentMediaItemIndex + 1 until count).asSequence()
            .map(player::getMediaItemAt).takeWhile(MediaItem::isQueued).map(::musicOf).toList()
    }

    /**
     * Spotify's "Add to queue": after the current track and after what the user already queued,
     * before the rest of the playlist or album. Queued tracks are never shuffled.
     */
    fun addToQueue(tracks: List<Music>) {
        val valid = tracks.filter(Music::isPlayableTrack)
        if (valid.isEmpty()) return
        if (player.mediaItemCount == 0) { play(valid, 0); return }
        val position = player.currentMediaItemIndex + 1 + userQueue().size
        player.addMediaItems(position, valid.map { mediaItem(it, queued = true) })
        queueChanged = true; update()
    }

    /** "Play next": at the head of the user's queue. */
    fun playNext(tracks: List<Music>) {
        val valid = tracks.filter(Music::isPlayableTrack)
        if (valid.isEmpty()) return
        if (player.mediaItemCount == 0) { play(valid, 0); return }
        player.addMediaItems(player.currentMediaItemIndex + 1, valid.map { mediaItem(it, queued = true) })
        queueChanged = true; update()
    }

    /** Use the radio as the new context without replacing the playing seed or seeking. */
    fun continueWithRadio(seedId: String, tracks: List<Music>, context: QueueContext? = null) {
        // The user or an automatic transition may have changed tracks while the radio was loading.
        val current = player.currentMediaItem?.takeIf { it.mediaId == seedId } ?: return
        val following = tracks.filter { it.id != seedId && it.isPlayableTrack() }
        if (following.isEmpty()) return
        ShuffleMemory.original = (listOf(musicOf(current)) + following).takeIf { ShuffleMemory.enabled }
        replaceAroundCurrent(emptyList(), if (ShuffleMemory.enabled) following.shuffled() else following, userQueue())
        context?.let(::setContext)
        queueChanged = true
        update()
    }

    /** Adds [tracks] at the end of the context (a radio after an artist's popular tracks), leaving out those already in it. */
    fun extendContext(tracks: List<Music>) {
        // Held until the window handed to a controller reaches the player.
        if (prepared != null) { pendingExtension = pendingExtension + tracks; return }
        if (player.mediaItemCount == 0) return
        val known = HashSet<String>().apply { (before + queue + after).forEach { add(it.id) } }
        val added = tracks.filter { it.isPlayableTrack() && known.add(it.id) }
        if (added.isEmpty()) return
        after = after + added
        update()
    }

    /** The whole context and the position of the current track in it. */
    fun context(): Pair<List<Music>, Int> = (before + queue) + after to before.size + mutableState.value.index

    /** Keeps a margin of tracks on both sides of the current one, and the player small. */
    private fun refill() {
        val current = player.currentMediaItemIndex
        val plan = QueueWindow.refill(player.mediaItemCount, current, before.size, after.size, player.repeatMode == Player.REPEAT_MODE_ALL)
        if (plan.none) return
        if (plan.append > 0) {
            // With "repeat all", the start of the context follows its end.
            val chunk: List<Music>
            if (plan.appendFromBefore) { chunk = before.take(plan.append); before = before.drop(plan.append) }
            else { chunk = after.take(plan.append); after = after.drop(plan.append) }
            player.addMediaItems(chunk.map { mediaItem(it) }); queueChanged = true
        }
        if (plan.prepend > 0) {
            val chunk = before.takeLast(plan.prepend)
            before = before.dropLast(plan.prepend)
            player.addMediaItems(0, chunk.map { mediaItem(it) }); queueChanged = true
        } else if (plan.drop > 0) {
            val dropped = (0 until plan.drop).map { musicOf(player.getMediaItemAt(it)) }
            before = before + dropped
            player.removeMediaItems(0, dropped.size); queueChanged = true
        }
    }

    fun toggle() = togglePlayback(player)
    fun next() { requested(null); player.seekToNextMediaItem() }
    fun previous() = player.seekToPrevious()
    fun previousTrack() { if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem() else player.seekTo(0) }
    fun seek(positionMs: Int) {
        val failed = player.playerError != null
        player.seekTo(positionMs.coerceAtLeast(0).toLong())
        if (failed) player.prepare()
    }

    /** Turns the queue's shuffle on or off: the order around the current track changes, the track keeps playing. */
    fun shuffle() {
        val queued = userQueue()
        val window = (0 until player.mediaItemCount).map { musicOf(player.getMediaItemAt(it)) }
        // The user's queue stays apart: never shuffled, always first after the current track.
        val (items, current) = QueueWindow.withoutUserQueue(before, window, player.currentMediaItemIndex, queued.size, after)
        ShuffleMemory.enabled = !ShuffleMemory.enabled
        ShuffleMemory.save(appContext)
        val original = ShuffleMemory.original
        when {
            items.isEmpty() -> ShuffleMemory.original = null
            ShuffleMemory.enabled -> {
                ShuffleMemory.original = items
                replaceAroundCurrent(emptyList(), (items.take(current) + items.drop(current + 1)).shuffled(), queued)
            }
            original != null -> {
                ShuffleMemory.original = null
                val position = original.indexOfFirst { it.id == items.getOrNull(current)?.id }
                if (position >= 0) replaceAroundCurrent(original.take(position), original.drop(position + 1), queued)
            }
        }
        queueChanged = true
        update()
    }

    /** The current item is never removed, so its audio keeps playing while the queue changes around it. */
    private fun replaceAroundCurrent(earlier: List<Music>, later: List<Music>, queued: List<Music> = emptyList()) {
        // Timeline callbacks can run during the edits. Discard the old window before they can refill it.
        before = emptyList(); after = emptyList()
        prepared = null
        val current = player.currentMediaItemIndex
        if (current + 1 < player.mediaItemCount) player.removeMediaItems(current + 1, player.mediaItemCount)
        if (current > 0) player.removeMediaItems(0, current)
        val shownAfter = later.take(QueueWindow.AHEAD)
        val shownBefore = earlier.takeLast(QueueWindow.BEHIND)
        val following = queued.map { mediaItem(it, queued = true) } + shownAfter.map { mediaItem(it) }
        if (following.isNotEmpty()) player.addMediaItems(1, following)
        if (shownBefore.isNotEmpty()) player.addMediaItems(0, shownBefore.map { mediaItem(it) })
        before = earlier.dropLast(QueueWindow.BEHIND); after = later.drop(QueueWindow.AHEAD)
    }

    fun repeat() { player.repeatMode = (player.repeatMode + 1) % 3 }

    fun stop() {
        pendingLoad?.cancel(); pendingLoad = null
        prepared = null
        ShuffleMemory.original = null
        queueChanged = true
        before = emptyList(); after = emptyList()
        setContext(QueueContext())
        player.stop(); player.clearMediaItems()
        mutableState.value = Playback(shuffle = ShuffleMemory.enabled)
        snapshots.clear()
    }

    fun pause() = player.pause()

    fun seekToItem(index: Int) {
        if (index !in 0 until player.mediaItemCount) return
        val failed = player.playerError != null
        requested(player.getMediaItemAt(index).mediaId)
        player.seekToDefaultPosition(index)
        if (failed) player.prepare()
        player.play()
    }

    fun insert(index: Int, tracks: List<Music>) {
        val valid = tracks.filter(Music::isPlayableTrack)
        if (valid.isEmpty()) return
        player.addMediaItems(index.coerceIn(0, player.mediaItemCount), valid.map { mediaItem(it) })
        queueChanged = true; update()
    }

    fun removeAt(index: Int) {
        if (index !in 0 until player.mediaItemCount) return
        val id = player.getMediaItemAt(index).mediaId
        ShuffleMemory.original = ShuffleMemory.original?.let { list ->
            list.indexOfFirst { it.id == id }.let { found -> if (found < 0) list else list.take(found) + list.drop(found + 1) }
        }
        player.removeMediaItem(index); queueChanged = true; update()
    }

    fun move(from: Int, to: Int) { player.moveMediaItem(from, to); queueChanged = true; update() }

    fun clearExceptCurrent() {
        val current = player.currentMediaItemIndex
        if (current + 1 < player.mediaItemCount) player.removeMediaItems(current + 1, player.mediaItemCount)
        if (current > 0) player.removeMediaItems(0, current)
        ShuffleMemory.original = null
        before = emptyList(); after = emptyList()
        queueChanged = true
        update()
    }

    private fun update() {
        if (prepared == null) refill()
        if (queueChanged || queue.size != player.mediaItemCount) {
            queue = (0 until player.mediaItemCount).map { musicOf(player.getMediaItemAt(it)) }
            queueChanged = false
            queueRevision++
        }
        val index = player.currentMediaItemIndex.coerceAtLeast(0)
        if (requestedAt > 0 && player.isPlaying) {
            val id = player.currentMediaItem?.mediaId
            if (requestedId == null || requestedId == id) {
                val elapsed = SystemClock.elapsedRealtime() - requestedAt
                android.util.Log.i("SpotifeurTiming", "heard \"${player.mediaMetadata.title}\" $elapsed ms after the request " +
                    "(source=${player.currentMediaItem?.source()}, position=${player.currentPosition} ms)")
                if (CarMode.active.value) android.util.Log.i(AUTO_TAG, "audio heard ${elapsed} ms after the request")
                requestedAt = 0
            }
        }
        if (Skibidisong.isActive && prepared == null) {
            val focus = "${player.currentMediaItem?.mediaId}:$queueRevision:${after.size}:${before.size}"
            if (focus != lastFocus) {
                lastFocus = focus
                // The current track, the user's queue and the rest of the context, then what was played.
                Skibidisong.focus(queue.getOrNull(index), queue.drop(index + 1) + after + before + queue.take(index))
            }
        }
        val duration = player.duration.takeUnless { it == C.TIME_UNSET || it < 0 }
            ?: queue.getOrNull(index)?.durationMs?.toLong() ?: 0
        val failure = player.playerError
        var spotifyPlaybackRefused = failure?.hasNativePlaybackRefusal() == true
        if (spotifyPlaybackRefused && fr.spotifeur.data.preferences.SettingsStore.get(appContext).settings.value.skibidisong) {
            // The account turned out to be restricted: its tracks move to YouTube Music, without an error.
            Skibidisong.reportRefusal()
            spotifyPlaybackRefused = false
        }
        val error = failure?.takeUnless { it.hasNativePlaybackRefusal() && Skibidisong.isActive }?.let {
            if (spotifyPlaybackRefused) appContext.getString(R.string.spotify_playback_refused)
            else generateSequence<Throwable>(it) { cause -> cause.cause }.take(12)
                .firstOrNull { it is SpotifyFailure || it is fr.spotifeur.data.youtube.YouTubeFailure }?.message
                ?: if (!fr.spotifeur.data.NetworkMonitor.online.value) "This track is not available offline."
                else playbackErrorMessage(failure.errorCode)
        }
        mutableState.value = Playback(queue, index, player.isPlaying, player.playbackState == Player.STATE_BUFFERING,
            player.currentPosition.coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            ShuffleMemory.enabled, player.repeatMode, error, player.hasNextMediaItem() || after.isNotEmpty(), player.playWhenReady, currentAudioFormat(player),
            userQueue().size, spotifyPlaybackRefused)
    }

    /** At most [SNAPSHOT_LIMIT] tracks around the current one, with what is needed to resume them. */
    fun snapshot(): QueueSnapshot? {
        if (player.mediaItemCount == 0 || prepared != null) return null
        val window = (0 until player.mediaItemCount).map { musicOf(player.getMediaItemAt(it)) }
        val all = before + window + after
        val position = before.size + player.currentMediaItemIndex
        val from = (position - SNAPSHOT_BEHIND).coerceAtLeast(0)
        val to = (from + SNAPSHOT_LIMIT).coerceAtMost(all.size)
        val context = mutableContext.value
        return QueueSnapshot(all.subList(from, to), position - from, player.currentPosition.coerceAtLeast(0),
            ShuffleMemory.enabled, player.repeatMode, context.id, context.title)
    }

    private fun save() { snapshot()?.let(snapshots::save) }

    private fun saveWhilePlaying(playing: Boolean) {
        saveTicker?.cancel()
        saveTicker = if (!playing) null else scope.launch {
            while (isActive) { delay(SAVE_EVERY_MS); save() }
        }
    }

    override fun close() {
        save()
        saveTicker?.cancel(); pendingLoad?.cancel()
        jobs.forEach(Job::cancel)
        accountListener.close()
        player.removeListener(listener)
    }

    companion object {
        /** A corrected recording replaces the playing one only this early in the track. */
        private const val CORRECTION_WINDOW_MS = 30_000L
        /** How long a new queue waits for the saved Spotify session on a cold start. */
        private const val ACCOUNT_WAIT_MS = 5_000L
        /** How long a context handed to a controller may take to reach the player. */
        private const val PREPARED_TIMEOUT_MS = 3_000L
        private const val SAVE_EVERY_MS = 10_000L
        const val SNAPSHOT_LIMIT = 500
        private const val SNAPSHOT_BEHIND = 100
        const val AUTO_TAG = "SpotifeurAuto"

        private val mutableCurrent = MutableStateFlow<QueueEngine?>(null)
        /** The engine of the running playback service, if any. Published on the main thread. */
        val current: StateFlow<QueueEngine?> = mutableCurrent.asStateFlow()
        internal fun publish(engine: QueueEngine?) { mutableCurrent.value = engine }
    }
}
