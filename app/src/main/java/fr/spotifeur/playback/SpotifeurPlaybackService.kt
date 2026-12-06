package fr.spotifeur.playback

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.cancel
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import fr.spotifeur.BuildConfig
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import fr.spotifeur.MainActivity
import fr.spotifeur.data.preferences.SettingsStore
import fr.spotifeur.data.SpotifyHlsDataSource
import fr.spotifeur.data.SpotifyAccount
import fr.spotifeur.data.skibidisong.Skibidisong

@UnstableApi
class SpotifeurPlaybackService : MediaLibraryService() {
    private var mediaSession: MediaLibrarySession? = null
    private var engine: QueueEngine? = null
    private var library: fr.spotifeur.auto.AutoLibrary? = null
    /** Android Auto controllers, which get the playing screen's buttons and localized errors. */
    private val carControllers = LinkedHashSet<MediaSession.ControllerInfo>()
    private var carButtons: List<androidx.media3.session.CommandButton> = emptyList()
    private var source: SpotifyHlsDataSource.Factory? = null
    private var nativeAudio: NativeAudioProvider? = null
    private var behavior: PlaybackBehavior? = null
    private var preloader: QueuePreloader? = null
    private var recovery: PlaybackRecovery? = null
    private var normalizingSink: NormalizingAudioSink? = null
    private val effectsScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main.immediate + kotlinx.coroutines.SupervisorJob())
    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) android.os.StrictMode.setThreadPolicy(android.os.StrictMode.ThreadPolicy.Builder()
            .detectDiskReads().detectDiskWrites().detectNetwork().penaltyLog().build())
        // A cold start (Android Auto, a media button) comes before any screen: the saved Spotify session
        // decides where Spotify tracks are read from, so it is restored before the queue resolves them.
        effectsScope.launch {
            try { SpotifyAccount.restore(this@SpotifeurPlaybackService)?.let { Skibidisong.refreshAccount(it) } }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) { android.util.Log.w(QueueEngine.AUTO_TAG, "Spotify session not restored: ${failure.javaClass.simpleName}") }
        }
        val audio = if (BuildConfig.NATIVE_RUNTIME) NativeAudioProvider(this).also { nativeAudio = it; currentNativeAudio = it } else null
        val http = SpotifyHlsDataSource.Factory(this, nativeAudio = audio != null).also { source = it }
        // Betamax's audio provider (h9v.b in the supplied APK) explicitly selects L3.
        // Configure the platform CDM before any session is opened; it retains all keys.
        val drm = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID) { uuid ->
                FrameworkMediaDrm.newInstance(uuid).apply { setPropertyString("securityLevel", "L3") }
            }
            .setMultiSession(true).setPlayClearSamplesWithoutKeys(true)
            .build(HttpMediaDrmCallback("https://spclient.wg.spotify.com/widevine-license/v1/audio/license", false, http))
        val renderers = object : DefaultRenderersFactory(this) {
            override fun getCodecAdapterFactory(): androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory {
                val factory = super.getCodecAdapterFactory()
                if (audio != null) return audio.codecFactory
                if (!BuildConfig.DEBUG) return factory
                return androidx.media3.exoplayer.mediacodec.MediaCodecAdapter.Factory { configuration ->
                    val codec = factory.createAdapter(configuration)
                    var count = 0
                    object : androidx.media3.exoplayer.mediacodec.MediaCodecAdapter by codec {
                        override fun queueSecureInputBuffer(index: Int, offset: Int, info: androidx.media3.decoder.CryptoInfo, timeUs: Long, flags: Int) {
                            if (++count % 200 == 1) android.util.Log.i("SpotifeurAudio", "secure mode=${info.mode} ivSize=${info.iv?.size} ivPresent=${info.iv?.any { it.toInt() != 0 }} sub=${info.numSubSamples} clear=${info.numBytesOfClearData?.sum()} encrypted=${info.numBytesOfEncryptedData?.sum()} blocks=${info.encryptedBlocks}/${info.clearBlocks} crypto=${configuration.crypto != null}")
                            codec.queueSecureInputBuffer(index, offset, info, timeUs, flags)
                        }
                    }
                }
            }
            override fun buildAudioSink(context: android.content.Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                NormalizingAudioSink(DefaultAudioSink.Builder(context).setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .apply { if (BuildConfig.BUILD_TYPE == "debug") setAudioProcessors(arrayOf(SignalProbe())) }.build())
                    .also { normalizingSink = it }
        }
        // Playlists have no length and stay out of both caches: the data source keeps those itself.
        val cacheFlags = CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR or CacheDataSource.FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS
        val recentAudio = CacheDataSource.Factory().setCache(AudioCache.cache(this)).setCacheKeyFactory(AudioCache.keys)
            .setUpstreamDataSourceFactory(http).setFlags(cacheFlags)
        // YouTube Music requests have no known length: they use their own chain, keyed by track.
        val youtube = youTubeCacheChain(this)
        val player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(SpotifeurMediaSourceFactory(HlsMediaSource.Factory(
                CacheDataSource.Factory().setCache(DownloadCenter.cache(this)).setCacheKeyFactory(AudioCache.keys)
                    .setUpstreamDataSourceFactory(recentAudio)
                    .setCacheWriteDataSinkFactory(null)
                    .setFlags(cacheFlags)
            ).setLoadErrorHandlingPolicy(ResilientLoadPolicy()).apply {
                if (audio != null) setExtractorFactory(NativeHlsExtractor(audio))
                else { setDrmSessionManagerProvider { drm }; if (BuildConfig.DEBUG) setExtractorFactory(ExtractorProbe()) }
            }, ProgressiveMediaSource.Factory(DefaultDataSource.Factory(this)),
                ProgressiveMediaSource.Factory(youtube.kept).setLoadErrorHandlingPolicy(ResilientLoadPolicy())))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_NETWORK)
            .setLoadControl(RoadLoadControl()).build()
        player.preloadConfiguration = ExoPlayer.PreloadConfiguration(NEXT_TRACK_PRELOAD_US)
        player.addAnalyticsListener(PlaybackDiagnostics)
        preloader = QueuePreloader(this, player, http, recentAudio, effectsScope, audio, youtube.recent).also { it.start() }
        recovery = PlaybackRecovery(this, player, effectsScope, audio).also { it.start() }
        behavior = PlaybackBehavior(this, player).also { it.start() }
        EqualizerRuntime.start(this, effectsScope)
        EqualizerRuntime.setAudioSessionId(player.audioSessionId)
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) = EqualizerRuntime.setAudioSessionId(audioSessionId)
            // The first track's loudness is only known once its manifest is read, hence READY too.
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) = updateNormalization(player)
            override fun onPlaybackStateChanged(playbackState: Int) = updateNormalization(player)
        })
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                // The car shows the next covers at once: they are read ahead.
                if (!CarMode.active.value) return
                val next = player.currentMediaItemIndex + 1
                (next until minOf(next + 2, player.mediaItemCount)).forEach { index ->
                    fr.spotifeur.auto.ArtworkCache.prefetch(this@SpotifeurPlaybackService, player.getMediaItemAt(index).mediaMetadata.artworkUri)
                }
            }
            override fun onPlayerErrorChanged(error: androidx.media3.common.PlaybackException?) = reportErrorToCar(error)
            override fun onPlaybackStateChanged(playbackState: Int) {
                // A stall: playback waits for data in the middle of a track.
                if (CarMode.active.value && playbackState == androidx.media3.common.Player.STATE_BUFFERING && player.playWhenReady && player.currentPosition > 0) {
                    stalls++
                    android.util.Log.i(QueueEngine.AUTO_TAG, "buffer stall #$stalls at ${player.currentPosition} ms")
                }
            }
        })
        effectsScope.launch {
            SettingsStore.get(this@SpotifeurPlaybackService).settings.map { it.audioNormalization }.distinctUntilChanged()
                .collect { updateNormalization(player) }
        }
        engine = QueueEngine(this, player, effectsScope).also { QueueEngine.publish(it) }
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val auto = fr.spotifeur.auto.AutoLibrary(this, effectsScope)
        library = auto
        mediaSession = MediaLibrarySession.Builder(this, player, SessionCallback()).setSessionActivity(intent)
            // Covers come through the artwork provider; at most 1024 pixels are decoded.
            .setBitmapLoader(androidx.media3.session.CacheBitmapLoader(
                androidx.media3.datasource.DataSourceBitmapLoader.Builder(this).setMaximumOutputDimension(1024).build()))
            .setCommandButtonsForMediaItems(fr.spotifeur.auto.AutoCommands.itemButtons(this))
            .build().also(auto::attach)
        auto.watchButtons { liked, shuffle, repeat, radio ->
            carButtons = fr.spotifeur.auto.AutoCommands.playingButtons(this, liked, shuffle, repeat, radio)
            val session = mediaSession ?: return@watchButtons
            carControllers.forEach { session.setMediaButtonPreferences(it, carButtons) }
        }
    }

    private var stalls = 0

    /** Android Auto shows player errors as they are: a short message in the car's language instead. */
    private fun reportErrorToCar(error: androidx.media3.common.PlaybackException?) {
        val session = mediaSession ?: return
        val message = error?.let {
            getString(when {
                !fr.spotifeur.data.NetworkMonitor.online.value -> fr.spotifeur.R.string.auto_error_offline
                it.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    it.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    it.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_TIMEOUT -> fr.spotifeur.R.string.auto_error_network
                else -> fr.spotifeur.R.string.auto_error_track
            })
        }
        carControllers.forEach { controller ->
            session.setPlaybackException(controller, if (error == null || message == null) null
                else androidx.media3.common.PlaybackException(message, error.cause, error.errorCode))
        }
    }

    /** What Android Auto will ask for first is made ready as soon as it connects. */
    private fun warmUpForCar() {
        effectsScope.launch {
            try { SpotifyAccount.restore(this@SpotifeurPlaybackService) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { }
            library?.warmUp()
        }
    }

    /** Who may control playback, and what Android Auto is told about it. */
    private inner class SessionCallback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val car = session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)
            val allowed = controller.packageName == packageName || controller.isTrusted || car ||
                session.isMediaNotificationController(controller) ||
                (BuildConfig.DEBUG && controller.packageName == MEDIA_CONTROLLER_TEST)
            if (!allowed) return MediaSession.ConnectionResult.reject()
            if (car) {
                val first = !CarMode.active.value
                carControllers.add(controller)
                CarMode.connected(controller)
                android.util.Log.i(QueueEngine.AUTO_TAG, "Android Auto connected")
                if (first) warmUpForCar()
            }
            // The queue shuffles itself (see QueueEngine): Media3's own shuffle mode stays off.
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .remove(androidx.media3.common.Player.COMMAND_SET_SHUFFLE_MODE).build())
                .setAvailableSessionCommands(fr.spotifeur.auto.AutoCommands.sessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS))
                .apply { if (car) setMediaButtonPreferences(carButtons) }
                .build()
        }

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (controller in carControllers && carButtons.isNotEmpty()) session.setMediaButtonPreferences(controller, carButtons)
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (carControllers.remove(controller) || session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)) {
                CarMode.disconnected(controller)
                android.util.Log.i(QueueEngine.AUTO_TAG, "Android Auto disconnected")
            }
        }

        private val browse get() = checkNotNull(library)

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?) =
            browse.root(browser, params)

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String) = browse.item(mediaId)

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?) = browse.children(browser, parentId, page, pageSize, params)

        override fun onSubscribe(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, params: LibraryParams?):
            com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.LibraryResult<Void>> {
            browse.subscribed(parentId)
            return super.onSubscribe(session, browser, parentId, params)
        }

        override fun onUnsubscribe(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String):
            com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.LibraryResult<Void>> {
            browse.unsubscribed(parentId)
            return super.onUnsubscribe(session, browser, parentId)
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?) =
            browse.search(browser, query, params)

        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
            page: Int, pageSize: Int, params: LibraryParams?) = browse.searchResult(browser, query, page, pageSize, params)

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<androidx.media3.common.MediaItem>,
            startIndex: Int, startPositionMs: Long): com.google.common.util.concurrent.ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            // Items that already say where their audio is (a controller in this process) play as given.
            if (mediaItems.isNotEmpty() && mediaItems.all { it.localConfiguration != null }) super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            else browse.setMediaItems(mediaItems, startIndex)

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<androidx.media3.common.MediaItem>):
            com.google.common.util.concurrent.ListenableFuture<MutableList<androidx.media3.common.MediaItem>> =
            if (mediaItems.all { it.localConfiguration != null }) super.onAddMediaItems(mediaSession, controller, mediaItems)
            else com.google.common.util.concurrent.Futures.transform(browse.addMediaItems(mediaItems), { it.toMutableList() },
                com.google.common.util.concurrent.MoreExecutors.directExecutor())

        override fun onPlaybackResumption(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean) =
            browse.resumption(isForPlayback)

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
            customCommand: androidx.media3.session.SessionCommand, args: android.os.Bundle) = browse.customCommand(customCommand, args)
    }
    private fun updateNormalization(player: androidx.media3.common.Player) {
        val sink = normalizingSink ?: return
        val enabled = SettingsStore.get(this).settings.value.audioNormalization
        val id = player.currentMediaItem?.mediaId
        val gain = if (!enabled || id == null) null else TrackLoudness.gainDb(this, id)
        val factor = if (gain == null) 1f else TrackLoudness.linear(gain)
        if (factor != sink.factor) android.util.Log.i("SpotifeurAudio", "normalization enabled=$enabled gain=${gain?.let { "%.1f".format(it) }}dB volume=${"%.2f".format(factor)}")
        sink.factor = factor
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = mediaSession
    override fun onTaskRemoved(rootIntent: Intent?) {
        // The car keeps using the service when the phone's screens are closed.
        if (CarMode.active.value) return
        val keepPlaying = SettingsStore.get(this).settings.value.keepPlayingInBackground
        if (!keepPlaying) mediaSession?.player?.pause()
        if (!keepPlaying || mediaSession?.player?.playWhenReady != true) stopSelf()
    }
    override fun onDestroy() {
        carControllers.clear()
        QueueEngine.publish(null)
        engine?.close(); engine = null
        CarMode.reset()
        behavior?.close(); behavior = null
        preloader?.close(); preloader = null
        recovery?.close(); recovery = null
        effectsScope.cancel()
        EqualizerRuntime.setAudioSessionId(0)
        nativeAudio?.cancelPending()
        mediaSession?.run { player.release(); release() }; mediaSession = null
        nativeAudio?.close(); nativeAudio = null
        source?.close(); source = null
        super.onDestroy()
    }

    internal class YouTubeChain(val recent: CacheDataSource.Factory, val kept: CacheDataSource.Factory)

    internal companion object {
        /** Downloads first, then the recent cache, then the network. Nothing is written to downloads while listening. */
        fun youTubeCacheChain(context: android.content.Context): YouTubeChain {
            val recent = CacheDataSource.Factory().setCache(AudioCache.cache(context)).setCacheKeyFactory(AudioCache.keys)
                .setUpstreamDataSourceFactory(YouTubeDataSource.Factory(context)).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            val kept = CacheDataSource.Factory().setCache(DownloadCenter.cache(context)).setCacheKeyFactory(AudioCache.keys)
                .setUpstreamDataSourceFactory(recent).setCacheWriteDataSinkFactory(null).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            return YouTubeChain(recent, kept)
        }
        private const val NEXT_TRACK_PRELOAD_US = 30_000_000L
        /** Google's Media Controller Test app, accepted by debug builds to inspect the session. */
        private const val MEDIA_CONTROLLER_TEST = "com.example.android.mediacontroller"
        /** Instrumented tests only. */
        @Volatile internal var currentNativeAudio: NativeAudioProvider? = null
    }
}
