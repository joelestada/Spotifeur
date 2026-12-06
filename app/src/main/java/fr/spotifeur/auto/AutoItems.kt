package fr.spotifeur.auto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaConstants
import fr.spotifeur.R

/** Turns the nodes of [BrowseTree] into media items, as Android Auto reads them. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AutoItems(private val context: Context) {
    private val icons = mapOf(
        BrowseTree.ICON_HOME to R.drawable.ic_auto_home,
        BrowseTree.ICON_LIBRARY to R.drawable.ic_auto_library,
        BrowseTree.ICON_PLAYLISTS to R.drawable.ic_auto_playlists,
        BrowseTree.ICON_DOWNLOADS to R.drawable.ic_auto_downloads,
        BrowseTree.ICON_PLAY to R.drawable.ic_auto_play,
        BrowseTree.ICON_SHUFFLE to R.drawable.ic_auto_shuffle,
        BrowseTree.ICON_LIKED to R.drawable.ic_auto_heart,
        BrowseTree.ICON_ALBUM to R.drawable.ic_auto_album,
        BrowseTree.ICON_ARTIST to R.drawable.ic_auto_artist,
        BrowseTree.ICON_PHONE to R.drawable.ic_auto_phone,
    )

    /**
     * [artSize] is the size the car asked for; [maxActions] how many browse actions it shows
     * (0 when it has none).
     */
    fun item(node: BrowseNode, artSize: Int?, maxActions: Int): MediaItem {
        val extras = Bundle()
        node.group?.let { extras.putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
        node.browsableChildren?.let { extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, style(it)) }
        node.playableChildren?.let { extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, style(it)) }
        node.single?.let { extras.putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM, style(it)) }
        if (node.downloaded) extras.putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
        val metadata = MediaMetadata.Builder()
            .setTitle(node.title)
            .apply {
                if (node.type == NodeType.Track) setArtist(node.subtitle).setAlbumTitle(node.album)
                else setDisplayTitle(node.title).setSubtitle(node.subtitle)
            }
            .setDurationMs(node.durationMs)
            .setArtworkUri(artwork(node, artSize))
            .setIsBrowsable(!node.playable)
            .setIsPlayable(node.playable)
            .setMediaType(mediaType(node.type))
            .setSupportedCommands(actions(node, maxActions))
            .setExtras(extras)
            .build()
        return MediaItem.Builder().setMediaId(node.id).setMediaMetadata(metadata).build()
    }

    /** A browsable item that is not a node of a list: the root, or what onGetItem names. */
    fun folder(id: String, title: String, browsable: Style = Style.Grid, playable: Style = Style.List): MediaItem =
        item(BrowseNode(id, title, playable = false, type = NodeType.Folder, browsableChildren = browsable, playableChildren = playable), null, 0)

    /** The hints given with the root: grids for collections, lists for tracks, search available. */
    fun rootHints(): Bundle = Bundle().apply {
        putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
        putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
        putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
    }

    private fun artwork(node: BrowseNode, artSize: Int?): Uri? {
        // The liked songs card is a picture of its own; other icons are the app's drawables.
        if (node.icon == BrowseTree.ICON_LIKED && node.type != NodeType.Folder) return ArtworkUris.resource("liked", ArtworkPolicy.size(artSize))
        node.icon?.let(icons::get)?.let { return ArtworkUris.drawable(context, it) }
        return ArtworkUris.of(node.image, ArtworkPolicy.size(artSize))
    }

    private fun actions(node: BrowseNode, max: Int): List<String> {
        if (max <= 0) return emptyList()
        val actions = when {
            node.type == NodeType.Track -> AutoCommands.TRACK_ACTIONS
            node.type == NodeType.Album || node.type == NodeType.Playlist -> AutoCommands.COLLECTION_ACTIONS
            else -> emptyList()
        }
        return actions.take(max)
    }

    private fun style(style: Style): Int = when (style) {
        Style.List -> MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM
        Style.Grid -> MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
        Style.CategoryList -> MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_LIST_ITEM
        Style.CategoryGrid -> MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM
    }

    private fun mediaType(type: NodeType): Int = when (type) {
        NodeType.Track -> MediaMetadata.MEDIA_TYPE_MUSIC
        NodeType.Album -> MediaMetadata.MEDIA_TYPE_ALBUM
        NodeType.Artist -> MediaMetadata.MEDIA_TYPE_ARTIST
        NodeType.Playlist, NodeType.Action -> MediaMetadata.MEDIA_TYPE_PLAYLIST
        NodeType.Folder -> MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
    }
}
