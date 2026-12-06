package fr.spotifeur.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import fr.spotifeur.BuildConfig
import fr.spotifeur.data.Music
import fr.spotifeur.data.MusicKind
import fr.spotifeur.data.isLocalTrack

/** Set on the tracks the user queued ("Add to queue", "Play next"). */
internal const val QUEUED = "queued"
/** Where the item's audio is read from, as [mediaItem] chose it. */
internal const val SOURCE = "source"
/** The original address of the cover; the item's artwork URI may point at the artwork provider instead. */
internal const val IMAGE_URL = "imageUrl"

internal fun MediaItem.isQueued(): Boolean = mediaMetadata.extras?.getBoolean(QUEUED) == true
internal fun MediaItem.source(): String? = mediaMetadata.extras?.getString(SOURCE)

internal fun Music.isPlayableTrack(): Boolean = kind == MusicKind.Track &&
    (id.startsWith("spotify:track:") || id.startsWith(fr.spotifeur.data.youtube.YTM_TRACK_PREFIX) || (isLocalTrack && mediaUri != null))

/** The player's item for [track], with the source the current mode wants. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun mediaItem(track: Music, queued: Boolean = false, revision: Int = 0): MediaItem {
    // YouTube Music tracks, and Spotify tracks without a Spotify account or in Skibidisong mode, are read from YouTube Music.
    val youtube = YouTubeUris.of(track, revision)
    val spotify = youtube == null && !track.isLocalTrack
    val image = fr.spotifeur.data.largestSpotifyImage(track.imageUrl)
    return MediaItem.Builder().setMediaId(track.id)
        .setUri(youtube ?: track.mediaUri?.let(Uri::parse) ?: Uri.parse(track.id))
        .apply { if (youtube != null) setCustomCacheKey(YouTubeUris.cacheKey(track.id)) }
        .apply { if (spotify) setMimeType(MimeTypes.APPLICATION_M3U8) }
        .apply { if (!BuildConfig.NATIVE_RUNTIME && spotify) setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID)
            .setLicenseUri("https://spclient.wg.spotify.com/widevine-license/v1/audio/license")
            .setMultiSession(true).setPlayClearContentWithoutKey(true).build()) }
        .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.subtitle)
            .setAlbumTitle(track.album.takeIf(String::isNotEmpty))
            .setDurationMs(track.durationMs.takeIf { it > 0 }?.toLong())
            // Android Auto only reads content addresses: the artwork provider serves the cover, square.
            // The original address stays in the extras for the phone's screens (see musicOf).
            .setArtworkUri(fr.spotifeur.auto.ArtworkUris.of(image) ?: image?.let(Uri::parse))
            .setIsPlayable(true).setIsBrowsable(false).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setExtras(Bundle().apply {
                putInt("duration", track.durationMs); putInt("artwork", track.artwork)
                putString("album", track.album); putString("mediaUri", track.mediaUri); putString("quality", track.quality)
                putString(IMAGE_URL, image)
                if (queued) putBoolean(QUEUED, true)
                putString(SOURCE, when { youtube != null -> "youtube"; spotify -> "spotify"; else -> "file" })
            }).build()).build()
}

/** The track an item plays. The cover keeps its original address, whatever the artwork URI says. */
internal fun musicOf(item: MediaItem): Music {
    val extras = item.mediaMetadata.extras
    val image = if (extras?.containsKey(IMAGE_URL) == true) extras.getString(IMAGE_URL) else item.mediaMetadata.artworkUri?.toString()
    return Music(item.mediaId, item.mediaMetadata.title?.toString().orEmpty(),
        item.mediaMetadata.artist?.toString().orEmpty(), MusicKind.Track, imageUrl = image,
        durationMs = extras?.getInt("duration") ?: 0, artwork = extras?.getInt("artwork") ?: 0,
        album = extras?.getString("album").orEmpty(), mediaUri = extras?.getString("mediaUri"),
        quality = extras?.getString("quality").orEmpty())
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun currentAudioFormat(player: Player): String {
    val group = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected } ?: return ""
    val format = (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) ?: return ""
    return fr.spotifeur.data.audioQualityLabel(format.sampleMimeType, format.sampleRate.takeIf { it > 0 }, format.bitrate.takeIf { it > 0 })
}

internal fun togglePlayback(player: Player) {
    if (player.playerError != null) { player.prepare(); player.play() }
    else if (player.playWhenReady) player.pause() else {
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
    }
}

internal fun playbackErrorMessage(code: Int): String = when (code) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_TIMEOUT -> "The audio connection was interrupted. Check the network, then try again."
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The audio stream could not be provided. Try again in a moment."
    PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
    PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED -> "Playback authorization could not be obtained. Try again."
    PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION -> "Spotify does not allow this track to play in this session."
    PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
    PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
    PlaybackException.ERROR_CODE_DECODING_FAILED -> "The received audio stream cannot be decoded. Try again or pick another track."
    PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> "Audio output could not start. Check the audio device, then try again."
    else -> "This track cannot be played. Try again or pick another track."
}
