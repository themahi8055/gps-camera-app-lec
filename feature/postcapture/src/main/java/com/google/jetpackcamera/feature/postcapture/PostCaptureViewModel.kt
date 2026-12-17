/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.jetpackcamera.feature.postcapture

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Player.COMMAND_CHANGE_MEDIA_ITEMS
import androidx.media3.common.Player.COMMAND_PLAY_PAUSE
import androidx.media3.common.Player.COMMAND_PREPARE
import androidx.media3.common.Player.COMMAND_SET_MEDIA_ITEM
import androidx.media3.exoplayer.ExoPlayer
import com.google.jetpackcamera.data.media.MediaRepository
import com.google.jetpackcamera.model.Media
import com.google.jetpackcamera.model.MediaDescriptor
import com.google.jetpackcamera.ui.controller.SnackBarController
import com.google.jetpackcamera.ui.controller.impl.SnackBarControllerImpl
import com.google.jetpackcamera.ui.uistate.SnackBarUiState
import com.google.jetpackcamera.ui.uistate.SnackbarData
import com.google.jetpackcamera.ui.uistate.postcapture.DeleteButtonUiState
import com.google.jetpackcamera.ui.uistate.postcapture.MediaViewerUiState
import com.google.jetpackcamera.ui.uistate.postcapture.PostCaptureUiState
import com.google.jetpackcamera.ui.uistate.postcapture.ShareButtonUiState
import com.google.jetpackcamera.ui.uistateadapter.postcapture.from
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "PostCaptureViewModel"

@HiltViewModel
class PostCaptureViewModel @Inject constructor(
    private val mediaRepository: MediaRepository,
    @ApplicationContext private val context: Context
) : ViewModel() {

    /**
     * Events that can be emitted from the [PostCaptureViewModel] to the UI.
     */
    sealed class PostCaptureEvent {
        /**
         * Event to request sharing a specific media item.
         *
         * @param media The [MediaDescriptor.Content] of the media to be shared.
         */
        data class ShareMedia(val media: MediaDescriptor.Content) : PostCaptureEvent()
    }

    private val _uiEvents = Channel<PostCaptureEvent>()
    val uiEvents: ReceiveChannel<PostCaptureEvent> = _uiEvents

    private val isDeletingOrDeleted = AtomicBoolean(false)
    private val isSwitchingMedia = AtomicBoolean(false)

    private var player: ExoPlayer? = null

    private val _mediaList = MutableStateFlow<List<MediaDescriptor.Content>>(emptyList())
    private val _selectedIndex = MutableStateFlow(0)

    private val playerState = MutableStateFlow<PlayerState>(PlayerState.Unavailable)
    private val playerListener = object : Player.Listener {
        /**
         * This callback is the single source of truth for
         * what the UI is allowed to do.
         */
        override fun onAvailableCommandsChanged(commands: Player.Commands) {
            super.onAvailableCommandsChanged(commands)
            updatePlayerState(commands)
        }
    }

    /**
     * Bumped when in-place media bytes change (e.g. stamp post-process) so the viewer reloads.
     */
    private val mediaRefreshTick = MutableStateFlow(0L)

    /**
     * Small URI-keyed cache so swiping back to a recently viewed image is instant.
     */
    private val loadedMediaCache =
        object : LinkedHashMap<String, Media>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Media>?): Boolean {
                return size > 6
            }
        }

    /**
     * Gallery pager fills the screen, so decode close to the viewport instead of allocating
     * every photo at full camera resolution.
     */
    private val galleryMaxImageDimension: Int by lazy {
        val metrics = context.resources.displayMetrics
        maxOf(metrics.widthPixels, metrics.heightPixels).coerceIn(720, 2048)
    }

    @Synchronized
    private fun cachedMedia(uri: String): Media? = loadedMediaCache[uri]

    @Synchronized
    private fun putCachedMedia(uri: String, media: Media) {
        if (media is Media.Image || media is Media.Video) {
            loadedMediaCache[uri] = media
        }
    }

    @Synchronized
    private fun clearCachedMedia(uri: String) {
        loadedMediaCache.remove(uri)
    }

    private suspend fun loadMediaForDescriptor(mediaDescriptor: MediaDescriptor): Media {
        val uri = (mediaDescriptor as? MediaDescriptor.Content)?.uri?.toString()
        if (uri != null) {
            cachedMedia(uri)?.let { return it }
        }
        val media = mediaRepository.load(mediaDescriptor, galleryMaxImageDimension)
        if (uri != null && media !is Media.Error && media !is Media.None) {
            putCachedMedia(uri, media)
        }
        return media
    }

    /**
     * This flow maps the latest [MediaRepository.currentMedia] and its loaded [Media] counterpart to a [Pair]
     *
     * - [Pair.first] - [MediaDescriptor]
     * - [Pair.second] - [Media]
     */
    private val loadedMediaFlow: StateFlow<Pair<MediaDescriptor, Media>> =
        combine(mediaRepository.currentMedia, mediaRefreshTick) { mediaDescriptor, _ -> mediaDescriptor }
            .filter { !isDeletingOrDeleted.get() }
            .map { mediaDescriptor -> mediaDescriptor to loadMediaForDescriptor(mediaDescriptor) }
            .flowOn(Dispatchers.IO)
            .distinctUntilChanged()
            .onEach { (descriptor, media) ->
                // Stale results can arrive after a fast pager swipe. Only the selected page may
                // own the player; ignore stale video results so they cannot initialize playback.
                val selectedUri = _mediaList.value.getOrNull(_selectedIndex.value)?.uri
                val loadedUri = (descriptor as? MediaDescriptor.Content)?.uri
                if (selectedUri != null && loadedUri != selectedUri) return@onEach
                when {
                    media is Media.Video -> {
                        if (player == null) {
                            initPlayer()
                        }
                    }
                    player != null -> {
                        releasePlayer()
                    }
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = (MediaDescriptor.None to Media.None)
            )

    val postCaptureUiState: StateFlow<PostCaptureUiState> =
        combine(
            loadedMediaFlow,
            playerState.map { it is PlayerState.Available }.distinctUntilChanged(),
            _mediaList,
            _selectedIndex
        ) { mediaPair, isPlayerAvailable, mediaList, selectedIndex ->
            PostCaptureUiState.Ready(
                viewerUiState = MediaViewerUiState.from(
                    mediaPair.first,
                    mediaPair.second,
                    player,
                    isPlayerAvailable
                ),
                shareButtonUiState = ShareButtonUiState.from(mediaPair.first),
                deleteButtonUiState = DeleteButtonUiState.from(mediaPair.first),
                loadedMediaUri = (mediaPair.first as? MediaDescriptor.Content)?.uri?.toString(),
                mediaDescriptors = mediaList,
                selectedIndex = selectedIndex.coerceIn(0, (mediaList.size - 1).coerceAtLeast(0))
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = PostCaptureUiState.Loading
        )

    init {
        viewModelScope.launch {
            refreshMediaList()
        }
        viewModelScope.launch {
            mediaRepository.mediaContentUpdates().collect { updatedUri ->
                val current = _mediaList.value.getOrNull(_selectedIndex.value)?.uri
                    ?: (mediaRepository.currentMedia.value as? MediaDescriptor.Content)?.uri
                if (current == updatedUri) {
                    clearCachedMedia(updatedUri.toString())
                    mediaRefreshTick.update { it + 1 }
                }
            }
        }
    }

    fun onMediaPageSelected(index: Int) {
        viewModelScope.launch {
            selectMediaAt(index)
        }
    }

    fun selectPreviousMedia() {
        viewModelScope.launch {
            selectMediaAt(_selectedIndex.value - 1)
        }
    }

    fun selectNextMedia() {
        viewModelScope.launch {
            selectMediaAt(_selectedIndex.value + 1)
        }
    }

    private fun preloadNeighborsAround(index: Int) {
        val list = _mediaList.value
        val targets = listOf(index - 1, index + 1).mapNotNull { list.getOrNull(it) }
        for (descriptor in targets) {
            val uri = descriptor.uri.toString()
            if (cachedMedia(uri) != null) continue
            viewModelScope.launch(Dispatchers.IO) {
                val media = try {
                    mediaRepository.load(descriptor, galleryMaxImageDimension)
                } catch (_: Exception) {
                    Media.Error
                }
                if (media !is Media.Error && media !is Media.None) {
                    putCachedMedia(uri, media)
                }
            }
        }
    }

    private suspend fun refreshMediaList(preferred: MediaDescriptor? = null) {
        val fromStore = try {
            mediaRepository.getAllCapturedMedia()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load media list", e)
            emptyList()
        }

        val target = preferred ?: mediaRepository.currentMedia.value
        val list = when (target) {
            is MediaDescriptor.Content -> {
                val exists = fromStore.any { it.uri == target.uri }
                if (exists) fromStore else listOf(target) + fromStore
            }
            else -> fromStore
        }
        _mediaList.value = list

        val targetIndex = when (target) {
            is MediaDescriptor.Content -> list.indexOfFirst { it.uri == target.uri }
            else -> -1
        }.let { idx ->
            when {
                idx >= 0 -> idx
                list.isNotEmpty() -> 0
                else -> 0
            }
        }

        _selectedIndex.value = targetIndex
        if (list.isNotEmpty()) {
            val selected = list[targetIndex]
            val current = mediaRepository.currentMedia.value as? MediaDescriptor.Content
            if (current?.uri != selected.uri) {
                mediaRepository.setCurrentMedia(selected)
            }
        }
        preloadNeighborsAround(targetIndex)
    }

    private suspend fun selectMediaAt(index: Int) {
        val list = _mediaList.value
        if (list.isEmpty() || index !in list.indices) return
        if (index == _selectedIndex.value) {
            val current = mediaRepository.currentMedia.value as? MediaDescriptor.Content
            if (current?.uri == list[index].uri) {
                preloadNeighborsAround(index)
                return
            }
        }
        _selectedIndex.value = index
        mediaRepository.setCurrentMedia(list[index])
        preloadNeighborsAround(index)
    }

    private val currentMediaDescriptor: MediaDescriptor.Content?
        get() = (loadedMediaFlow.value.first as? MediaDescriptor.Content)
            ?: (mediaRepository.currentMedia.value as? MediaDescriptor.Content)

    private val _snackBarUiState: MutableStateFlow<SnackBarUiState.Enabled> =
        MutableStateFlow(SnackBarUiState.Enabled())
    val snackBarUiState: StateFlow<SnackBarUiState.Enabled> =
        _snackBarUiState.asStateFlow()
    val snackBarController: SnackBarController = SnackBarControllerImpl(
        snackBarUiState = _snackBarUiState,
        coroutineContext = viewModelScope.coroutineContext
    )

    // todo(kc): improve cache cleanup strategy
    override fun onCleared() {
        releasePlayer()
        mediaRepository.clearCurrentCachedMedia()
    }

    private fun updatePlayerState(commands: Player.Commands?) {
        viewModelScope.launch {
            playerState.update {
                if (commands == null) {
                    PlayerState.Unavailable
                } else {
                    PlayerState.Available(
                        canPrepare = commands.contains(COMMAND_PREPARE),
                        canPlayPause = commands.contains(COMMAND_PLAY_PAUSE),
                        canSetMediaItem = commands.contains(COMMAND_SET_MEDIA_ITEM),
                        canChangeMediaItem = commands.contains(COMMAND_CHANGE_MEDIA_ITEMS)
                    )
                }
            }
        }
    }

    // exoplayer controls

    /**
     * Initializes a new [ExoPlayer] instance with a [Player.Listener] attached.
     * Releases any pre-existing player.
     */
    private fun initPlayer() {
        releasePlayer()
        val exoplayer = ExoPlayer.Builder(context).build()
        updatePlayerState(exoplayer.availableCommands)
        exoplayer.addListener(playerListener)
        player = exoplayer
    }

    /**
     * Releases the current [ExoPlayer] instance. Resets [player] to null.
     */
    private fun releasePlayer() {
        player?.let {
            it.release()
            player = null
            updatePlayerState(null)
            Log.d(TAG, "successfully released ExoPlayer")
        }
    }

    /**
     * Loads and prepares the uistate's current video media for playback.
     */
    private fun loadVideo(media: Media) {
        if (media is Media.Video) {
            if (player?.isPlaying == true) {
                player?.stop()
            }
            val mediaItem = MediaItem.fromUri(media.uri)
            val availablePlayerState = playerState.value as? PlayerState.Available

            if (availablePlayerState?.canChangeMediaItem == true) {
                player?.clearMediaItems()
            }
            if (availablePlayerState?.canSetMediaItem == true) {
                player?.setMediaItem(mediaItem)
            }
            player?.prepare()
        }
    }

    // controls exposed to UI
    /**
     * Loads and plays the uiState's current video media.
     * playback of the video is an infinite loop.
     *
     * no-op if the current media is not a video
     */
    fun loadCurrentVideo() {
        viewModelScope.launch {
            val currentMedia = loadedMediaFlow.value.second
            if (currentMedia is Media.Video) {
                player?.let {
                    loadVideo(currentMedia)
                    it.repeatMode = ExoPlayer.REPEAT_MODE_ONE
                    if ((playerState.value as? PlayerState.Available)?.canPlayPause == true) {
                        it.playWhenReady = true
                    }
                }
            }
        }
    }

    /**
     * Saves the current media to the MediaStore.
     */
    fun saveCurrentMedia() {
        viewModelScope.launch {
            currentMediaDescriptor?.let {
                saveMedia(it)
            }
        }
    }

    fun deleteCurrentMedia(onDeleteSuccess: () -> Unit = {}) {
        viewModelScope.launch {
            currentMediaDescriptor?.let {
                if (deleteMedia(mediaDescriptor = it)) {
                    onDeleteSuccess()
                }
            }
        }
    }

    // private functions
    /**
     * saves the given media
     */

    private suspend fun saveMedia(mediaDescriptor: MediaDescriptor.Content) {
        val cookieInt = snackBarController.incrementAndGetSnackBarCount()
        val cookie = "MediaSave-$cookieInt"
        val result: Uri?
        try {
            result = mediaRepository.saveToMediaStore(
                mediaDescriptor,
                null
            )
            if (result != null) {
                val stringResource = when (mediaDescriptor) {
                    is MediaDescriptor.Content.Image ->
                        R.string.snackbar_save_image_success

                    is MediaDescriptor.Content.Video ->
                        R.string.snackbar_save_video_success
                }

                snackBarController.addSnackBarData(
                    SnackbarData(
                        cookie = cookie,
                        stringResource = stringResource,
                        withDismissAction = true,
                        isError = false
                    )
                )
            } else {
                // potential custom behavior for null
                Log.e(TAG, "null saved media Uri without exception")

                val stringResource = when (mediaDescriptor) {
                    is MediaDescriptor.Content.Image ->
                        R.string.snackbar_save_image_failure

                    is MediaDescriptor.Content.Video ->
                        R.string.snackbar_save_video_failure
                }

                snackBarController.addSnackBarData(
                    SnackbarData(
                        cookie = cookie,
                        stringResource = stringResource,
                        withDismissAction = true,
                        isError = true
                    )
                )
            }
        } catch (e: Exception) {
            // todo: custom message depending on failure reason
            val stringResource = when (mediaDescriptor) {
                is MediaDescriptor.Content.Image ->
                    R.string.snackbar_save_image_failure

                is MediaDescriptor.Content.Video ->
                    R.string.snackbar_save_video_failure
            }

            snackBarController.addSnackBarData(
                SnackbarData(
                    cookie = cookie,
                    stringResource = stringResource,
                    withDismissAction = true,
                    isError = true
                )
            )
        }
    }

    /**
     * Deletes the given media.
     *
     * @param mediaDescriptor the [MediaDescriptor] of the media to be deleted.
     */
    private suspend fun deleteMedia(mediaDescriptor: MediaDescriptor.Content): Boolean {
        if (!isDeletingOrDeleted.compareAndSet(false, true)) {
            return false
        }
        val result = try {
            mediaRepository.deleteMedia(mediaDescriptor)
        } catch (e: Exception) {
            false
        }
        if (!result) {
            isDeletingOrDeleted.set(false)
            val cookieInt = snackBarController.incrementAndGetSnackBarCount()
            val cookie = "MediaDelete-$cookieInt"
            snackBarController.addSnackBarData(
                SnackbarData(
                    cookie = cookie,
                    stringResource = when (mediaDescriptor) {
                        is MediaDescriptor.Content.Image ->
                            R.string.snackbar_delete_image_failure

                        is MediaDescriptor.Content.Video ->
                            R.string.snackbar_delete_video_failure
                    },
                    isError = true,
                    withDismissAction = true
                )
            )
        }
        return result
    }

    /**
     * Sends a [ShareMedia] event to the UI to initiate sharing of the currently loaded media.
     * no-op if no media is currently loaded
     */
    fun onShareCurrentMedia() {
        currentMediaDescriptor?.let { content ->
            viewModelScope.launch {
                _uiEvents.send(PostCaptureEvent.ShareMedia(content))
            }
        }
    }
}

sealed interface PlayerState {
    data object Unavailable : PlayerState
    data class Available(
        val canPrepare: Boolean = false,
        val canPlayPause: Boolean = false,
        val canSetMediaItem: Boolean = false,
        val canChangeMediaItem: Boolean = false
    ) : PlayerState
}
