package com.example.ui.browser

import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.browser.BrowserPageError
import com.example.data.preferences.UdmSettings
import com.example.ui.BrowserTab
import com.example.ui.UdmViewModel
import com.example.ui.theme.LocalUdmPalette
import kotlin.math.roundToInt

/**
 * Isolated WebView viewport containing the live WebView, pull-to-refresh indicator,
 * page error overlay, and left-edge swipe trigger for the tabs drawer.
 * Separating this from [BrowserScreen] keeps drag/pull animations from recomposing
 * the top bar, banners, drawers, and modals on low-end devices.
 */
@Composable
internal fun BoxScope.BrowserWebViewViewport(
    activeTab: BrowserTab,
    hasPage: Boolean,
    pageError: BrowserPageError?,
    settings: UdmSettings,
    viewModel: UdmViewModel,
    pullOffsetPx: Float,
    pullReady: Boolean,
    isPullRefreshing: Boolean,
    onPullStateChanged: (offsetPx: Float, ready: Boolean) -> Unit,
    onPullRefreshTriggered: () -> Unit,
    onLoadFinished: () -> Unit,
    onFindMatches: (activeIdx: Int, total: Int) -> Unit,
    onFindDomChanged: () -> Unit,
    onFullscreenShow: (View, WebChromeClient.CustomViewCallback) -> Unit,
    onFullscreenHide: () -> Unit,
    onLongPressTarget: (BrowserLongPressTarget) -> Unit,
    onOpenTabsDrawer: () -> Unit
) {
    val p = LocalUdmPalette.current
    val density = LocalDensity.current
    val triggerThresholdPx = remember(density) { with(density) { 96.dp.toPx() } }
    val restingRefreshOffsetPx = remember(density) { with(density) { 64.dp.toPx() } }
    val hiddenOffsetPx = remember(density) { with(density) { (-52).dp.toPx() } }
    val maxIndicatorPullPx = remember(density) { with(density) { 104.dp.toPx() } }
    val ptrEnabled = settings.pullToRefresh &&
        hasPage &&
        pageError == null &&
        !activeTab.isLoading &&
        !isPullRefreshing

    val indicatorTargetY = when {
        isPullRefreshing -> restingRefreshOffsetPx
        pullOffsetPx > 0f -> (pullOffsetPx * 0.78f).coerceAtMost(maxIndicatorPullPx)
        else -> hiddenOffsetPx
    }
    val animatedIndicatorY by animateFloatAsState(
        targetValue = indicatorTargetY,
        animationSpec = tween(durationMillis = if (pullOffsetPx > 0f && !isPullRefreshing) 0 else 180),
        label = "ptrIndicatorOffset"
    )
    val pullFraction = (pullOffsetPx / triggerThresholdPx).coerceIn(0f, 1f)
    val showIndicator = isPullRefreshing || pullOffsetPx > 4f || animatedIndicatorY > hiddenOffsetPx + 2f

    Box(modifier = Modifier.fillMaxSize()) {
        if (hasPage && pageError !is BrowserPageError.RendererCrash) {
            key(activeTab.id) {
                UdmWebViewContainer(
                    tab = activeTab,
                    settings = settings,
                    viewModel = viewModel,
                    onFindMatches = onFindMatches,
                    onFullscreenShow = onFullscreenShow,
                    onFullscreenHide = onFullscreenHide,
                    onLoadFinished = onLoadFinished,
                    onLongPressTarget = onLongPressTarget,
                    onFindDomChanged = onFindDomChanged,
                    isPullToRefreshEnabled = { ptrEnabled },
                    onPullStateChanged = onPullStateChanged,
                    onPullRefreshTriggered = onPullRefreshTriggered
                )
            }
        }

        if (pageError != null) {
            BrowserPageErrorOverlay(
                error = pageError,
                canGoBack = activeTab.canGoBack || (viewModel.getWebView(activeTab.id)?.canGoBack() == true),
                onRetry = {
                    if (pageError is BrowserPageError.RendererCrash) {
                        viewModel.retryCrashedTab(activeTab.id)
                    } else {
                        val targetUrl = pageError.url.ifBlank { activeTab.url }
                        viewModel.markUserInitiatedHistoryNav(activeTab.id)
                        viewModel.updateTab(activeTab.id) {
                            it.copy(pageError = null, slowLoading = false, isLoading = true, loadProgress = 10)
                        }
                        val wv = viewModel.getWebView(activeTab.id)
                        if (wv != null && targetUrl.isNotBlank()) {
                            wv.loadUrl(targetUrl)
                        } else {
                            wv?.reload()
                        }
                    }
                },
                onGoBack = { viewModel.handleBrowserBack() },
                onOpenStartPage = { viewModel.returnTabToStartPage(activeTab.id) }
            )
        }

        if (showIndicator) {
            Surface(
                shape = CircleShape,
                color = p.surface2,
                border = BorderStroke(
                    width = if (pullReady || isPullRefreshing) 1.5.dp else 1.dp,
                    color = if (pullReady || isPullRefreshing) p.accent else p.borderStrong
                ),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset { IntOffset(0, animatedIndicatorY.roundToInt()) }
                    .size(40.dp)
                    .alpha(if (isPullRefreshing) 1f else (0.35f + 0.65f * pullFraction))
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (isPullRefreshing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            color = p.accent,
                            strokeWidth = 2.2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = if (pullReady) "Release to refresh" else "Pull to refresh",
                            tint = if (pullReady) p.accent else p.textSecondary,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer {
                                    rotationZ = pullFraction * 270f
                                    val s = 0.85f + (0.15f * pullFraction)
                                    scaleX = s
                                    scaleY = s
                                }
                        )
                    }
                }
            }
        }
    }

    var edgeDrag by remember { mutableFloatStateOf(0f) }
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .width(20.dp)
            .align(Alignment.CenterStart)
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { edgeDrag = 0f },
                    onHorizontalDrag = { _, dragAmount ->
                        edgeDrag += dragAmount
                        if (edgeDrag > 48f) {
                            edgeDrag = 0f
                            onOpenTabsDrawer()
                        }
                    }
                )
            }
    )
}
