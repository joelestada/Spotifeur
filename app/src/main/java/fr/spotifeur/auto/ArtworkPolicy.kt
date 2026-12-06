package fr.spotifeur.auto

import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest

/** What the artwork provider may serve. Anything else is refused. */
sealed interface ArtworkSource {
    /** A cache key, unique per source. */
    val key: String
    /** Covers of the user's own files are only given to known readers. */
    val private: Boolean get() = false

    /** A cover on one of the catalogue's image hosts. */
    data class Web(val url: String) : ArtworkSource { override val key get() = "web:$url" }
    /** The album art MediaStore keeps for a device file. */
    data class Album(val albumId: Long) : ArtworkSource {
        override val key get() = "album:$albumId"
        override val private get() = true
    }
    /** A picture the user chose for a multi-service playlist, in the app's own covers folder. */
    data class Cover(val name: String) : ArtworkSource {
        override val key get() = "cover:$name"
        override val private get() = true
    }
    /** One of the app's drawings, such as the liked songs card. */
    data class Resource(val name: String) : ArtworkSource { override val key get() = "res:$name" }
}

/**
 * Rules of the artwork provider, without Android: which addresses become which source, which hosts are
 * allowed, how big the output is and how a picture is framed. The provider applies them.
 */
object ArtworkPolicy {
    const val BROWSE_MIN = 512
    const val NOW_PLAYING = 1024
    val RESOURCES = setOf("liked")
    private const val ALBUM_ART = "content://media/external/audio/albumart/"
    private val coverName = Regex("[A-Za-z0-9-]{1,64}\\.jpg")
    private val googleSize = Regex("=w\\d+-h\\d+")

    /** Whether [url] is an HTTPS address on one of the catalogue's image hosts. */
    fun allowed(url: String): Boolean {
        val uri = try { URI(url) } catch (_: URISyntaxException) { return false }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "i.scdn.co" || host == "mosaic.scdn.co" ||
            (host.startsWith("image-cdn-") && host.endsWith(".spotifycdn.com") && host.count { it == '.' } == 2) ||
            host.endsWith(".ytimg.com") || host.endsWith(".googleusercontent.com") || host.endsWith(".ggpht.com")
    }

    /** The source behind a cover's original address, or null when the car cannot be given it. */
    fun source(image: String?): ArtworkSource? {
        if (image.isNullOrBlank()) return null
        return when {
            image.startsWith("https://", ignoreCase = true) -> image.takeIf(::allowed)?.let(ArtworkSource::Web)
            image.startsWith(ALBUM_ART) -> image.removePrefix(ALBUM_ART).substringBefore('?').toLongOrNull()
                ?.takeIf { it >= 0 }?.let(ArtworkSource::Album)
            image.startsWith("file:") -> {
                val path = try { URI(image).path } catch (_: URISyntaxException) { null } ?: return null
                val name = path.substringAfterLast('/')
                if (path.endsWith("/files/playlist-covers/$name") && coverName.matches(name)) ArtworkSource.Cover(name) else null
            }
            else -> null
        }
    }

    /** The source a provider address names: its path segments and its "u" parameter. */
    fun request(segments: List<String>, url: String?): ArtworkSource? = when (segments.firstOrNull()) {
        "web" -> url?.takeIf { segments.size == 1 && allowed(it) }?.let(ArtworkSource::Web)
        "album" -> segments.getOrNull(1)?.takeIf { segments.size == 2 }?.toLongOrNull()?.takeIf { it >= 0 }?.let(ArtworkSource::Album)
        "cover" -> segments.getOrNull(1)?.takeIf { segments.size == 2 && coverName.matches(it) }?.let(ArtworkSource::Cover)
        "res" -> segments.getOrNull(1)?.takeIf { segments.size == 2 && it in RESOURCES }?.let(ArtworkSource::Resource)
        else -> null
    }

    /** The side of the square output: what the car asks for, at least [BROWSE_MIN], at most [NOW_PLAYING]. */
    fun size(requested: Int?): Int = (requested ?: BROWSE_MIN).coerceIn(BROWSE_MIN, NOW_PLAYING)

    /** Google image addresses carry their size: ask for the one the car needs. */
    fun sized(url: String, size: Int): String =
        if (googleSize.containsMatchIn(url)) googleSize.replaceFirst(url, "=w$size-h$size") else url

    /**
     * The rows that hold the picture: dark bars above and below (YouTube's 4:3 thumbnails of 16:9 videos)
     * are left out, a quarter of the height at most on each side.
     */
    fun contentRows(height: Int, isDark: (Int) -> Boolean): IntRange {
        val limit = height / 4
        var top = 0
        while (top < limit && isDark(top)) top++
        var bottom = height - 1
        while (height - 1 - bottom < limit && bottom > top && isDark(bottom)) bottom--
        return top..bottom
    }

    /** The centred square of a picture of [width] × the rows [rows]: left, top and side. */
    fun square(width: Int, rows: IntRange): Triple<Int, Int, Int> {
        val height = rows.last - rows.first + 1
        val side = minOf(width, height)
        return Triple((width - side) / 2, rows.first + (height - side) / 2, side)
    }

    /** The cache file's name for [source] at [size]. */
    fun cacheName(source: ArtworkSource, size: Int): String {
        val digest = MessageDigest.getInstance("SHA-1").digest("${source.key}@$size".toByteArray())
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".jpg"
    }
}
