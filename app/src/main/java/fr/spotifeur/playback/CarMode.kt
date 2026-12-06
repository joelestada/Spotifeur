package fr.spotifeur.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether an Android Auto controller is connected to the playback session. Network and buffering
 * choices for the road follow it. Updated on the main thread by the playback service.
 */
object CarMode {
    private val controllers = mutableSetOf<Any>()
    private val mutableActive = MutableStateFlow(false)
    val active: StateFlow<Boolean> = mutableActive.asStateFlow()

    internal fun connected(controller: Any) { controllers.add(controller); mutableActive.value = true }
    internal fun disconnected(controller: Any) { controllers.remove(controller); mutableActive.value = controllers.isNotEmpty() }
    internal fun reset() { controllers.clear(); mutableActive.value = false }
}
