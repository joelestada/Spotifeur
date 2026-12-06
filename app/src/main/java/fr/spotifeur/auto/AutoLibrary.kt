package fr.spotifeur.auto

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import fr.spotifeur.MainActivity
import fr.spotifeur.R
import fr.spotifeur.SpotifeurModel
import fr.spotifeur.data.Music
import fr.spotifeur.data.MusicKind
import fr.spotifeur.data.MusicSource
import fr.spotifeur.data.NetworkMonitor
import fr.spotifeur.data.SpotifyAccount
import fr.spotifeur.data.isLocalPlaylist
import fr.spotifeur.data.isLocalTrack
import fr.spotifeur.data.preferences.SettingsStore
import fr.spotifeur.data.source
import fr.spotifeur.playback.DownloadCenter
import fr.spotifeur.playback.QueueContext
import fr.spotifeur.playback.QueueEngine
import fr.spotifeur.playback.QueueSnapshotStore
import fr.spotifeur.playback.mediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Everything Android Auto reads and asks of the session: the browse tree, search, playing from the tree
 * and by voice, resumption and the custom actions. It reads the shared [SpotifeurModel], so the car and
 * the phone see the same library and the same likes, and plays through the service's [QueueEngine].
 *
 * Callbacks arrive on the main thread and answer at once with a future; disk and network work runs
 * in coroutines. What is on the device is served first; what only the network has gets a few seconds.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@OptIn(FlowPreview::class)
internal class AutoLibrary(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val model: SpotifeurModel by lazy { SpotifeurModel.get(app) }
    private val items = AutoItems(app)
    private val recents = RecentContexts(app)
    private val snapshots = QueueSnapshotStore(app)
    /** Items already given, by media ID, for onGetItem and the browse actions. */
    private val known = lru<String, MediaItem>(MAX_KNOWN)
    /** The tracks and collections behind those items, by their own ID. */
    private val music = lru<String, Music>(MAX_KNOWN)
    private val searches = lru<String, Search>(MAX_SEARCHES)
    private val subscriptions = LinkedHashSet<String>()
    private var rootLimit = BrowseTree.DEFAULT_ROOT_LIMIT
    private var artSize: Int? = null
    private var watching: Job? = null
    private var historyRead = false
    private lateinit var session: MediaLibrarySession

    private class Search(val query: String) {
        val results = MutableStateFlow<List<Music>>(emptyList())
        val done = MutableStateFlow(false)
        val startedAt = SystemClock.elapsedRealtime()
    }

    fun attach(session: MediaLibrarySession) { this.session = session }

    private val engine: QueueEngine? get() = QueueEngine.current.value

    /** Network work for the car: within [timeoutMs], and never an exception that would end the service. */
    private suspend fun <T> safely(timeoutMs: Long = NETWORK_MS, block: suspend () -> T): T? = try {
        withTimeoutOrNull(timeoutMs) { block() }
    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
    catch (failure: Exception) { android.util.Log.w(QueueEngine.AUTO_TAG, "request failed: ${failure.javaClass.simpleName}"); null }

    /** Background work whose failure is only logged. */
    private fun background(block: suspend CoroutineScope.() -> Unit) = scope.launch {
        try { block() } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { android.util.Log.w(QueueEngine.AUTO_TAG, "background work failed: ${failure.javaClass.simpleName}") }
    }

    // Browsing --------------------------------------------------------------------------------------

    fun root(browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
        val started = SystemClock.elapsedRealtime()
        params?.extras?.let { extras ->
            rootLimit = extras.getInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, BrowseTree.DEFAULT_ROOT_LIMIT)
                .takeIf { it > 0 } ?: BrowseTree.DEFAULT_ROOT_LIMIT
            extras.getInt(MediaConstants.EXTRAS_KEY_MEDIA_ART_SIZE_PIXELS, 0).takeIf { it > 0 }?.let { artSize = it }
        }
        model.guest
        withTimeoutOrNull(ACCOUNT_WAIT_MS) { SpotifyAccount.ready.first { it } }
        if (!SpotifyAccount.signedIn && !model.guest.value) return@future LibraryResult.ofError(signInError())
        val labels = labels()
        val root = when {
            params?.isRecent == true -> items.folder(MediaIds.encode(AutoId.RecentRoot), labels.recent)
            params?.isOffline == true -> items.item(BrowseTree.tab(AutoTab.Downloads, labels), artSize, 0)
            params?.isSuggested == true -> items.item(BrowseTree.tab(AutoTab.Home, labels), artSize, 0)
            else -> items.folder(MediaIds.encode(AutoId.Root), app.getString(R.string.app_name))
        }
        android.util.Log.i(QueueEngine.AUTO_TAG, "root in ${SystemClock.elapsedRealtime() - started} ms (limit=$rootLimit)")
        LibraryResult.ofItem(root, LibraryParams.Builder().setExtras(items.rootHints())
            .setRecent(params?.isRecent == true).setOffline(params?.isOffline == true).setSuggested(params?.isSuggested == true).build())
    }

    fun item(mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
        known[mediaId]?.let { return@future LibraryResult.ofItem(it, null) }
        val labels = labels()
        val item = when (val id = MediaIds.decode(mediaId)) {
            AutoId.Root -> items.folder(mediaId, app.getString(R.string.app_name))
            AutoId.RecentRoot -> items.folder(mediaId, labels.recent)
            is AutoId.Tab -> items.item(BrowseTree.tab(id.tab, labels), artSize, 0)
            AutoId.Albums -> items.folder(mediaId, labels.albums)
            AutoId.Artists -> items.folder(mediaId, labels.artists)
            AutoId.Local -> items.folder(mediaId, labels.deviceFiles, playable = Style.List)
            is AutoId.Collection -> items.item(BrowseTree.collection(musicFor(id.id), LibraryData(), null), artSize, 0)
            is AutoId.Artist -> items.item(BrowseTree.artist(musicFor(id.id, MusicKind.Artist)), artSize, 0)
            else -> null
        } ?: return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        LibraryResult.ofItem(item, null)
    }

    fun children(browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?):
        ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val started = SystemClock.elapsedRealtime()
        val id = MediaIds.decode(parentId) ?: return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        ready()
        val labels = labels()
        val data = data()
        val nodes: List<BrowseNode> = when (id) {
            AutoId.Root -> BrowseTree.root(rootLimit, labels)
            AutoId.RecentRoot -> resumeNodes()
            is AutoId.Tab -> when (id.tab) {
                AutoTab.Home -> BrowseTree.home(data, labels)
                AutoTab.Library -> BrowseTree.library(data, labels, BrowseTree.tabs(rootLimit))
                AutoTab.Playlists -> BrowseTree.playlists(data, labels)
                AutoTab.Downloads -> BrowseTree.downloads(data, labels)
            }
            AutoId.Albums -> BrowseTree.albums(data)
            AutoId.Artists -> BrowseTree.artists(data)
            AutoId.Local -> BrowseTree.tracks(Contexts.LOCAL, data.deviceFiles, data, labels)
            is AutoId.Collection -> {
                val tracks = quickTracks(id.id) ?: return@future unavailable()
                BrowseTree.tracks(id.id, tracks, data, labels)
            }
            is AutoId.Artist -> artistNodes(id.id, data, labels) ?: return@future unavailable()
            else -> emptyList()
        }
        val list = nodes.map { node -> remember(node, browser) }
        val from = (page.toLong() * pageSize).coerceAtMost(list.size.toLong()).toInt()
        val paged = if (pageSize <= 0 || pageSize == Int.MAX_VALUE) list.drop(from) else list.drop(from).take(pageSize)
        android.util.Log.i(QueueEngine.AUTO_TAG, "children of ${kind(id)}: ${paged.size} in ${SystemClock.elapsedRealtime() - started} ms")
        LibraryResult.ofItemList(ImmutableList.copyOf(paged), params)
    }

    /** Android Auto connected: the model, the library and the covers of the home tab are made ready. */
    suspend fun warmUp() {
        try {
            val started = SystemClock.elapsedRealtime()
            ready()
            BrowseTree.home(data(), labels()).take(WARM_COVERS).forEach { node ->
                ArtworkUris.of(node.image, ArtworkPolicy.size(artSize))?.let { ArtworkCache.prefetch(app, it) }
            }
            android.util.Log.i(QueueEngine.AUTO_TAG, "warm-up in ${SystemClock.elapsedRealtime() - started} ms")
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { android.util.Log.w(QueueEngine.AUTO_TAG, "warm-up failed: ${failure.javaClass.simpleName}") }
    }

    fun subscribed(parentId: String) { subscriptions.add(parentId); watch() }
    fun unsubscribed(parentId: String) { subscriptions.remove(parentId) }

    /** Library changes reach the subscribed nodes, at most every 300 ms. */
    private fun watch() {
        if (watching != null) return
        val sources: List<Flow<Any?>> = listOf(model.library, model.pins, model.localTracks, model.localPlaylists, model.youTubePlaylists,
            model.favorites, DownloadCenter.downloads, DownloadCenter.collections)
        watching = scope.launch {
            merge(*sources.map { it.drop(1) }.toTypedArray()).debounce(NOTIFY_DEBOUNCE_MS).collect {
                subscriptions.toList().forEach { session.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
            }
        }
    }

    private suspend fun ready() {
        if (!historyRead) {
            historyRead = true
            withContext(Dispatchers.IO) { model.listeningHistory.load() }
        }
        // The library on the device comes first; a library never read waits a few seconds for the network.
        withTimeoutOrNull(LIBRARY_WAIT_MS) { model.library.first { it.content != null } }
        watch()
    }

    private fun data(): LibraryData {
        val content = model.library.value.content
        val downloads = DownloadCenter.downloads.value.values.filter { it.isComplete }.map { it.track }
        val collections = DownloadCenter.collections.value.values.filter { it.total > 0 && it.completed >= it.total }.map { it.collection }
        val inCollections = collections.flatMapTo(HashSet()) { collection -> collection.tracks.map(Music::id) }
        val local = model.localPlaylists.value.map { it.asMusic() }
        val youTube = model.youTubePlaylists.value
        val elsewhere = (local + youTube).mapTo(HashSet(), Music::id)
        return LibraryData(
            likedCount = content?.savedTrackCount ?: 0,
            spotifyPlaylists = content?.playlists.orEmpty().filter { it.id !in elsewhere && !it.isLocalPlaylist && it.source == MusicSource.Spotify },
            localPlaylists = local,
            youTubePlaylists = youTube,
            albums = content?.albums.orEmpty(),
            artists = content?.artists.orEmpty(),
            pins = model.pins.value,
            recentContexts = recents.items(),
            recentTracks = model.listeningHistory.entries.value.map { it.track }.distinctBy(Music::id).take(BrowseTree.MAX_RECENT),
            downloadedCollections = collections.map { it.item },
            downloadedTracks = downloads.filter { it.id !in inCollections },
            downloadedIds = downloads.mapTo(HashSet(), Music::id) + collections.map { it.item.id },
            deviceFiles = model.localTracks.value,
        )
    }

    private fun remember(node: BrowseNode, browser: MediaSession.ControllerInfo): MediaItem {
        val item = items.item(node, artSize, browser.maxCommandsForMediaItems)
        known[node.id] = item
        node.music?.let { music[it.id] = it }
        return item
    }

    private suspend fun resumeNodes(): List<BrowseNode> {
        val snapshot = withContext(Dispatchers.IO) { snapshots.load() } ?: return emptyList()
        val track = snapshot.track ?: return emptyList()
        return listOf(BrowseNode(MediaIds.encode(AutoId.Resume), track.title, subtitle = track.subtitle.ifEmpty { null }, playable = true,
            type = NodeType.Track, image = track.imageUrl, durationMs = track.durationMs.takeIf { it > 0 }?.toLong(), music = track))
    }

    private suspend fun artistNodes(artistId: String, data: LibraryData, labels: Labels): List<BrowseNode>? {
        val artist = musicFor(artistId, MusicKind.Artist)
        val detail = safely { model.detailForActions(artist) } ?: return null
        val related = detail.related.associateBy(Music::id)
        val profile = detail.artist
        val ordered = profile?.let { (it.popularReleases + it.albums + it.singles + it.compilations).distinct().mapNotNull(related::get) }.orEmpty()
        val releases = ordered.ifEmpty { detail.related.filter { it.kind == MusicKind.Album } }
        return BrowseTree.artistPage(artistId, detail.tracks, releases, data, labels)
    }

    private fun unavailable(): LibraryResult<ImmutableList<MediaItem>> = LibraryResult.ofError(SessionError(SessionError.ERROR_IO,
        app.getString(if (NetworkMonitor.online.value) R.string.auto_unavailable else R.string.auto_offline)))

    private fun signInError(): SessionError {
        val intent = PendingIntent.getActivity(app, REQUEST_SIGN_IN, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, app.getString(R.string.auto_sign_in), Bundle().apply {
            putString(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT, app.getString(R.string.auto_open_phone))
            putParcelable(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT, intent)
        })
    }

    // Contexts ---------------------------------------------------------------------------------------

    /** A collection, artist or track by its ID: from what was shown, from the library, or a bare item. */
    private fun musicFor(id: String, kind: MusicKind? = null): Music {
        music[id]?.let { return it }
        val content = model.library.value.content
        val candidates = sequenceOf(content?.playlists, content?.albums, content?.artists, model.pins.value, recents.items(),
            model.youTubePlaylists.value, model.localPlaylists.value.map { it.asMusic() },
            DownloadCenter.collections.value.values.map { it.collection.item })
        candidates.filterNotNull().flatten().firstOrNull { it.id == id }?.let { return it }
        if (id == BrowseTree.LIKED_ID) return Music(id, labels().liked, "", MusicKind.Playlist)
        val guessed = kind ?: when {
            id.startsWith("spotify:album:") || id.startsWith(fr.spotifeur.data.youtube.YTM_ALBUM_PREFIX) -> MusicKind.Album
            id.startsWith("spotify:artist:") || id.startsWith(fr.spotifeur.data.youtube.YTM_ARTIST_PREFIX) -> MusicKind.Artist
            else -> MusicKind.Playlist
        }
        return Music(id, "", "", guessed)
    }

    /** What the device knows of a context at once, or what the network gives within a few seconds. */
    private suspend fun quickTracks(context: String): List<Music>? {
        val data = data()
        return when (context) {
            Contexts.LOCAL -> data.deviceFiles
            Contexts.DOWNLOADS -> data.downloadedTracks
            Contexts.RECENT -> data.recentTracks
            Contexts.PINS -> data.pins.filter { it.kind == MusicKind.Track }
            else -> {
                val artist = Contexts.artistOfTop(context)
                if (artist != null) safely { model.detailForActions(musicFor(artist, MusicKind.Artist)) }?.tracks
                else collectionTracks(context)
            }
        }?.let(model::withLocalFiles)
    }

    private suspend fun collectionTracks(id: String): List<Music>? {
        // A downloaded collection plays from the device, with or without network.
        DownloadCenter.collections.value[id]?.collection?.tracks?.takeIf { it.isNotEmpty() && !NetworkMonitor.online.value }?.let { return it }
        if (id == BrowseTree.LIKED_ID) return model.library.value.content?.savedTracks
        val item = musicFor(id)
        if (item.isLocalPlaylist) return safely { model.tracksOf(item) }
        return safely {
            if (id.startsWith(fr.spotifeur.data.youtube.YTM_PLAYLIST_PREFIX)) model.tracksOf(item) else model.detailForActions(item)?.tracks
        } ?: DownloadCenter.collections.value[id]?.collection?.tracks
    }

    /** The whole context, however long it takes to read; null when there is nothing more to add. */
    private suspend fun completeTracks(context: String): List<Music>? = when {
        context == BrowseTree.LIKED_ID -> model.tracksOf(musicFor(context))
        context.startsWith("@") -> null
        else -> musicFor(context).takeUnless { it.isLocalPlaylist }?.let { model.tracksOf(it) }
    }

    private fun contextTitle(context: String): String {
        val labels = labels()
        return when (context) {
            Contexts.LOCAL -> labels.deviceFiles
            Contexts.DOWNLOADS -> labels.downloads
            Contexts.RECENT -> labels.recent
            Contexts.PINS -> labels.pinned
            else -> Contexts.artistOfTop(context)?.let { musicFor(it, MusicKind.Artist).title } ?: musicFor(context).title
        }
    }

    // Playing ----------------------------------------------------------------------------------------

    fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
        val started = SystemClock.elapsedRealtime()
        ready()
        val first = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull() ?: throw UnsupportedOperationException("Nothing to play")
        val id = MediaIds.decode(first.mediaId)
        val search = first.requestMetadata.searchQuery
        val result = when {
            id != null -> play(id)
            search != null -> voice(search, first.requestMetadata.extras)
            else -> null
        } ?: throw UnsupportedOperationException("This item cannot be played")
        android.util.Log.i(QueueEngine.AUTO_TAG, "playback prepared in ${SystemClock.elapsedRealtime() - started} ms")
        result
    }

    /** Items added by a controller: each media ID becomes the tracks it names, queued as given. */
    fun addMediaItems(mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> = scope.future {
        ready()
        mediaItems.flatMap { item -> tracksOf(item.mediaId).orEmpty().map { mediaItem(it) } }
            .ifEmpty { throw UnsupportedOperationException("Nothing to add") }
    }

    private suspend fun play(id: AutoId): MediaSession.MediaItemsWithStartPosition? = when (id) {
        is AutoId.Track -> {
            val tracks = quickTracks(id.context)?.takeIf { it.isNotEmpty() }
            if (tracks == null) singleTrack(id.trackId)?.let { start(null, listOf(it), 0, null) }
            else {
                val index = id.index.takeIf { tracks.getOrNull(it)?.id == id.trackId } ?: tracks.indexOfFirst { it.id == id.trackId }.takeIf { it >= 0 } ?: 0
                start(id.context, tracks, index, null)
            }
        }
        is AutoId.PlayAll -> quickTracks(id.context)?.takeIf { it.isNotEmpty() }?.let { start(id.context, it, 0, false) }
        is AutoId.Shuffle -> quickTracks(id.context)?.takeIf { it.isNotEmpty() }?.let { start(id.context, it, 0, true) }
        is AutoId.Collection -> quickTracks(id.id)?.takeIf { it.isNotEmpty() }?.let { start(id.id, it, 0, null) }
        is AutoId.Artist -> artist(musicFor(id.id, MusicKind.Artist))
        is AutoId.SearchTrack -> (searches[searchKey(id.query)]?.results?.value?.firstOrNull { it.id == id.trackId } ?: singleTrack(id.trackId))
            ?.let { song(it) }
        AutoId.Resume -> resume()
        else -> null
    }

    /**
     * Starts [tracks] as the queue, from [index]. A context the device only partly knows (a long playlist)
     * starts at once; the rest joins the queue when it has been read.
     */
    private suspend fun start(context: String?, tracks: List<Music>, index: Int, shuffle: Boolean?): MediaSession.MediaItemsWithStartPosition? {
        val engine = engine ?: return null
        val title = context?.let(::contextTitle).orEmpty()
        val result = engine.prepare(tracks, index, QueueContext(context, title), shuffle) ?: return null
        if (context != null && !context.startsWith("@")) recents.record(musicFor(context).let { if (it.title.isBlank()) it.copy(title = title) else it })
        if (context != null && NetworkMonitor.online.value) background {
            val complete = safely(COMPLETE_MS) { completeTracks(context) } ?: return@background
            if (engine.context.value.id != context) return@background
            val known = tracks.mapTo(HashSet(), Music::id)
            val rest = complete.filter { it.id !in known }
            engine.extendContext(if (shuffle == true || engine.state.value.shuffle) rest.shuffled() else rest)
        }
        return result
    }

    /** A single track, then its radio. */
    private suspend fun song(track: Music): MediaSession.MediaItemsWithStartPosition? {
        val result = start(null, listOf(track), 0, null) ?: return null
        radioAfter(track)
        return result
    }

    /** The artist's popular tracks, then a radio of the artist. */
    private suspend fun artist(artist: Music): MediaSession.MediaItemsWithStartPosition? {
        val context = Contexts.top(artist.id)
        music[artist.id] = artist
        val top = quickTracks(context)?.takeIf { it.isNotEmpty() } ?: return null
        val result = start(context, top, 0, false) ?: return null
        background {
            val radio = safely(COMPLETE_MS) { model.radioTracks(artist) } ?: return@background
            if (engine?.context?.value?.id == context) engine?.extendContext(radio)
        }
        return result
    }

    private fun radioAfter(seed: Music) {
        background {
            val engine = engine ?: return@background
            withTimeoutOrNull(RADIO_WAIT_MS) { engine.state.first { it.track?.id == seed.id } } ?: return@background
            val radio = safely(COMPLETE_MS) { model.radioTracks(seed) } ?: return@background
            engine.continueWithRadio(seed.id, radio)
        }
    }

    private suspend fun resume(): MediaSession.MediaItemsWithStartPosition? {
        val snapshot = withContext(Dispatchers.IO) { snapshots.load() } ?: return null
        return engine?.resume(snapshot)
    }

    /** Playback resumption: the saved queue; without [forPlayback], only its current track, at once. */
    fun resumption(forPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
        val snapshot = withContext(Dispatchers.IO) { snapshots.load() } ?: throw UnsupportedOperationException("Nothing to resume")
        if (!forPlayback) {
            val track = snapshot.track ?: throw UnsupportedOperationException("Nothing to resume")
            return@future MediaSession.MediaItemsWithStartPosition(listOf(mediaItem(track)), 0, snapshot.positionMs)
        }
        val engine = engine ?: throw IllegalStateException("The player is not ready")
        engine.resume(snapshot) ?: throw UnsupportedOperationException("Nothing to resume")
    }

    private fun singleTrack(trackId: String): Music? = music[trackId]?.takeIf { it.kind == MusicKind.Track }
        ?: model.localTracks.value.firstOrNull { it.id == trackId }

    /** The tracks a media ID names, for queueing. */
    private suspend fun tracksOf(mediaId: String): List<Music>? = when (val id = MediaIds.decode(mediaId)) {
        is AutoId.Track -> (quickTracks(id.context)?.firstOrNull { it.id == id.trackId } ?: singleTrack(id.trackId))?.let(::listOf)
        is AutoId.SearchTrack -> (searches[searchKey(id.query)]?.results?.value?.firstOrNull { it.id == id.trackId } ?: singleTrack(id.trackId))?.let(::listOf)
        is AutoId.Collection -> quickTracks(id.id)
        is AutoId.PlayAll -> quickTracks(id.context)
        is AutoId.Shuffle -> quickTracks(id.context)?.shuffled()
        is AutoId.Artist -> quickTracks(Contexts.top(id.id))
        else -> null
    }

    // Voice ------------------------------------------------------------------------------------------

    private suspend fun voice(query: String, extras: Bundle?): MediaSession.MediaItemsWithStartPosition? {
        val plan = VoiceQuery.plan(query, extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS), extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST),
            extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM), extras?.getString(MediaStore.EXTRA_MEDIA_TITLE), extras?.getString(MediaStore.EXTRA_MEDIA_PLAYLIST))
        android.util.Log.i(QueueEngine.AUTO_TAG, "voice request: ${plan::class.simpleName}")
        return when (plan) {
            VoicePlan.Resume -> resume() ?: liked(shuffle = true)
            is VoicePlan.Playlist -> {
                val data = data()
                val own = VoiceQuery.best(plan.name, data.spotifyPlaylists + data.localPlaylists + data.youTubePlaylists, Music::title)
                    ?: Music(BrowseTree.LIKED_ID, labels().liked, "", MusicKind.Playlist).takeIf { VoiceQuery.best(plan.name, listOf(it), Music::title) != null }
                val found = own ?: searchFirst(plan.name, MusicKind.Playlist)
                found?.let { collection(it) }
            }
            is VoicePlan.Artist -> (VoiceQuery.best(plan.name, data().artists, Music::title) ?: searchFirst(plan.name, MusicKind.Artist))?.let { artist(it) }
            is VoicePlan.Album -> searchFirst(listOfNotNull(plan.name, plan.artist).joinToString(" "), MusicKind.Album)?.let { collection(it) }
            is VoicePlan.Song -> searchFirst(listOfNotNull(plan.title, plan.artist).joinToString(" "), MusicKind.Track)?.let { song(it) }
            is VoicePlan.Anything -> {
                val first = search(plan.query).firstOrNull() ?: return null
                when (first.kind) {
                    MusicKind.Track -> song(first)
                    MusicKind.Artist -> artist(first)
                    else -> collection(first)
                }
            }
        }
    }

    private suspend fun liked(shuffle: Boolean): MediaSession.MediaItemsWithStartPosition? =
        quickTracks(BrowseTree.LIKED_ID)?.takeIf { it.isNotEmpty() }?.let { start(BrowseTree.LIKED_ID, it, 0, shuffle) }

    private suspend fun collection(item: Music): MediaSession.MediaItemsWithStartPosition? {
        music[item.id] = item
        return quickTracks(item.id)?.takeIf { it.isNotEmpty() }?.let { start(item.id, it, 0, null) }
    }

    private suspend fun searchFirst(query: String, kind: MusicKind): Music? = search(query).firstOrNull { it.kind == kind }

    // Search -----------------------------------------------------------------------------------------

    fun search(browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
        val search = startSearch(query)
        val legacy = browser.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION
        background {
            if (legacy) {
                // An older browser reads the first notification only: give it the complete results.
                withTimeoutOrNull(SEARCH_MS) { search.done.first { it } }
                session.notifySearchResultChanged(browser, query, search.results.value.size, params)
            } else {
                var last = -1
                withTimeoutOrNull(SEARCH_MS) {
                    search.results.collect { results ->
                        if (results.size != last) { last = results.size; session.notifySearchResultChanged(browser, query, results.size, params) }
                        if (search.done.value) return@collect
                    }
                }
            }
        }
        return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofVoid(params))
    }

    fun searchResult(browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?):
        ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
        val search = startSearch(query)
        withTimeoutOrNull(SEARCH_MS) { search.done.first { it } }
        val labels = labels()
        val nodes = BrowseTree.search(query, search.results.value, data(), labels)
        val list = nodes.map { remember(it, browser) }
        val from = (page.toLong() * pageSize).coerceAtMost(list.size.toLong()).toInt()
        val paged = if (pageSize <= 0 || pageSize == Int.MAX_VALUE) list.drop(from) else list.drop(from).take(pageSize)
        android.util.Log.i(QueueEngine.AUTO_TAG, "search: ${paged.size} results in ${SystemClock.elapsedRealtime() - search.startedAt} ms")
        LibraryResult.ofItemList(ImmutableList.copyOf(paged), params)
    }

    /** One search per query for a while: Spotify (with an account), YouTube Music and the device. */
    private fun startSearch(query: String): Search {
        val key = searchKey(query)
        searches[key]?.takeIf { SystemClock.elapsedRealtime() - it.startedAt < SEARCH_TTL_MS }?.let { return it }
        val search = Search(query)
        searches[key] = search
        background {
            try {
                ready()
                val results = if (!NetworkMonitor.online.value) offlineMatches(query)
                    else safely(SEARCH_MS) { model.searchEverywhere(query) { partial -> search.results.value = partial } }
                        ?: search.results.value.ifEmpty { offlineMatches(query) }
                results.forEach { if (it.kind == MusicKind.Track) music[it.id] = it }
                search.results.value = results
            } finally { search.done.value = true }
        }
        return search
    }

    private suspend fun search(query: String): List<Music> {
        val search = startSearch(query)
        withTimeoutOrNull(SEARCH_MS) { search.done.first { it } }
        return search.results.value
    }

    /** Without network: device files and downloads only. */
    private fun offlineMatches(query: String): List<Music> {
        val data = data()
        return (data.deviceFiles + DownloadCenter.downloads.value.values.filter { it.isComplete }.map { it.track } + data.downloadedCollections)
            .filter { fr.spotifeur.utils.matchesWords(query, it.title, it.subtitle, it.album) }.distinctBy(Music::id)
    }

    private fun searchKey(query: String) = VoiceQuery.normalize(query)

    // Actions ----------------------------------------------------------------------------------------

    fun customCommand(command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> = scope.future {
        val engine = engine
        val mediaId = args.getString(MediaConstants.EXTRA_KEY_MEDIA_ID)
        when (command.customAction) {
            AutoCommands.LIKE -> currentTrack()?.let(model::toggleFavorite)
            AutoCommands.SHUFFLE -> engine?.shuffle()
            AutoCommands.REPEAT -> engine?.repeat()
            AutoCommands.RADIO -> currentTrack()?.let { seed ->
                val radio = safely(COMPLETE_MS) { model.radioTracks(seed) } ?: return@future SessionResult(SessionError.ERROR_IO)
                engine?.continueWithRadio(seed.id, radio, QueueContext(null, seed.title))
            }
            AutoCommands.ADD_TO_QUEUE -> mediaId?.let { tracksOf(it) }?.let { engine?.addToQueue(it) }
            AutoCommands.PLAY_NEXT -> mediaId?.let { tracksOf(it) }?.let { engine?.playNext(it) }
            AutoCommands.LIKE_ITEM -> mediaId?.let(::likeable)?.let(model::toggleFavorite)
            AutoCommands.SHUFFLE_ITEM -> {
                val id = mediaId?.let(MediaIds::decode) as? AutoId.Collection ?: return@future SessionResult(SessionError.ERROR_BAD_VALUE)
                val tracks = quickTracks(id.id)?.takeIf { it.isNotEmpty() } ?: return@future SessionResult(SessionError.ERROR_IO)
                engine?.presetShuffle(true)
                engine?.play(tracks, tracks.indices.random(), QueueContext(id.id, contextTitle(id.id)))
            }
            else -> return@future SessionResult(SessionError.ERROR_NOT_SUPPORTED)
        }
        SessionResult(SessionResult.RESULT_SUCCESS)
    }

    private fun currentTrack(): Music? = engine?.state?.value?.track?.takeUnless { it.isLocalTrack }

    private fun likeable(mediaId: String): Music? = when (val id = MediaIds.decode(mediaId)) {
        is AutoId.Track -> music[id.trackId]
        is AutoId.SearchTrack -> music[id.trackId]
        is AutoId.Collection -> musicFor(id.id)
        is AutoId.Artist -> musicFor(id.id, MusicKind.Artist)
        else -> null
    }

    /** The playing screen's buttons for the car's controllers, following likes, shuffle and repeat. */
    fun watchButtons(onChange: (liked: Boolean?, shuffle: Boolean, repeat: Int, radio: Boolean) -> Unit): Job = scope.launch {
        // Only a car shows them: the model is not read for a service started by the phone alone.
        fr.spotifeur.playback.CarMode.active.first { it }
        val engine = QueueEngine.current.first { it != null } ?: return@launch
        kotlinx.coroutines.flow.combine(engine.state, model.favorites) { state, favorites ->
            val track = state.track
            val liked = track?.takeIf { it.source != MusicSource.Local }?.let { it.id in favorites }
            Quad(liked, state.shuffle, state.repeat, track != null && SpotifyAccount.signedIn)
        }.collect { onChange(it.liked, it.shuffle, it.repeat, it.radio) }
    }

    private data class Quad(val liked: Boolean?, val shuffle: Boolean, val repeat: Int, val radio: Boolean)

    // Words ------------------------------------------------------------------------------------------

    private fun labels(): Labels {
        val r = app.resources
        val showSource = SettingsStore.get(app).settings.value.autoShowSource
        return Labels(
            home = r.getString(R.string.auto_tab_home), library = r.getString(R.string.auto_tab_library),
            playlists = r.getString(R.string.auto_tab_playlists), downloads = r.getString(R.string.auto_tab_downloads),
            liked = r.getString(R.string.auto_liked), pinned = r.getString(R.string.auto_pinned), recent = r.getString(R.string.auto_recent),
            spotify = r.getString(R.string.auto_group_spotify), multiService = r.getString(R.string.auto_group_multi),
            youTube = r.getString(R.string.auto_group_youtube), albums = r.getString(R.string.auto_albums),
            artists = r.getString(R.string.auto_artists), deviceFiles = r.getString(R.string.auto_device_files),
            collections = r.getString(R.string.auto_collections), tracks = r.getString(R.string.auto_tracks),
            play = r.getString(R.string.auto_play), shuffle = r.getString(R.string.auto_shuffle),
            popular = r.getString(R.string.auto_popular), releases = r.getString(R.string.auto_releases),
            songs = r.getString(R.string.auto_search_songs), searchArtists = r.getString(R.string.auto_search_artists),
            searchAlbums = r.getString(R.string.auto_search_albums), searchPlaylists = r.getString(R.string.auto_search_playlists),
            source = if (!showSource) null else { music -> sourceLabel(music) },
            count = { count -> if (count == 1) r.getString(R.string.auto_track_one) else r.getString(R.string.auto_track_count, count) },
        )
    }

    private fun sourceLabel(music: Music): String? = if (music.kind != MusicKind.Track) null else app.getString(when (music.source) {
        MusicSource.Local -> R.string.auto_source_phone
        MusicSource.YouTubeMusic -> R.string.auto_source_youtube
        MusicSource.Spotify -> if (fr.spotifeur.BuildConfig.FDROID || !SpotifyAccount.signedIn) R.string.auto_source_youtube else R.string.auto_source_spotify
    })

    private fun kind(id: AutoId): String = id::class.simpleName.orEmpty()

    private companion object {
        const val MAX_KNOWN = 2_000
        const val MAX_SEARCHES = 20
        const val ACCOUNT_WAIT_MS = 2_000L
        const val LIBRARY_WAIT_MS = 1_500L
        /** Nodes the network alone knows answer within this, or fail. */
        const val NETWORK_MS = 5_000L
        const val SEARCH_MS = 5_000L
        const val SEARCH_TTL_MS = 10 * 60_000L
        const val COMPLETE_MS = 60_000L
        const val RADIO_WAIT_MS = 15_000L
        const val NOTIFY_DEBOUNCE_MS = 300L
        const val REQUEST_SIGN_IN = 41
        const val WARM_COVERS = 24

        fun <K, V> lru(limit: Int): MutableMap<K, V> = object : LinkedHashMap<K, V>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > limit
        }
    }
}
