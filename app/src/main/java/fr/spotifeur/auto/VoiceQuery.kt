package fr.spotifeur.auto

import java.text.Normalizer

/** What a voice request asks for, once its focus and fields are read. */
sealed interface VoicePlan {
    /** "Play music": the last queue, or the liked songs shuffled. */
    data object Resume : VoicePlan
    data class Playlist(val name: String) : VoicePlan
    data class Artist(val name: String) : VoicePlan
    data class Album(val name: String, val artist: String?) : VoicePlan
    data class Song(val title: String, val artist: String?) : VoicePlan
    data class Anything(val query: String) : VoicePlan
}

/**
 * Reads voice requests (playFromSearch). Spotifeur is installed outside the store, so whether the
 * assistant routes a request here at all is up to it; when one arrives, these rules apply.
 */
object VoiceQuery {
    const val FOCUS_ARTIST = "vnd.android.cursor.item/artist"
    const val FOCUS_ALBUM = "vnd.android.cursor.item/album"
    const val FOCUS_AUDIO = "vnd.android.cursor.item/audio"
    const val FOCUS_PLAYLIST = "vnd.android.cursor.item/playlist"

    fun plan(query: String?, focus: String?, artist: String?, album: String?, title: String?, playlist: String?): VoicePlan {
        val spoken = query?.trim().orEmpty()
        fun pick(field: String?) = field?.trim()?.takeIf(String::isNotEmpty)
        return when {
            spoken.isEmpty() && listOf(artist, album, title, playlist).all { pick(it) == null } -> VoicePlan.Resume
            focus == FOCUS_PLAYLIST -> VoicePlan.Playlist(pick(playlist) ?: spoken)
            focus == FOCUS_ARTIST -> VoicePlan.Artist(pick(artist) ?: spoken)
            focus == FOCUS_ALBUM -> VoicePlan.Album(pick(album) ?: spoken, pick(artist))
            focus == FOCUS_AUDIO -> VoicePlan.Song(pick(title) ?: spoken, pick(artist))
            spoken.isEmpty() -> VoicePlan.Anything(listOfNotNull(pick(title), pick(album), pick(playlist), pick(artist)).joinToString(" "))
            else -> VoicePlan.Anything(spoken)
        }
    }

    /** Lower case, without accents or punctuation, single spaces. */
    fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /**
     * The candidate whose name best matches what was said: the same name first, then a name that
     * contains it (or is contained in it), then most words in common. Null when nothing is close.
     */
    fun <T> best(spoken: String, candidates: List<T>, name: (T) -> String): T? {
        val wanted = normalize(spoken)
        if (wanted.isEmpty()) return null
        candidates.firstOrNull { normalize(name(it)) == wanted }?.let { return it }
        candidates.firstOrNull { val n = normalize(name(it)); n.length >= 3 && wanted.length >= 3 && (n.contains(wanted) || wanted.contains(n)) }?.let { return it }
        val words = wanted.split(' ').toSet()
        return candidates.map { it to normalize(name(it)).split(' ').toSet() }
            .map { (item, theirs) -> item to (words intersect theirs).size.toDouble() / maxOf(words.size, theirs.size) }
            .filter { it.second >= 0.6 }.maxByOrNull { it.second }?.first
    }
}
