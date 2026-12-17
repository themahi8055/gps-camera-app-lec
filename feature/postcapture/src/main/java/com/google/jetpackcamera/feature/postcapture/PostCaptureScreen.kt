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

import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.media3.common.util.UnstableApi
import com.google.jetpackcamera.feature.postcapture.PostCaptureViewModel.PostCaptureEvent
import com.google.jetpackcamera.feature.postcapture.ui.DeleteCurrentMediaButton
import com.google.jetpackcamera.feature.postcapture.ui.ExitPostCaptureButton
import com.google.jetpackcamera.feature.postcapture.ui.MediaViewer
import com.google.jetpackcamera.feature.postcapture.ui.PostCaptureLayout
import com.google.jetpackcamera.feature.postcapture.ui.SaveCurrentMediaButton
import com.google.jetpackcamera.feature.postcapture.ui.ShareCurrentMediaButton
import com.google.jetpackcamera.feature.postcapture.utils.MediaSharing
import com.google.jetpackcamera.ui.components.capture.TestableSnackbar
import com.google.jetpackcamera.ui.controller.SnackBarController
import com.google.jetpackcamera.ui.uistate.SnackBarUiState
import com.google.jetpackcamera.ui.uistate.postcapture.DeleteButtonUiState
import com.google.jetpackcamera.ui.uistate.postcapture.MediaViewerUiState
import com.google.jetpackcamera.ui.uistate.postcapture.PostCaptureUiState
import com.google.jetpackcamera.ui.uistate.postcapture.ShareButtonUiState

private const val TAG = "PostCaptureScreen"

@OptIn(UnstableApi::class)
@Composable
fun PostCaptureScreen(
    onNavigateBack: () -> Unit,
    viewModel: PostCaptureViewModel = hiltViewModel()
) {
    Log.d(TAG, "PostCaptureScreen")

    val context = LocalContext.current

    LaunchedEffect(Unit) {
        for (event in viewModel.uiEvents) {
            when (event) {
                is PostCaptureEvent.ShareMedia -> {
                    MediaSharing.shareMedia(context, event.media)
                }
            }
        }
    }

    val uiState: PostCaptureUiState by viewModel.postCaptureUiState.collectAsState()
    val snackBarUiState: SnackBarUiState by viewModel.snackBarUiState.collectAsState()

    PostCaptureComponent(
        uiState = uiState,
        onNavigateBack = onNavigateBack,
        onDeleteMedia = viewModel::deleteCurrentMedia,
        onSaveMedia = viewModel::saveCurrentMedia,
        onShareCurrentMedia = viewModel::onShareCurrentMedia,
        onLoadVideo = viewModel::loadCurrentVideo,
        onPageSelected = viewModel::onMediaPageSelected,
        snackBarUiState = snackBarUiState,
        snackBarController = viewModel.snackBarController
    )
}

@OptIn(UnstableApi::class)
@Composable
fun PostCaptureComponent(
    uiState: PostCaptureUiState,
    onNavigateBack: () -> Unit,
    onSaveMedia: () -> Unit,
    onShareCurrentMedia: () -> Unit,
    onDeleteMedia: (onSuccessCallback: () -> Unit) -> Unit,
    onLoadVideo: () -> Unit,
    onPageSelected: (Int) -> Unit = {},
    snackBarUiState: SnackBarUiState = SnackBarUiState.Disabled,
    snackBarController: SnackBarController? = null
) {
    when (uiState) {
        PostCaptureUiState.Loading -> {
            MediaViewer(
                modifier = Modifier,
                onLoadVideo = {},
                uiState = MediaViewerUiState.Loading
            )
        }

        is PostCaptureUiState.Ready -> {
            PostCaptureLayout(
                mediaSurface = { mediaModifier ->
                    if (uiState.mediaDescriptors.isNotEmpty()) {
                        val safeIndex = uiState.selectedIndex
                            .coerceIn(0, uiState.mediaDescriptors.lastIndex)
                        val pagerState = rememberPagerState(initialPage = safeIndex) {
                            uiState.mediaDescriptors.size
                        }
                        LaunchedEffect(safeIndex) {
                            if (pagerState.currentPage != safeIndex && !pagerState.isScrollInProgress) {
                                pagerState.scrollToPage(safeIndex)
                            }
                        }
                        LaunchedEffect(pagerState.settledPage) {
                            if (pagerState.settledPage != safeIndex) {
                                onPageSelected(pagerState.settledPage)
                            }
                        }
                        HorizontalPager(
                            state = pagerState,
                            modifier = mediaModifier,
                            beyondViewportPageCount = 1,
                            key = { page -> uiState.mediaDescriptors[page].uri.toString() }
                        ) { page ->
                            val descriptor = uiState.mediaDescriptors[page]
                            val isLoadedForPage =
                                uiState.loadedMediaUri == descriptor.uri.toString()
                            if (page == safeIndex && isLoadedForPage) {
                                MediaViewer(
                                    modifier = Modifier.fillMaxSize(),
                                    onLoadVideo = onLoadVideo,
                                    uiState = uiState.viewerUiState
                                )
                            } else {
                                // Show the already-cached thumbnail while the full bitmap is
                                // decoded off the main thread, including for the selected page.
                                val thumbnail = descriptor.thumbnail
                                if (thumbnail != null) {
                                    val imageBitmap = remember(thumbnail) {
                                        thumbnail.asImageBitmap()
                                    }
                                    Image(
                                        bitmap = imageBitmap,
                                        contentDescription = null,
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Fit
                                    )
                                } else {
                                    MediaViewer(
                                        modifier = Modifier.fillMaxSize(),
                                        onLoadVideo = {},
                                        uiState = MediaViewerUiState.Loading
                                    )
                                }
                            }
                        }
                    } else {
                        MediaViewer(
                            modifier = mediaModifier,
                            onLoadVideo = onLoadVideo,
                            uiState = uiState.viewerUiState
                        )
                    }
                },
                exitButton = {
                    ExitPostCaptureButton(
                        modifier = it,
                        onExitPostCapture = onNavigateBack
                    )
                },
                saveButton = {
                    SaveCurrentMediaButton(modifier = it, onClick = onSaveMedia)
                },
                shareButton = {
                    if (uiState.shareButtonUiState is ShareButtonUiState.Ready) {
                        ShareCurrentMediaButton(
                            modifier = it,
                            onClick = onShareCurrentMedia
                        )
                    }
                },
                deleteButton = {
                    if (uiState.deleteButtonUiState is DeleteButtonUiState.Ready) {
                        DeleteCurrentMediaButton(
                            modifier = it,
                            onClick = {
                                onDeleteMedia(onNavigateBack)
                            }
                        )
                    }
                },
                snackBar = { modifier, snackbarHostState ->
                    if (snackBarUiState is SnackBarUiState.Enabled) {
                        val snackBarData = snackBarUiState.snackBarQueue.peek()
                        if (snackBarData != null) {
                            snackBarController?.let {
                                TestableSnackbar(
                                    modifier = modifier,
                                    snackbarToShow = snackBarData,
                                    snackbarHostState = snackbarHostState,
                                    snackBarController = snackBarController
                                )
                            }
                        }
                    }
                }
            )
        }
    }
}
