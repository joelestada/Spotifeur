package fr.spotifeur.auto

import android.content.Context
import fr.spotifeur.data.Music
import fr.spotifeur.data.decodePins
import fr.spotifeur.data.encodePins

/**
 * The collections recently played from Android Auto, newest first: the "Recently played" row of its
 * home tab. The listening history keeps tracks only; this keeps what they were played from.
 */
internal class RecentContexts(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("android_auto", Context.MODE_PRIVATE)
    private var cached: List<Music>? = null

    fun items(): List<Music> = cached ?: decodePins(preferences.getString(KEY, null)).also { cached = it }

    fun record(item: Music) {
        if (item.title.isBlank()) return
        val entry = item.copy(tracks = emptyList(), mediaUri = null, note = "")
        val next = (listOf(entry) + items().filterNot { it.id == item.id }).take(LIMIT)
        cached = next
        preferences.edit().putString(KEY, encodePins(next)).apply()
    }

    private companion object {
        const val KEY = "recent_contexts"
        const val LIMIT = 20
    }
}
