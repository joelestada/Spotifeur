package fr.spotifeur.playback

import android.content.ComponentName
import android.content.Context
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import fr.spotifeur.data.Music
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * The player of the phone's screens. The queue itself lives in the playback service ([QueueEngine]) so
 * that it keeps working without any screen, in the car for instance; this class keeps the API the screens
 * use and forwards each command to that engine, in this process and on the main thread. Commands given
 * before the service has published its engine wait for it.
 *
 * Call it from the main thread. [bind] connects to the service at once, as the screens and tests expect;
 * the shared model binds only while a screen is open ([bindService], [unbindService]).
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SpotifyPlayer(context: Context, scope: CoroutineScope, bind: Boolean = true) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mutableState = MutableStateFlow(Playback())
    val state: StateFlow<Playback> = mutableState.asStateFlow()
    private var controller: ListenableFuture<MediaController>? = null
    private val waiting = ArrayDeque<(QueueEngine) -> Unit>()
    private val engine: QueueEngine? get() = QueueEngine.current.value
    private val job: Job

    init {
        if (bind) bindService()
        job = scope.launch {
            QueueEngine.current.collectLatest { engine ->
                if (engine == null) return@collectLatest
                while (waiting.isNotEmpty()) waiting.removeFirst()(engine)
                coroutineScope {
                    launch { engine.state.collect { mutableState.value = it } }
                    // The position moves without player events: the screens read it a few times a second.
                    launch {
                        while (true) {
                            delay(POSITION_TICK_MS)
                            val current = mutableState.value
                            if (!current.playing) continue
                            val position = engine.positionMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                            if (position != current.positionMs) mutableState.value = current.copy(positionMs = position)
                        }
                    }
                }
            }
        }
    }

    /** Connects to the playback service, which then publishes its engine. Several calls connect once. */
    fun bindService() {
        if (controller != null) return
        val future = MediaController.Builder(appContext,
            SessionToken(appContext, ComponentName(appContext, SpotifeurPlaybackService::class.java))).buildAsync()
        controller = future
        future.addListener({
            try { future.get() }
            catch (_: Exception) { if (controller === future) mutableState.value = mutableState.value.copy(buffering = false, error = "The player could not start.") }
        }, ContextCompat.getMainExecutor(appContext))
    }

    /** Lets the service stop once nothing plays and no other controller needs it. */
    fun unbindService() { controller?.let(MediaController::releaseFuture); controller = null }

    private fun command(action: (QueueEngine) -> Unit) {
        val current = engine
        if (current == null) { waiting.addLast(action); bindService(); return }
        action(current)
        // The screens read the state right after a command, as when the player answered directly.
        mutableState.value = current.state.value
    }

    fun play(queue: List<Music>, index: Int = 0, title: String = "") {
        val selected = queue.getOrNull(index) ?: return
        if (!selected.isPlayableTrack()) return
        if (engine == null) mutableState.value = mutableState.value.copy(buffering = true, durationMs = selected.durationMs, error = null)
        command { it.play(queue, index, QueueContext(title = title)) }
    }
    fun addToQueue(tracks: List<Music>) = command { it.addToQueue(tracks) }
    fun playNext(tracks: List<Music>) = command { it.playNext(tracks) }
    internal fun continueWithRadio(seedId: String, tracks: List<Music>) = command { it.continueWithRadio(seedId, tracks) }
    /** The whole context and the position of the current track in it. */
    fun context(): Pair<List<Music>, Int> = engine?.context() ?: (state.value.queue to state.value.index)
    fun toggle() = command { it.toggle() }
    fun next() = command { it.next() }
    fun previous() = command { it.previous() }
    fun previousTrack() = command { it.previousTrack() }
    fun seek(positionMs: Int) = command { it.seek(positionMs) }
    fun shuffle() = command { it.shuffle() }
    fun repeat() = command { it.repeat() }
    fun stop() {
        waiting.clear()
        engine?.let { it.stop(); mutableState.value = it.state.value } ?: run { mutableState.value = Playback(shuffle = state.value.shuffle) }
    }
    fun pause() = command { it.pause() }
    fun setVolume(volume: Float) = command { it.volume = volume }
    fun volume(): Float = engine?.volume ?: 1f
    fun seekToItem(index: Int) = command { it.seekToItem(index) }
    fun insert(index: Int, tracks: List<Music>) = command { it.insert(index, tracks) }
    fun removeAt(index: Int) = command { it.removeAt(index) }
    fun move(from: Int, to: Int) = command { it.move(from, to) }
    fun clearExceptCurrent() = command { it.clearExceptCurrent() }

    override fun close() { job.cancel(); waiting.clear(); unbindService() }

    private companion object {
        const val POSITION_TICK_MS = 300L
    }
}
