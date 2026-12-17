package com.example.ui.browser

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import com.example.UdmApplication
import com.example.ui.PlayerLaunchRequest
import com.example.ui.theme.LocalUdmPalette

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerOverlay(
    request: PlayerLaunchRequest,
    autoRotateFullscreen: Boolean,
    smartVideoOrientation: Boolean,
    subtitlesEnabled: Boolean = true,
    subtitlesLanguage: String = "English (EN)",
    onClose: () -> Unit
) {
    val p = LocalUdmPalette.current
    val context = LocalContext.current
    val app = context.applicationContext as UdmApplication
    val activity = context as? Activity
    var isLandscape by remember { mutableStateOf(false) }

    BackHandler { onClose() }

    val exoPlayer = remember(request.url, subtitlesEnabled, subtitlesLanguage) {
        val okFactory = OkHttpDataSource.Factory(app.okHttpClient).apply {
            if (request.headers.isNotEmpty()) {
                setDefaultRequestProperties(request.headers)
            }
        }
        val dataSourceFactory = DefaultDataSource.Factory(context, okFactory)
        val mediaItemBuilder = MediaItem.Builder().setUri(request.url)
        if (subtitlesEnabled && request.subtitles.isNotEmpty()) {
            val prefCode = subtitlesLanguage
                .substringAfter('(', "")
                .substringBefore(')', "")
                .trim()
                .lowercase()
                .ifBlank { subtitlesLanguage.take(2).lowercase() }
            val preferredIdx = request.subtitles.indexOfFirst { sub ->
                val lang = sub.language.lowercase()
                val label = sub.label.lowercase()
                prefCode.isNotBlank() && (lang == prefCode || lang.startsWith("$prefCode-") || lang.startsWith(prefCode) || label.contains(prefCode))
            }.takeIf { it >= 0 } ?: 0
            val subConfigs = request.subtitles.mapIndexed { idx, sub ->
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                    .setMimeType(sub.mimeType)
                    .setLanguage(sub.language)
                    .setLabel(sub.label)
                    .apply {
                        if (idx == preferredIdx) setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    }
                    .build()
            }
            mediaItemBuilder.setSubtitleConfigurations(subConfigs)
        }
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .apply {
                setMediaItem(mediaItemBuilder.build())
                prepare()
                playWhenReady = true
            }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (smartVideoOrientation && videoSize.width > 0 && videoSize.height > 0) {
                    val landscapeVideo = videoSize.width > videoSize.height
                    isLandscape = landscapeVideo
                    activity?.requestedOrientation = if (landscapeVideo) {
                        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    } else {
                        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        if (autoRotateFullscreen && !smartVideoOrientation) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        }
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = request.title,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .clickable {
                            isLandscape = !isLandscape
                            activity?.requestedOrientation = if (isLandscape) {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.ScreenRotation, contentDescription = "Rotate video", tint = p.accent, modifier = Modifier.size(20.dp))
                }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.65f))
                        .clickable { onClose() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close player", tint = Color.White, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}
