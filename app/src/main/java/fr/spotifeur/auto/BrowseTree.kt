package fr.spotifeur.auto

import fr.spotifeur.data.Music
import fr.spotifeur.data.MusicKind

/** How Android Auto draws an item, or the children of a browsable item. */
enum class Style { List, Grid, CategoryList, CategoryGrid }

/** What a node is, for its media type. */
enum class NodeType { Track, Album, Artist, Playlist, Folder, Action }

/**
 * One item of the browse tree, without Android types: [AutoItems] turns it into a MediaItem. [image] is
 * the cover's original address, [icon] a drawable of the app; [group] titles a run of consecutive items.
 */
data class BrowseNode(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val playable: Boolean,
    val type: NodeType,
    val image: String? = null,
    val icon: String? = null,
    val group: String? = null,
    val browsableChildren: Style? = null,
    val playableChildren: Style? = null,
    val single: Style? = null,
    val durationMs: Long? = null,
    val album: String? = null,
    val downloaded: Boolean = false,
    /** The track or collection the node stands for, for browse actions and likes. */
    val music: Music? = null,
)

/** The words of the tree, read from the resources in the car's language. */
data class Labels(
    val home: String, val library: String, val playlists: String, val downloads: String,
    val liked: String, val pinned: String, val recent: String,
    val spotify: String, val multiService: String, val youTube: String,
    val albums: String, val artists: String, val deviceFiles: String,
    val collections: String, val tracks: String,
    val play: String, val shuffle: String, val popular: String, val releases: String,
    val songs: String, val searchArtists: String, val searchAlbums: String, val searchPlaylists: String,
    /** Appended to a track's artist when the source is shown, or null. */
    val source: ((Music) -> String?)? = null,
    /** "12 tracks", in the car's language. */
    val count: (Int) -> String = { it.toString() },
)

/** What the tree is built from: a snapshot of the shared model, read on the main thread. */
data class LibraryData(
    val likedCount: Int = 0,
    val spotifyPlaylists: List<Music> = emptyList(),
    val localPlaylists: List<Music> = emptyList(),
    val youTubePlaylists: List<Music> = emptyList(),
    val albums: List<Music> = emptyList(),
    val artists: List<Music> = emptyList(),
    val pins: List<Music> = emptyList(),
    val recentContexts: List<Music> = emptyList(),
    val recentTracks: List<Music> = emptyList(),
    val downloadedCollections: List<Music> = emptyList(),
    val downloadedTracks: List<Music> = emptyList(),
    val downloadedIds: Set<String> = emptySet(),
    val deviceFiles: List<Music> = emptyList(),
)

/**
 * The browse tree of Android Auto. Pure functions of the library: the service gathers the data, this
 * decides the shape, the styles and the limits (Android Auto does not page, so long lists are cut; the
 * "Play" and "Shuffle" entries still play the whole context).
 */
object BrowseTree {
    const val MAX_GRID = 100
    const val MAX_TRACKS = 500
    const val MAX_RECENT = 20
    const val MAX_SEARCH_SONGS = 10
    const val MAX_SEARCH_OTHERS = 12
    const val DEFAULT_ROOT_LIMIT = 4
    const val LIKED_ID = "spotify:collection:tracks"

    const val ICON_HOME = "ic_auto_home"
    const val ICON_LIBRARY = "ic_auto_library"
    const val ICON_PLAYLISTS = "ic_auto_playlists"
    const val ICON_DOWNLOADS = "ic_auto_downloads"
    const val ICON_PLAY = "ic_auto_play"
    const val ICON_SHUFFLE = "ic_auto_shuffle"
    const val ICON_LIKED = "ic_auto_heart"
    const val ICON_ALBUM = "ic_auto_album"
    const val ICON_ARTIST = "ic_auto_artist"
    const val ICON_PHONE = "ic_auto_phone"

    /**
     * The tabs that fit [limit]. With fewer than four, the downloads move into the library, then the
     * playlists. A limit below two keeps the library alone, with everything in it.
     */
    fun tabs(limit: Int): List<AutoTab> = when {
        limit >= 4 -> listOf(AutoTab.Home, AutoTab.Library, AutoTab.Playlists, AutoTab.Downloads)
        limit == 3 -> listOf(AutoTab.Home, AutoTab.Library, AutoTab.Playlists)
        limit == 2 -> listOf(AutoTab.Home, AutoTab.Library)
        else -> listOf(AutoTab.Library)
    }

    fun root(limit: Int, labels: Labels): List<BrowseNode> = tabs(limit).map { tab -> tab(tab, labels) }

    fun tab(tab: AutoTab, labels: Labels): BrowseNode = when (tab) {
        AutoTab.Home -> BrowseNode(MediaIds.encode(AutoId.Tab(tab)), labels.home, playable = false, type = NodeType.Folder,
            icon = ICON_HOME, browsableChildren = Style.Grid, playableChildren = Style.Grid)
        AutoTab.Library -> BrowseNode(MediaIds.encode(AutoId.Tab(tab)), labels.library, playable = false, type = NodeType.Folder,
            icon = ICON_LIBRARY, browsableChildren = Style.CategoryList, playableChildren = Style.List)
        AutoTab.Playlists -> BrowseNode(MediaIds.encode(AutoId.Tab(tab)), labels.playlists, playable = false, type = NodeType.Folder,
            icon = ICON_PLAYLISTS, browsableChildren = Style.Grid, playableChildren = Style.List)
        AutoTab.Downloads -> BrowseNode(MediaIds.encode(AutoId.Tab(tab)), labels.downloads, playable = false, type = NodeType.Folder,
            icon = ICON_DOWNLOADS, browsableChildren = Style.Grid, playableChildren = Style.List)
    }

    private fun liked(labels: Labels, data: LibraryData, group: String? = null) = BrowseNode(
        MediaIds.encode(AutoId.Collection(LIKED_ID)), labels.liked, subtitle = countLabel(data.likedCount, labels),
        playable = false, type = NodeType.Playlist, icon = ICON_LIKED, group = group, playableChildren = Style.List,
        music = Music(LIKED_ID, labels.liked, "", MusicKind.Playlist))

    /** Liked songs first, then what the user pinned and what was played lately. */
    fun home(data: LibraryData, labels: Labels): List<BrowseNode> {
        val pins = data.pins.take(MAX_GRID).map { item(it, data, labels, labels.pinned, Contexts.PINS, data.pins) }
        val contexts = data.recentContexts.filter { context -> data.pins.none { it.id == context.id } }
        val recentIds = HashSet<String>()
        val recent = (contexts.map { it to true } + data.recentTracks.map { it to false })
            .filter { recentIds.add(it.first.id) }.take(MAX_RECENT)
        val tracks = data.recentTracks.distinctBy(Music::id)
        val recentNodes = recent.map { (music, isContext) ->
            if (isContext) item(music, data, labels, labels.recent, Contexts.RECENT, tracks)
            else track(music, Contexts.RECENT, tracks.indexOfFirst { it.id == music.id }, data, labels, labels.recent)
        }
        return listOf(liked(labels, data)) + pins + recentNodes
    }

    /** Liked songs, then the Spotify, multi-service and YouTube Music playlists; empty groups are left out. */
    fun playlists(data: LibraryData, labels: Labels): List<BrowseNode> =
        listOf(liked(labels, data)) +
            data.spotifyPlaylists.take(MAX_GRID).map { collection(it, data, labels.spotify) } +
            data.localPlaylists.take(MAX_GRID).map { collection(it, data, labels.multiService) } +
            data.youTubePlaylists.take(MAX_GRID).map { collection(it, data, labels.youTube) }

    /** Categories; with fewer tabs, the playlists and downloads come here too. */
    fun library(data: LibraryData, labels: Labels, tabs: List<AutoTab>): List<BrowseNode> = buildList {
        add(liked(labels, data))
        add(BrowseNode(MediaIds.encode(AutoId.Albums), labels.albums, subtitle = data.albums.size.takeIf { it > 0 }?.toString(), playable = false,
            type = NodeType.Folder, icon = ICON_ALBUM, browsableChildren = Style.Grid))
        add(BrowseNode(MediaIds.encode(AutoId.Artists), labels.artists, subtitle = data.artists.size.takeIf { it > 0 }?.toString(), playable = false,
            type = NodeType.Folder, icon = ICON_ARTIST, browsableChildren = Style.Grid))
        if (data.deviceFiles.isNotEmpty()) add(BrowseNode(MediaIds.encode(AutoId.Local), labels.deviceFiles,
            subtitle = countLabel(data.deviceFiles.size, labels), playable = false, type = NodeType.Folder, icon = ICON_PHONE,
            playableChildren = Style.List))
        if (AutoTab.Playlists !in tabs) add(tab(AutoTab.Playlists, labels))
        if (AutoTab.Downloads !in tabs) add(tab(AutoTab.Downloads, labels))
        if (AutoTab.Home !in tabs) add(tab(AutoTab.Home, labels))
    }

    fun albums(data: LibraryData): List<BrowseNode> = data.albums.take(MAX_GRID).map { collection(it, data, null) }

    fun artists(data: LibraryData): List<BrowseNode> = data.artists.take(MAX_GRID).map(::artist)

    /** Downloaded collections in a grid, then the downloaded tracks that belong to none of them in a list. */
    fun downloads(data: LibraryData, labels: Labels): List<BrowseNode> =
        data.downloadedCollections.take(MAX_GRID).map { collection(it, data, labels.collections) } +
            data.downloadedTracks.take(MAX_TRACKS).mapIndexed { index, track -> track(track, Contexts.DOWNLOADS, index, data, labels, labels.tracks) }

    /** "Play" and "Shuffle", then the tracks of the context. */
    fun tracks(context: String, tracks: List<Music>, data: LibraryData, labels: Labels): List<BrowseNode> {
        if (tracks.isEmpty()) return emptyList()
        val subtitle = countLabel(tracks.size, labels)
        return listOf(
            BrowseNode(MediaIds.encode(AutoId.PlayAll(context)), labels.play, subtitle = subtitle, playable = true,
                type = NodeType.Action, icon = ICON_PLAY, single = Style.List),
            BrowseNode(MediaIds.encode(AutoId.Shuffle(context)), labels.shuffle, subtitle = subtitle, playable = true,
                type = NodeType.Action, icon = ICON_SHUFFLE, single = Style.List),
        ) + tracks.take(MAX_TRACKS).mapIndexed { index, track -> track(track, context, index, data, labels, null) }
    }

    /** "Popular" (a list, with "Play" first) and "Releases" (a grid). */
    fun artistPage(artistId: String, top: List<Music>, releases: List<Music>, data: LibraryData, labels: Labels): List<BrowseNode> {
        val context = Contexts.top(artistId)
        val popular = if (top.isEmpty()) emptyList() else listOf(
            BrowseNode(MediaIds.encode(AutoId.PlayAll(context)), labels.play, subtitle = countLabel(top.size, labels), playable = true,
                type = NodeType.Action, icon = ICON_PLAY, group = labels.popular, single = Style.List),
        ) + top.take(MAX_TRACKS).mapIndexed { index, track ->
            track(track, context, index, data, labels, labels.popular).copy(single = Style.List)
        }
        return popular + releases.take(MAX_GRID).map { collection(it, data, labels.releases).copy(single = Style.Grid) }
    }

    /** Songs in a list, then artists, albums and playlists in grids. */
    fun search(query: String, results: List<Music>, data: LibraryData, labels: Labels): List<BrowseNode> {
        val songs = results.filter { it.kind == MusicKind.Track }.distinctBy(Music::id).take(MAX_SEARCH_SONGS).map { song ->
            BrowseNode(MediaIds.encode(AutoId.SearchTrack(query, song.id)), song.title, subtitle = subtitle(song, labels),
                playable = true, type = NodeType.Track, image = song.imageUrl, group = labels.songs, single = Style.List,
                durationMs = song.durationMs.takeIf { it > 0 }?.toLong(), album = song.album.ifEmpty { null },
                downloaded = song.id in data.downloadedIds, music = song)
        }
        fun others(kind: MusicKind, group: String) = results.filter { it.kind == kind }.distinctBy(Music::id).take(MAX_SEARCH_OTHERS)
            .map { if (kind == MusicKind.Artist) artist(it).copy(group = group, single = Style.Grid) else collection(it, data, group).copy(single = Style.Grid) }
        return songs + others(MusicKind.Artist, labels.searchArtists) + others(MusicKind.Album, labels.searchAlbums) +
            others(MusicKind.Playlist, labels.searchPlaylists)
    }

    /** A library item as a node: an artist page, a collection, or a track of [context]. */
    private fun item(music: Music, data: LibraryData, labels: Labels, group: String, context: String, tracks: List<Music>): BrowseNode =
        when (music.kind) {
            MusicKind.Artist -> artist(music).copy(group = group)
            MusicKind.Track -> track(music, context, tracks.indexOfFirst { it.id == music.id }.coerceAtLeast(0), data, labels, group)
            else -> collection(music, data, group)
        }

    fun collection(music: Music, data: LibraryData, group: String?): BrowseNode = BrowseNode(
        MediaIds.encode(AutoId.Collection(music.id)), music.title, subtitle = music.subtitle.ifEmpty { null }, playable = false,
        type = if (music.kind == MusicKind.Album) NodeType.Album else NodeType.Playlist, image = music.imageUrl, group = group,
        playableChildren = Style.List, downloaded = music.id in data.downloadedIds, music = music)

    fun artist(music: Music): BrowseNode = BrowseNode(
        MediaIds.encode(AutoId.Artist(music.id)), music.title, subtitle = null, playable = false, type = NodeType.Artist,
        image = music.imageUrl, browsableChildren = Style.Grid, playableChildren = Style.List, music = music)

    fun track(music: Music, context: String, index: Int, data: LibraryData, labels: Labels, group: String?): BrowseNode = BrowseNode(
        MediaIds.encode(AutoId.Track(context, index.coerceAtLeast(0), music.id)), music.title, subtitle = subtitle(music, labels),
        playable = true, type = NodeType.Track, image = music.imageUrl, group = group,
        durationMs = music.durationMs.takeIf { it > 0 }?.toLong(), album = music.album.ifEmpty { null },
        downloaded = music.id in data.downloadedIds, music = music)

    private fun subtitle(music: Music, labels: Labels): String? {
        val source = labels.source?.invoke(music)
        return listOfNotNull(music.subtitle.ifEmpty { null }, source).joinToString(" · ").ifEmpty { null }
    }

    private fun countLabel(count: Int, labels: Labels): String? = count.takeIf { it > 0 }?.let(labels.count)
}
