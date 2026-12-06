package fr.spotifeur.auto

import java.net.URLDecoder
import java.net.URLEncoder

/** The four tabs Android Auto shows at the root. */
enum class AutoTab(val key: String) { Home("home"), Library("library"), Playlists("playlists"), Downloads("downloads") }

/**
 * What a media ID of the browse tree names. A [context] is what a track plays within: a collection ID
 * (a playlist, an album, the liked songs), or one of the [Contexts] of the tree.
 */
sealed interface AutoId {
    data object Root : AutoId
    /** The root Android Auto asks for its suggestions: the last queue. */
    data object RecentRoot : AutoId
    /** The last queue, played where it stopped. */
    data object Resume : AutoId
    data class Tab(val tab: AutoTab) : AutoId
    data object Albums : AutoId
    data object Artists : AutoId
    data object Local : AutoId
    data class Artist(val id: String) : AutoId
    /** A playlist, an album or the liked songs: browsable, its tracks listed. */
    data class Collection(val id: String) : AutoId
    /** Plays the whole context from its first track. */
    data class PlayAll(val context: String) : AutoId
    /** Plays the whole context shuffled. */
    data class Shuffle(val context: String) : AutoId
    /** A track at [index] of its [context]: playing it plays the context from there. */
    data class Track(val context: String, val index: Int, val trackId: String) : AutoId
    /** A track found by a search: it plays, then a radio follows. */
    data class SearchTrack(val query: String, val trackId: String) : AutoId
}

/** Contexts that are not a collection of the library. */
object Contexts {
    const val LOCAL = "@local"
    const val DOWNLOADS = "@downloads"
    const val RECENT = "@recent"
    const val PINS = "@pins"
    private const val TOP = "@top:"
    fun top(artistId: String) = TOP + artistId
    fun artistOfTop(context: String): String? = context.takeIf { it.startsWith(TOP) }?.removePrefix(TOP)
}

/**
 * Media IDs of the browse tree: stable, unique within their parent, every free component URL-encoded,
 * and nothing personal beyond the IDs of the catalogue and a search typed in the car.
 *
 *     aa:root   aa:recent   aa:resume   aa:tab:<home|library|playlists|downloads>   aa:albums   aa:artists   aa:local
 *     aa:artist:<id>   aa:col:<id>   aa:playall:<context>   aa:shuffle:<context>
 *     aa:t:<context>:<index>:<trackId>   aa:search:<query>:<trackId>
 */
object MediaIds {
    private const val PREFIX = "aa"

    fun encode(id: AutoId): String = when (id) {
        AutoId.Root -> "$PREFIX:root"
        AutoId.RecentRoot -> "$PREFIX:recent"
        AutoId.Resume -> "$PREFIX:resume"
        is AutoId.Tab -> "$PREFIX:tab:${id.tab.key}"
        AutoId.Albums -> "$PREFIX:albums"
        AutoId.Artists -> "$PREFIX:artists"
        AutoId.Local -> "$PREFIX:local"
        is AutoId.Artist -> "$PREFIX:artist:${part(id.id)}"
        is AutoId.Collection -> "$PREFIX:col:${part(id.id)}"
        is AutoId.PlayAll -> "$PREFIX:playall:${part(id.context)}"
        is AutoId.Shuffle -> "$PREFIX:shuffle:${part(id.context)}"
        is AutoId.Track -> "$PREFIX:t:${part(id.context)}:${id.index}:${part(id.trackId)}"
        is AutoId.SearchTrack -> "$PREFIX:search:${part(id.query)}:${part(id.trackId)}"
    }

    fun decode(mediaId: String): AutoId? {
        val parts = mediaId.split(':')
        if (parts.firstOrNull() != PREFIX || parts.size < 2) return null
        return try {
            when (parts[1]) {
                "root" -> AutoId.Root.takeIf { parts.size == 2 }
                "recent" -> AutoId.RecentRoot.takeIf { parts.size == 2 }
                "resume" -> AutoId.Resume.takeIf { parts.size == 2 }
                "tab" -> AutoTab.entries.firstOrNull { it.key == parts.getOrNull(2) }?.takeIf { parts.size == 3 }?.let(AutoId::Tab)
                "albums" -> AutoId.Albums.takeIf { parts.size == 2 }
                "artists" -> AutoId.Artists.takeIf { parts.size == 2 }
                "local" -> AutoId.Local.takeIf { parts.size == 2 }
                "artist" -> single(parts)?.let(AutoId::Artist)
                "col" -> single(parts)?.let(AutoId::Collection)
                "playall" -> single(parts)?.let(AutoId::PlayAll)
                "shuffle" -> single(parts)?.let(AutoId::Shuffle)
                "t" -> if (parts.size != 5) null else {
                    val index = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
                    AutoId.Track(text(parts[2]) ?: return null, index, text(parts[4]) ?: return null)
                }
                "search" -> if (parts.size != 4) null else AutoId.SearchTrack(text(parts[2]) ?: return null, text(parts[3]) ?: return null)
                else -> null
            }
        } catch (_: IllegalArgumentException) { null }
    }

    private fun single(parts: List<String>): String? = if (parts.size == 3) text(parts[2]) else null
    private fun part(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun text(part: String): String? = URLDecoder.decode(part, "UTF-8").takeIf(String::isNotEmpty)
}
