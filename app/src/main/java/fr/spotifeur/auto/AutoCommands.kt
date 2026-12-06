package fr.spotifeur.auto

import android.content.Context
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import fr.spotifeur.R

/**
 * The custom commands of the session: the buttons of Android Auto's playing screen, and the browse
 * actions on tracks and collections. Media3 turns both into Android Auto's custom actions.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object AutoCommands {
    const val LIKE = "fr.spotifeur.auto.LIKE"
    const val SHUFFLE = "fr.spotifeur.auto.SHUFFLE"
    const val REPEAT = "fr.spotifeur.auto.REPEAT"
    const val RADIO = "fr.spotifeur.auto.RADIO"
    const val ADD_TO_QUEUE = "fr.spotifeur.auto.ADD_TO_QUEUE"
    const val PLAY_NEXT = "fr.spotifeur.auto.PLAY_NEXT"
    const val LIKE_ITEM = "fr.spotifeur.auto.LIKE_ITEM"
    const val SHUFFLE_ITEM = "fr.spotifeur.auto.SHUFFLE_ITEM"

    /** Browse actions of a track, most useful first: a controller may show fewer. */
    val TRACK_ACTIONS = listOf(ADD_TO_QUEUE, PLAY_NEXT, LIKE_ITEM)
    val COLLECTION_ACTIONS = listOf(SHUFFLE_ITEM)

    fun sessionCommands(base: SessionCommands): SessionCommands = base.buildUpon().apply {
        listOf(LIKE, SHUFFLE, REPEAT, RADIO, ADD_TO_QUEUE, PLAY_NEXT, LIKE_ITEM, SHUFFLE_ITEM).forEach { add(SessionCommand(it, Bundle.EMPTY)) }
    }.build()

    /** The browse actions, given once to the session; items name those they support. */
    fun itemButtons(context: Context): List<CommandButton> = listOf(
        button(context, ADD_TO_QUEUE, CommandButton.ICON_QUEUE_ADD, R.drawable.ic_auto_queue_add, R.string.auto_add_to_queue),
        button(context, PLAY_NEXT, CommandButton.ICON_QUEUE_NEXT, R.drawable.ic_auto_queue_next, R.string.auto_play_next),
        button(context, LIKE_ITEM, CommandButton.ICON_HEART_UNFILLED, R.drawable.ic_auto_heart_outline, R.string.auto_like),
        button(context, SHUFFLE_ITEM, CommandButton.ICON_SHUFFLE_ON, R.drawable.ic_auto_shuffle, R.string.auto_shuffle),
    )

    /** The playing screen's buttons for the current state: like, shuffle, repeat, radio. */
    fun playingButtons(context: Context, liked: Boolean?, shuffle: Boolean, repeat: Int, radio: Boolean): List<CommandButton> = buildList {
        if (liked != null) add(
            if (liked) button(context, LIKE, CommandButton.ICON_HEART_FILLED, R.drawable.ic_auto_heart, R.string.auto_unlike)
            else button(context, LIKE, CommandButton.ICON_HEART_UNFILLED, R.drawable.ic_auto_heart_outline, R.string.auto_like))
        add(if (shuffle) button(context, SHUFFLE, CommandButton.ICON_SHUFFLE_ON, R.drawable.ic_auto_shuffle, R.string.auto_shuffle_on)
            else button(context, SHUFFLE, CommandButton.ICON_SHUFFLE_OFF, R.drawable.ic_auto_shuffle, R.string.auto_shuffle_off))
        add(when (repeat) {
            Player.REPEAT_MODE_ALL -> button(context, REPEAT, CommandButton.ICON_REPEAT_ALL, R.drawable.ic_auto_repeat, R.string.auto_repeat_all)
            Player.REPEAT_MODE_ONE -> button(context, REPEAT, CommandButton.ICON_REPEAT_ONE, R.drawable.ic_auto_repeat_one, R.string.auto_repeat_one)
            else -> button(context, REPEAT, CommandButton.ICON_REPEAT_OFF, R.drawable.ic_auto_repeat, R.string.auto_repeat_off)
        })
        if (radio) add(button(context, RADIO, CommandButton.ICON_RADIO, R.drawable.ic_auto_radio, R.string.auto_radio))
    }

    private fun button(context: Context, action: String, icon: Int, drawable: Int, label: Int): CommandButton =
        CommandButton.Builder(icon)
            .setSessionCommand(SessionCommand(action, Bundle.EMPTY))
            .setDisplayName(context.getString(label))
            .setCustomIconResId(drawable)
            .setIconUri(ArtworkUris.drawable(context, drawable))
            .build()
}
