package com.zmusic.app.player

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.zmusic.app.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MusicPlayerController private constructor(private val context: Context) {

    private val scope = CoroutineScope(Dispatchers.Main + Job())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private val _currentSong = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _currentSong.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _playbackPosition = MutableStateFlow(0L)
    val playbackPosition: StateFlow<Long> = _playbackPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _currentQueue = MutableStateFlow<List<Song>>(emptyList())
    val currentQueue: StateFlow<List<Song>> = _currentQueue.asStateFlow()

    private val _isShuffleEnabled = MutableStateFlow(false)
    val isShuffleEnabled: StateFlow<Boolean> = _isShuffleEnabled.asStateFlow()

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _sleepTimerMillis = MutableStateFlow<Long?>(null)
    val sleepTimerMillis: StateFlow<Long?> = _sleepTimerMillis.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _playbackPitch = MutableStateFlow(1.0f)
    val playbackPitch: StateFlow<Float> = _playbackPitch.asStateFlow()

    fun setPlaybackSpeedAndPitch(speed: Float, pitch: Float) {
        _playbackSpeed.value = speed
        _playbackPitch.value = pitch
        mediaController?.playbackParameters = androidx.media3.common.PlaybackParameters(speed, pitch)
    }

    fun setNormalMode() = setPlaybackSpeedAndPitch(1.0f, 1.0f)
    fun setSlowedReverbMode() = setPlaybackSpeedAndPitch(0.85f, 0.85f)
    fun setNightcoreMode() = setPlaybackSpeedAndPitch(1.15f, 1.15f)

    private var songMap = mutableMapOf<String, Song>()
    private var progressUpdateJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var pendingPlayQueue: Pair<List<Song>, Int>? = null
    private var isConnecting = false

    /** Callback invoked when queue has <= 3 remaining songs so continuous vibe songs are auto-fetched */
    var onAutoRefillNeeded: ((Song, List<Song>) -> Unit)? = null

    init {
        initializeController()
    }

    private fun initializeController() {
        if (isConnecting) return
        isConnecting = true
        try {
            val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
            val future = MediaController.Builder(context, sessionToken).buildAsync()
            controllerFuture = future
            future.addListener({
                isConnecting = false
                try {
                    mediaController = future.get()
                    setupPlayerListener()
                    pendingPlayQueue?.let { (songs, index) ->
                        pendingPlayQueue = null
                        playQueue(songs, index)
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }, MoreExecutors.directExecutor())
        } catch (t: Throwable) {
            isConnecting = false
            t.printStackTrace()
        }
    }

    private fun setupPlayerListener() {
        val controller = mediaController ?: return
        controller.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _isPlaying.value = isPlaying
                if (isPlaying) {
                    startProgressTracker()
                } else {
                    stopProgressTracker()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                mediaItem?.mediaId?.let { idStr ->
                    songMap[idStr]?.let { song ->
                        _currentSong.value = song
                        val index = _currentQueue.value.indexOfFirst { it.id.toString() == idStr }
                        if (index != -1) {
                            AudioCacheManager.preCacheNextSongs(context, _currentQueue.value, index)
                            // AUTO-REFILL: If remaining queue has <= 3 songs, auto-fetch matching vibe tracks!
                            val remaining = _currentQueue.value.size - (index + 1)
                            if (remaining <= 3) {
                                onAutoRefillNeeded?.invoke(song, _currentQueue.value)
                            }
                        }
                    }
                }
                _duration.value = controller.duration.coerceAtLeast(0L)
            }

            private var lastFailedVideoId: String? = null

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        _isBuffering.value = true
                    }
                    Player.STATE_READY -> {
                        _isBuffering.value = false
                        lastFailedVideoId = null
                        _duration.value = controller.duration.coerceAtLeast(0L)
                    }
                    Player.STATE_ENDED -> {
                        _isBuffering.value = false
                    }
                    Player.STATE_IDLE -> {
                        _isBuffering.value = false
                    }
                }
            }

            override fun onIsLoadingChanged(isLoading: Boolean) {
                if (controller.playbackState == Player.STATE_BUFFERING) {
                    _isBuffering.value = true
                } else if (controller.playbackState == Player.STATE_READY) {
                    _isBuffering.value = false
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                _isBuffering.value = false
                android.util.Log.e("MusicPlayerController", "Playback error: ${error.message}", error)

                val current = _currentSong.value
                val vid = current?.videoId
                // If this online song failed and hasn't been retried yet with secondary IOS/backend stream:
                if (current != null && !vid.isNullOrBlank() && lastFailedVideoId != vid) {
                    lastFailedVideoId = vid
                    com.zmusic.app.data.provider.DirectStreamResolver.invalidate(vid)
                    _isBuffering.value = true
                    val currentUri = controller.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
                    val alternateUri = if (currentUri.contains("fallback=1")) {
                        android.net.Uri.parse(com.zmusic.app.data.api.ZMusicApiService.backendStreamUrl(vid))
                    } else {
                        android.net.Uri.parse("${com.zmusic.app.data.provider.DirectStreamResolver.virtualUri(vid)}?fallback=1")
                    }

                    android.util.Log.d("MusicPlayerController", "Retrying song with alternate stream: $alternateUri")
                    val retryItem = buildMediaItem(current, overrideUri = alternateUri)

                    val currentIndex = controller.currentMediaItemIndex
                    if (currentIndex in 0 until controller.mediaItemCount) {
                        controller.replaceMediaItem(currentIndex, retryItem)
                    } else {
                        controller.setMediaItem(retryItem)
                    }
                    controller.prepare()
                    controller.play()
                    return
                }

                // If retry also failed: DO NOT SKIP! Stop and notify user cleanly
                _isPlaying.value = false
                _isBuffering.value = false
                lastFailedVideoId = null
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    android.widget.Toast.makeText(
                        context,
                        "Unable to stream '${current?.title ?: "song"}'. Please check connection.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        })
    }

    private fun startProgressTracker() {
        progressUpdateJob?.cancel()
        progressUpdateJob = scope.launch {
            while (_isPlaying.value) {
                mediaController?.let { controller ->
                    _playbackPosition.value = controller.currentPosition.coerceAtLeast(0L)
                    _duration.value = controller.duration.coerceAtLeast(0L)
                }
                delay(500)
            }
        }
    }

    private fun stopProgressTracker() {
        progressUpdateJob?.cancel()
    }

    private fun buildMediaItem(song: Song, overrideUri: Uri? = null): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(song.title)
            .setArtist(song.artist)
            .setAlbumTitle(song.album)
            .setArtworkUri(song.artworkUri?.let { Uri.parse(it) })
            .build()

        val vid = song.videoId
        val playbackUri = overrideUri ?: if (song.sourceType == com.zmusic.app.data.model.SourceType.ONLINE || !vid.isNullOrBlank()) {
            if (!vid.isNullOrBlank()) {
                Uri.parse(com.zmusic.app.data.provider.DirectStreamResolver.virtualUri(vid))
            } else {
                Uri.parse(song.streamUri ?: song.contentUri)
            }
        } else {
            Uri.parse(song.contentUri)
        }

        val builder = MediaItem.Builder()
            .setMediaId(song.id.toString())
            .setUri(playbackUri)
            .setMediaMetadata(metadata)

        if (!vid.isNullOrBlank()) {
            builder.setCustomCacheKey(com.zmusic.app.data.provider.DirectStreamResolver.cacheKey(vid))
        }
        return builder.build()
    }

    fun playQueue(songs: List<Song>, startIndex: Int = 0) {
        if (songs.isEmpty()) return
        val controller = mediaController
        if (controller == null || !controller.isConnected) {
            pendingPlayQueue = songs to startIndex
            _currentSong.value = songs.getOrNull(startIndex) ?: songs.first()
            _isBuffering.value = true
            initializeController()
            return
        }

        val targetSong = songs.getOrNull(startIndex) ?: songs.first()
        val isTargetOnline = targetSong.sourceType == com.zmusic.app.data.model.SourceType.ONLINE || !targetSong.videoId.isNullOrBlank()

        // If playing an online song, strictly ensure ONLY online songs are in queue!
        // Local tracks are never mixed into an online queue!
        val sanitizedSongs = if (isTargetOnline) {
            val onlineOnly = songs.filter { it.sourceType == com.zmusic.app.data.model.SourceType.ONLINE || !it.videoId.isNullOrBlank() }
            if (onlineOnly.isNotEmpty()) onlineOnly else listOf(targetSong)
        } else {
            songs
        }

        val actualIndex = sanitizedSongs.indexOfFirst { it.id == targetSong.id }.coerceAtLeast(0)

        _currentQueue.value = sanitizedSongs
        songMap.clear()
        sanitizedSongs.forEach { songMap[it.id.toString()] = it }

        val mediaItems = sanitizedSongs.map { buildMediaItem(it) }

        controller.setMediaItems(mediaItems, actualIndex, 0L)
        controller.prepare()
        controller.play()

        _currentSong.value = sanitizedSongs.getOrNull(actualIndex)
        _isBuffering.value = true
        AudioCacheManager.preCacheNextSongs(context, sanitizedSongs, actualIndex)
    }

    fun updateQueuePreservingCurrent(newSongs: List<Song>) {
        val controller = mediaController ?: return
        val current = _currentSong.value ?: return
        if (newSongs.isEmpty()) return

        val currentIndexInNew = newSongs.indexOfFirst { it.id == current.id || (!it.videoId.isNullOrBlank() && it.videoId == current.videoId) }
        val reordered = if (currentIndexInNew >= 0) {
            newSongs
        } else {
            listOf(current) + newSongs
        }

        _currentQueue.value = reordered
        reordered.forEach { songMap[it.id.toString()] = it }

        val currentPlayingIndex = reordered.indexOfFirst { it.id == current.id || (!it.videoId.isNullOrBlank() && it.videoId == current.videoId) }.coerceAtLeast(0)

        val mediaItems = reordered.map { buildMediaItem(it) }

        val currentPosition = controller.currentPosition
        val isPlaying = controller.isPlaying
        controller.setMediaItems(mediaItems, currentPlayingIndex, currentPosition)
        if (isPlaying) {
            controller.play()
        }
        AudioCacheManager.preCacheNextSongs(context, reordered, currentPlayingIndex)
    }

    /**
     * Appends new songs to the end of the active ExoPlayer queue seamlessly
     * without interrupting or restarting currently playing audio.
     */
    fun appendSongsToQueue(newSongs: List<Song>) {
        val controller = mediaController ?: return
        if (newSongs.isEmpty()) return

        val existingVideoIds = _currentQueue.value.mapNotNull { it.videoId }.toSet()
        val existingNumericIds = _currentQueue.value.map { it.id }.toSet()

        val uniqueSongs = newSongs.filter { song ->
            val vid = song.videoId
            if (!vid.isNullOrBlank()) {
                !existingVideoIds.contains(vid)
            } else {
                !existingNumericIds.contains(song.id)
            }
        }
        if (uniqueSongs.isEmpty()) return

        uniqueSongs.forEach { songMap[it.id.toString()] = it }
        val updatedQueue = _currentQueue.value + uniqueSongs
        _currentQueue.value = updatedQueue

        val newMediaItems = uniqueSongs.map { buildMediaItem(it) }

        controller.addMediaItems(newMediaItems)
        val currentIndex = controller.currentMediaItemIndex
        AudioCacheManager.preCacheNextSongs(context, updatedQueue, currentIndex)
    }

    fun togglePlayPause() {
        val controller = mediaController ?: return
        if (controller.isPlaying) {
            controller.pause()
            _isBuffering.value = false
        } else {
            if (controller.playbackState == Player.STATE_BUFFERING) {
                _isBuffering.value = true
            }
            controller.play()
        }
    }

    fun skipToNext() {
        mediaController?.seekToNextMediaItem()
    }

    fun skipToPrevious() {
        mediaController?.seekToPreviousMediaItem()
    }

    fun seekTo(positionMs: Long) {
        mediaController?.seekTo(positionMs)
        _playbackPosition.value = positionMs
    }

    fun toggleShuffle() {
        val controller = mediaController ?: return
        val newShuffle = !controller.shuffleModeEnabled
        controller.shuffleModeEnabled = newShuffle
        _isShuffleEnabled.value = newShuffle
    }

    fun toggleRepeat() {
        val controller = mediaController ?: return
        val nextMode = when (controller.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        controller.repeatMode = nextMode
        _repeatMode.value = nextMode
    }

    fun setSleepTimer(minutes: Int) {
        sleepTimerJob?.cancel()
        if (minutes <= 0) {
            _sleepTimerMillis.value = null
            return
        }
        val durationMillis = minutes * 60 * 1000L
        val startTime = System.currentTimeMillis()

        sleepTimerJob = scope.launch {
            while (true) {
                val elapsed = System.currentTimeMillis() - startTime
                val remaining = durationMillis - elapsed
                if (remaining <= 0) {
                    _sleepTimerMillis.value = null
                    mediaController?.pause()
                    break
                } else {
                    _sleepTimerMillis.value = remaining
                    delay(1000)
                }
            }
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: MusicPlayerController? = null

        fun getInstance(context: Context): MusicPlayerController {
            return INSTANCE ?: synchronized(this) {
                val instance = MusicPlayerController(context.applicationContext)
                INSTANCE = instance
                instance
            }
        }
    }
}
