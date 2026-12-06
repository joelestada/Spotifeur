package fr.spotifeur.playback

import android.content.Context
import fr.spotifeur.data.Music
import fr.spotifeur.data.decodePins
import fr.spotifeur.data.encodePins
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** The queue as it was last heard: what playback resumption and Android Auto reopen. */
data class QueueSnapshot(
    val tracks: List<Music>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeat: Int,
    val contextId: String?,
    val contextTitle: String,
) {
    val track: Music? get() = tracks.getOrNull(index)
}

internal fun encodeSnapshot(snapshot: QueueSnapshot): String = JSONObject()
    .put("version", 1)
    .put("tracks", encodePins(snapshot.tracks))
    .put("index", snapshot.index)
    .put("positionMs", snapshot.positionMs)
    .put("shuffle", snapshot.shuffle)
    .put("repeat", snapshot.repeat)
    .put("contextId", snapshot.contextId ?: JSONObject.NULL)
    .put("contextTitle", snapshot.contextTitle)
    .toString()

internal fun decodeSnapshot(text: String?): QueueSnapshot? {
    if (text.isNullOrBlank()) return null
    return try {
        val json = JSONObject(text)
        if (json.optInt("version") != 1) return null
        val tracks = decodePins(json.getString("tracks"))
        val index = json.getInt("index")
        if (index !in tracks.indices) return null
        QueueSnapshot(tracks, index, json.optLong("positionMs").coerceAtLeast(0), json.optBoolean("shuffle"),
            json.optInt("repeat").coerceIn(0, 2), if (json.isNull("contextId")) null else json.optString("contextId"),
            json.optString("contextTitle"))
    } catch (_: JSONException) { null }
}

/** One file, written off the main thread; the latest snapshot wins. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class QueueSnapshotStore(context: Context) {
    private val file = File(context.applicationContext.noBackupFilesDir, "queue-snapshot.json")
    private val scope = CoroutineScope(SupervisorJob() + writer)

    fun save(snapshot: QueueSnapshot) {
        scope.launch { write(encodeSnapshot(snapshot)) }
    }

    fun clear() { scope.launch { file.delete() } }

    /** Reads the file on the calling thread: call it off the main thread. */
    fun load(): QueueSnapshot? = try { decodeSnapshot(file.takeIf(File::isFile)?.readText()) } catch (_: IOException) { null }

    private fun write(text: String) {
        val temporary = File(file.parentFile, file.name + ".tmp")
        try {
            temporary.writeText(text)
            if (!temporary.renameTo(file)) { file.delete(); temporary.renameTo(file) }
        } catch (_: IOException) { temporary.delete() }
    }

    private companion object {
        /** A single writer for the file, whatever the number of stores. */
        val writer = Dispatchers.IO.limitedParallelism(1)
    }
}
