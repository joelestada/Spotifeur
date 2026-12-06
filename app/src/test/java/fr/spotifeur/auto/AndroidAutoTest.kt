package fr.spotifeur.auto

import fr.spotifeur.data.Music
import fr.spotifeur.data.MusicKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaIdsTest {
    @Test fun everyIdSurvivesEncoding() {
        val ids = listOf(
            AutoId.Root, AutoId.RecentRoot, AutoId.Resume, AutoId.Albums, AutoId.Artists, AutoId.Local,
            *AutoTab.entries.map(AutoId::Tab).toTypedArray(),
            AutoId.Artist("spotify:artist:0OdUWJ0sBjDrqHygGUXeCF"),
            AutoId.Collection("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"),
            AutoId.Collection("ytm:playlist:PL a/b?c=d&e"),
            AutoId.PlayAll(Contexts.top("spotify:artist:x")),
            AutoId.Shuffle(Contexts.LOCAL),
            AutoId.Track("spotify:album:4aawyAB9vmqN3uQ7FjRGTy", 12, "spotify:track:6rqhFgbbKwnb9MLmUQDhG6"),
            AutoId.Track(Contexts.DOWNLOADS, 0, "local:track:content://media/external/audio/media/42"),
            AutoId.SearchTrack("Daft Punk: one more time", "ytm:track:FGBhQbmPwH8"),
        )
        ids.forEach { id ->
            val encoded = MediaIds.encode(id)
            assertTrue(encoded, encoded.startsWith("aa:"))
            assertEquals(encoded, id, MediaIds.decode(encoded))
        }
        assertEquals(ids.size, ids.map(MediaIds::encode).toSet().size)
    }

    @Test fun componentsNeverAddSeparators() {
        val encoded = MediaIds.encode(AutoId.Track("a:b:c", 3, "d:e"))
        assertEquals(5, encoded.split(':').size)
    }

    @Test fun foreignOrBrokenIdsAreRefused() {
        listOf("", "root", "spotify:track:x", "aa", "aa:tab:radio", "aa:t:x:-1:y", "aa:t:x:one:y", "aa:col:", "aa:col:a:b", "aa:root:x")
            .forEach { assertNull(it, MediaIds.decode(it)) }
    }
}

class BrowseTreeTest {
    private val labels = Labels(
        home = "Home", library = "Library", playlists = "Playlists", downloads = "Downloads", liked = "Liked", pinned = "Pinned",
        recent = "Recent", spotify = "Spotify", multiService = "Multi", youTube = "YouTube Music", albums = "Albums", artists = "Artists",
        deviceFiles = "Files", collections = "Collections", tracks = "Tracks", play = "Play", shuffle = "Shuffle", popular = "Popular",
        releases = "Releases", songs = "Songs", searchArtists = "Artists", searchAlbums = "Albums", searchPlaylists = "Playlists",
    )
    private fun playlist(n: Int, prefix: String = "spotify:playlist:") = Music("$prefix$n", "Playlist $n", "", MusicKind.Playlist)
    private fun track(n: Int) = Music("spotify:track:$n", "Track $n", "Artist", MusicKind.Track, durationMs = 180_000, album = "Album")

    @Test fun theRootHasFourTabsAndMergesThemWhenTheCarAllowsFewer() {
        assertEquals(listOf(AutoTab.Home, AutoTab.Library, AutoTab.Playlists, AutoTab.Downloads), BrowseTree.tabs(4))
        assertEquals(listOf(AutoTab.Home, AutoTab.Library, AutoTab.Playlists, AutoTab.Downloads), BrowseTree.tabs(8))
        assertEquals(listOf(AutoTab.Home, AutoTab.Library, AutoTab.Playlists), BrowseTree.tabs(3))
        assertEquals(listOf(AutoTab.Home, AutoTab.Library), BrowseTree.tabs(2))
        val root = BrowseTree.root(4, labels)
        assertTrue(root.all { !it.playable && it.icon != null })
        val merged = BrowseTree.library(LibraryData(), labels, BrowseTree.tabs(2)).map { it.id }
        assertTrue(MediaIds.encode(AutoId.Tab(AutoTab.Playlists)) in merged)
        assertTrue(MediaIds.encode(AutoId.Tab(AutoTab.Downloads)) in merged)
        assertFalse(MediaIds.encode(AutoId.Tab(AutoTab.Playlists)) in BrowseTree.library(LibraryData(), labels, BrowseTree.tabs(4)).map { it.id })
    }

    @Test fun playlistGroupsComeInOrderEachInOneRunAndEmptyOnesAreLeftOut() {
        val data = LibraryData(spotifyPlaylists = (1..3).map { playlist(it) }, youTubePlaylists = (1..2).map { playlist(it, "ytm:playlist:") })
        val nodes = BrowseTree.playlists(data, labels)
        assertEquals("Liked", nodes.first().title)
        val groups = nodes.mapNotNull { it.group }
        assertEquals(listOf("Spotify", "YouTube Music"), groups.distinct())
        assertGroupsAreConsecutive(nodes)
        assertFalse("Multi" in groups)
    }

    @Test fun gridsAndListsAreCut() {
        val data = LibraryData(albums = (1..250).map { Music("spotify:album:$it", "A$it", "", MusicKind.Album) })
        assertEquals(BrowseTree.MAX_GRID, BrowseTree.albums(data).size)
        val tracks = (1..800).map(::track)
        val nodes = BrowseTree.tracks("spotify:playlist:big", tracks, LibraryData(), labels)
        assertEquals(BrowseTree.MAX_TRACKS + 2, nodes.size)
        assertEquals(MediaIds.encode(AutoId.PlayAll("spotify:playlist:big")), nodes[0].id)
        assertEquals(MediaIds.encode(AutoId.Shuffle("spotify:playlist:big")), nodes[1].id)
        // A track plays its playlist from where it stands.
        assertEquals(AutoId.Track("spotify:playlist:big", 7, "spotify:track:8"), MediaIds.decode(nodes[9].id))
    }

    @Test fun tracksCarryWhatTheCarShows() {
        val node = BrowseTree.track(track(1), "ctx", 0, LibraryData(downloadedIds = setOf("spotify:track:1")), labels, null)
        assertTrue(node.playable)
        assertEquals(NodeType.Track, node.type)
        assertEquals("Artist", node.subtitle)
        assertEquals(180_000L, node.durationMs)
        assertEquals("Album", node.album)
        assertTrue(node.downloaded)
        val withSource = BrowseTree.track(track(1), "ctx", 0, LibraryData(), labels.copy(source = { "Spotify" }), null)
        assertEquals("Artist · Spotify", withSource.subtitle)
    }

    @Test fun homeStartsWithLikedThenPinsThenRecentWithoutRepeats() {
        val pinned = playlist(1)
        val data = LibraryData(pins = listOf(pinned), recentContexts = listOf(pinned, playlist(2)), recentTracks = listOf(track(1), track(1), track(2)))
        val nodes = BrowseTree.home(data, labels)
        assertEquals("Liked", nodes.first().title)
        assertEquals(listOf("Pinned", "Recent"), nodes.mapNotNull { it.group }.distinct())
        assertGroupsAreConsecutive(nodes)
        assertEquals(nodes.size, nodes.map { it.id }.toSet().size)
        assertEquals(1, nodes.count { it.id == MediaIds.encode(AutoId.Collection(pinned.id)) })
    }

    @Test fun artistPagesListPopularTracksThenReleasesInAGrid() {
        val releases = (1..3).map { Music("spotify:album:$it", "Album $it", "", MusicKind.Album) }
        val nodes = BrowseTree.artistPage("spotify:artist:a", (1..5).map(::track), releases, LibraryData(), labels)
        assertEquals(MediaIds.encode(AutoId.PlayAll(Contexts.top("spotify:artist:a"))), nodes.first().id)
        assertGroupsAreConsecutive(nodes)
        assertEquals(listOf("Popular", "Releases"), nodes.mapNotNull { it.group }.distinct())
        assertTrue(nodes.filter { it.group == "Releases" }.all { it.single == Style.Grid })
        assertTrue(nodes.filter { it.group == "Popular" }.all { it.single == Style.List })
    }

    @Test fun searchGroupsSongsArtistsAlbumsAndPlaylists() {
        val results = (1..15).map(::track) + Music("spotify:artist:a", "A", "", MusicKind.Artist) +
            Music("spotify:album:b", "B", "", MusicKind.Album) + playlist(1)
        val nodes = BrowseTree.search("q", results, LibraryData(), labels)
        assertEquals(BrowseTree.MAX_SEARCH_SONGS, nodes.count { it.group == "Songs" })
        assertEquals(listOf("Songs", "Artists", "Albums", "Playlists"), nodes.mapNotNull { it.group }.distinct())
        assertGroupsAreConsecutive(nodes)
        assertEquals(AutoId.SearchTrack("q", "spotify:track:1"), MediaIds.decode(nodes.first().id))
    }

    @Test fun downloadsWorkFromWhatTheDeviceHas() {
        val data = LibraryData(downloadedCollections = listOf(playlist(1)), downloadedTracks = listOf(track(9)), downloadedIds = setOf("spotify:playlist:1", "spotify:track:9"))
        val nodes = BrowseTree.downloads(data, labels)
        assertEquals(listOf("Collections", "Tracks"), nodes.mapNotNull { it.group })
        assertTrue(nodes.all { it.downloaded })
    }

    private fun assertGroupsAreConsecutive(nodes: List<BrowseNode>) {
        val runs = nodes.mapNotNull { it.group }.fold(mutableListOf<String>()) { runs, group -> if (runs.lastOrNull() != group) runs += group; runs }
        assertEquals("each group title comes in one run: $runs", runs.distinct(), runs)
    }
}

class ArtworkPolicyTest {
    @Test fun onlyTheCatalogueImageHostsAreServed() {
        listOf(
            "https://i.scdn.co/image/ab67616d0000b273aaaa", "https://mosaic.scdn.co/640/abc", "https://image-cdn-ak.spotifycdn.com/image/x",
            "https://i.ytimg.com/vi/abc/hqdefault.jpg", "https://lh3.googleusercontent.com/x=w120-h120", "https://yt3.ggpht.com/x",
        ).forEach { assertTrue(it, ArtworkPolicy.allowed(it)) }
        listOf(
            "http://i.scdn.co/image/x", "https://evil.example/i.scdn.co", "https://i.scdn.co.evil.example/x", "https://user@i.scdn.co/x",
            "https://i.scdn.co:8443/x", "https://evil.image-cdn-ak.spotifycdn.com/x", "https://evilytimg.com/x", "file:///data/data/x", "ftp://i.scdn.co/x",
        ).forEach { assertFalse(it, ArtworkPolicy.allowed(it)) }
    }

    @Test fun addressesBecomeSourcesAndNothingElse() {
        assertEquals(ArtworkSource.Album(42), ArtworkPolicy.source("content://media/external/audio/albumart/42"))
        assertEquals(ArtworkSource.Cover("0b2f-77aa.jpg"), ArtworkPolicy.source("file:/data/user/0/fr.spotifeur/files/playlist-covers/0b2f-77aa.jpg"))
        assertNull(ArtworkPolicy.source("file:/data/user/0/fr.spotifeur/files/../shared_prefs/x.jpg"))
        assertNull(ArtworkPolicy.source("file:/sdcard/Download/x.jpg"))
        assertNull(ArtworkPolicy.source("content://com.other.app/x"))
        assertNull(ArtworkPolicy.source("spotifeur_local_art://song/3"))
        assertNull(ArtworkPolicy.request(listOf("web"), "https://evil.example/x.jpg"))
        assertNull(ArtworkPolicy.request(listOf("cover", "../x.jpg"), null))
        assertNull(ArtworkPolicy.request(listOf("res", "anything"), null))
        assertNull(ArtworkPolicy.request(listOf("album", "1", "2"), null))
        assertEquals(ArtworkSource.Resource("liked"), ArtworkPolicy.request(listOf("res", "liked"), null))
        assertEquals(ArtworkSource.Web("https://i.scdn.co/image/x"), ArtworkPolicy.request(listOf("web"), "https://i.scdn.co/image/x"))
    }

    @Test fun picturesAreSquareWithoutVideoBars() {
        // A 480 × 360 thumbnail of a 16:9 video: 45 dark rows above and below.
        val rows = ArtworkPolicy.contentRows(360) { it < 45 || it >= 315 }
        assertEquals(45..314, rows)
        assertEquals(Triple(105, 45, 270), ArtworkPolicy.square(480, rows))
        // A picture that is dark all over keeps at least half of its rows.
        assertTrue(ArtworkPolicy.contentRows(400) { true }.count() >= 200)
        assertEquals(Triple(0, 0, 300), ArtworkPolicy.square(300, 0..299))
    }

    @Test fun sizesFollowTheCarWithinLimits() {
        assertEquals(512, ArtworkPolicy.size(null))
        assertEquals(512, ArtworkPolicy.size(128))
        assertEquals(800, ArtworkPolicy.size(800))
        assertEquals(1024, ArtworkPolicy.size(4096))
        assertEquals("https://lh3.googleusercontent.com/x=w800-h800-l90-rj", ArtworkPolicy.sized("https://lh3.googleusercontent.com/x=w120-h120-l90-rj", 800))
        assertTrue(ArtworkPolicy.cacheName(ArtworkSource.Album(1), 512) != ArtworkPolicy.cacheName(ArtworkSource.Album(1), 1024))
    }
}

class VoiceQueryTest {
    @Test fun anEmptyRequestResumes() {
        assertEquals(VoicePlan.Resume, VoiceQuery.plan("", null, null, null, null, null))
        assertEquals(VoicePlan.Resume, VoiceQuery.plan(null, "vnd.android.cursor.item/*", null, null, null, null))
    }

    @Test fun theFocusDecides() {
        assertEquals(VoicePlan.Artist("Daft Punk"), VoiceQuery.plan("daft punk", VoiceQuery.FOCUS_ARTIST, "Daft Punk", null, null, null))
        assertEquals(VoicePlan.Album("Discovery", "Daft Punk"), VoiceQuery.plan("discovery", VoiceQuery.FOCUS_ALBUM, "Daft Punk", "Discovery", null, null))
        assertEquals(VoicePlan.Song("Aerodynamic", null), VoiceQuery.plan("aerodynamic", VoiceQuery.FOCUS_AUDIO, null, null, "Aerodynamic", null))
        assertEquals(VoicePlan.Playlist("Road trip"), VoiceQuery.plan("my road trip playlist", VoiceQuery.FOCUS_PLAYLIST, null, null, null, "Road trip"))
        assertEquals(VoicePlan.Anything("something calm"), VoiceQuery.plan("something calm", null, null, null, null, null))
    }

    @Test fun spokenNamesFindTheUsersOwn() {
        val playlists = listOf("Café du matin", "Road Trip 2024", "Running")
        assertEquals("Café du matin", VoiceQuery.best("cafe du matin", playlists) { it })
        assertEquals("Road Trip 2024", VoiceQuery.best("road trip", playlists) { it })
        assertNull(VoiceQuery.best("jazz", playlists) { it })
        assertEquals("cafe du matin", VoiceQuery.normalize("  Café-du MATIN! "))
    }
}
