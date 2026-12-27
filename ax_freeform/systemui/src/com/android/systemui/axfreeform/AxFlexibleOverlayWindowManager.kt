/*
 * Copyright (C) 2025-2026 AxionOS
 * Copyright (C) 2026 Saikrishna1504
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

package com.android.systemui.axfreeform

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.os.Binder
import android.os.Handler
import android.view.Display
import android.view.IWindow
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION
import android.view.WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY
import android.view.WindowManager.LayoutParams.TYPE_DOCK_DIVIDER
import android.view.WindowlessWindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.android.axion.blur.AxBlurConfig
import com.android.axion.blur.AxBlurSurfaceDefaults
import com.android.axion.blur.rememberAxBlurEnabled
import com.android.axion.compose.host.AxComposeView
import com.android.axion.compose.theme.AxionTheme
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

class AxFlexibleOverlayWindowManager(
    context: Context,
    config: Configuration,
    private val uiHandler: Handler,
    private val rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
    private val displayId: Int,
) : WindowlessWindowManager(config, null, null) {

    private class OverlayState {
        var previewType by mutableIntStateOf(PREVIEW_NONE)
        var visible by mutableStateOf(false)
        var fromRect by mutableStateOf(Rect())
        var targetRect by mutableStateOf(Rect())
    }

    private val overlayContext: Context = context.createConfigurationContext(config)
    private val state = OverlayState()

    private var leash: SurfaceControl? = null
    private var viewHost: SurfaceControlViewHost? = null
    private var composeView: AxComposeView? = null
    private var hostWidth = 0
    private var hostHeight = 0

    override fun getParentSurface(window: IWindow?, attrs: WindowManager.LayoutParams?): SurfaceControl {
        val builder = SurfaceControl.Builder()
            .setContainerLayer()
            .setName("AxFlexibleOverlayIndicator")
            .setHidden(true)
            .setCallsite("AxFlexibleOverlayWM#getParentSurface")
        rootTdaOrganizer.attachToDisplayArea(displayId, builder)
        return builder.build().also { leash = it }
    }

    fun ensureInitialized(display: Display, screenW: Int, screenH: Int) {
        uiHandler.post {
            if (viewHost != null && hostWidth == screenW && hostHeight == screenH) {
                return@post
            }
            releaseOnUi()
            hostWidth = max(1, screenW)
            hostHeight = max(1, screenH)
            val host = SurfaceControlViewHost(overlayContext, display, this, TAG)
            val view = AxComposeView(overlayContext).apply {
                setContent {
                    AxionTheme(applySystemBars = false) {
                        SnapIndicatorOverlay(
                            state = state,
                            onDismissSettled = { hideLeashResetParent() },
                        )
                    }
                }
            }
            val lp = WindowManager.LayoutParams(
                hostWidth,
                hostHeight,
                TYPE_DOCK_DIVIDER,
                FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                token = Binder()
                title = "AxFlexibleOverlayIndicator"
                privateFlags = privateFlags or PRIVATE_FLAG_NO_MOVE_ANIMATION or PRIVATE_FLAG_TRUSTED_OVERLAY
            }
            host.setView(view, lp)
            setTouchRegion(host.windowToken.asBinder(), Region())
            viewHost = host
            composeView = view
        }
    }

    fun showPreview(
        previewType: Int,
        fromRect: Rect,
        targetRect: Rect,
        anchorTaskLeash: SurfaceControl?,
    ) {
        val fromCopy = Rect(fromRect)
        val targetCopy = Rect(targetRect)
        uiHandler.post {
            val sc = leash ?: return@post
            if (!sc.isValid) return@post
            if (state.visible &&
                state.previewType == previewType &&
                abs(state.targetRect.left - targetCopy.left) < 4 &&
                abs(state.targetRect.top - targetCopy.top) < 4 &&
                abs(state.targetRect.width() - targetCopy.width()) < 4
            ) {
                return@post
            }
            SurfaceControl.Transaction().use { tx ->
                tx.setPosition(sc, 0f, 0f)
                if (anchorTaskLeash != null && anchorTaskLeash.isValid) {
                    tx.setRelativeLayer(sc, anchorTaskLeash, -1)
                }
                tx.show(sc)
                tx.apply()
            }
            state.previewType = previewType
            state.fromRect = fromCopy
            state.targetRect = targetCopy
            state.visible = true
        }
    }

    fun hidePreview() {
        uiHandler.post {
            if (!state.visible) {
                hideLeashResetParent()
            } else {
                state.visible = false
            }
        }
    }

    fun release() {
        uiHandler.post(this::releaseOnUi)
    }

    private fun hideLeashResetParent() {
        val sc = leash ?: return
        if (sc.isValid) {
            SurfaceControl.Transaction().use { tx ->
                tx.setLayer(sc, 0).hide(sc).apply()
            }
        }
    }

    private fun releaseOnUi() {
        state.visible = false
        state.previewType = PREVIEW_NONE
        viewHost?.release()
        viewHost = null
        composeView = null
        val sc = leash
        leash = null
        if (sc != null && sc.isValid) {
            SurfaceControl.Transaction().use { tx ->
                tx.remove(sc).apply()
            }
        }
    }

    @Composable
    private fun SnapIndicatorOverlay(
        state: OverlayState,
        onDismissSettled: () -> Unit,
    ) {
        val progress by animateFloatAsState(
            targetValue = if (state.visible) 1f else 0f,
            animationSpec = spring(dampingRatio = 0.86f, stiffness = 520f),
            label = "snapPreviewProgress",
        )

        LaunchedEffect(state.visible, progress) {
            if (!state.visible && progress <= 0.01f) {
                onDismissSettled()
            }
        }

        if (progress <= 0.01f) return

        val density = LocalDensity.current
        val from = state.fromRect
        val to = state.targetRect
        val curLeft = from.left + (to.left - from.left) * progress
        val curTop = from.top + (to.top - from.top) * progress
        val curW = max(1f, from.width() + (to.width() - from.width()) * progress)
        val curH = max(1f, from.height() + (to.height() - from.height()) * progress)
        val widthDp = with(density) { curW.toDp() }
        val heightDp = with(density) { curH.toDp() }
        val radius = if (state.previewType == PREVIEW_FULLSCREEN) 30.dp else 20.dp
        val radiusPx = with(density) { radius.toPx() }
        val shape = RoundedCornerShape(radius)
        val context = LocalContext.current
        val hostView = LocalView.current
        val axBlur = rememberAxBlurEnabled()
        val liveHwBlur = remember(context) {
            mutableStateOf(
                !android.os.SystemProperties.getBoolean("persist.sysui.disableBlur", false) &&
                    context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled != false &&
                    AxBlurConfig.getSystemBlurRadiusPx(context) >= 1f,
            )
        }
        DisposableEffect(context) {
            val wm = context.getSystemService(WindowManager::class.java)
            val refresh = {
                val defEn = android.os.SystemProperties.getBoolean("ro.custom.blur.enable", true)
                val defDis = if (defEn) 0 else 1
                val globDis = runCatching {
                    android.provider.Settings.Global.getInt(
                        context.contentResolver,
                        android.provider.Settings.Global.DISABLE_WINDOW_BLURS,
                        defDis,
                    ) != 0
                }.getOrDefault(defDis != 0)
                liveHwBlur.value = !globDis &&
                    !android.os.SystemProperties.getBoolean("persist.sysui.disableBlur", false) &&
                    wm?.isCrossWindowBlurEnabled != false &&
                    AxBlurConfig.getSystemBlurRadiusPx(context) >= 1f
            }
            refresh()
            val consumer = java.util.function.Consumer<Boolean> { refresh() }
            runCatching { wm?.addCrossWindowBlurEnabledListener(context.mainExecutor, consumer) }
            onDispose {
                runCatching { wm?.removeCrossWindowBlurEnabledListener(consumer) }
            }
        }
        val blurActive = axBlur && liveHwBlur.value
        val blurHolder = remember(hostView) { arrayOfNulls<BackgroundBlurDrawable>(1) }
        DisposableEffect(hostView, blurActive) {
            if (!blurActive) {
                blurHolder[0]?.setVisible(false, false)
                blurHolder[0] = null
            }
            onDispose {
                blurHolder[0]?.setVisible(false, false)
                blurHolder[0] = null
            }
        }
        val tintArgb = AxBlurSurfaceDefaults.tintColor(alpha = 0.52f * progress).toArgb()
        val fallbackColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.58f * progress)

        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(curLeft.roundToInt(), curTop.roundToInt()) }
                    .size(width = widthDp, height = heightDp)
                    .graphicsLayer { alpha = progress }
                    .clip(shape)
                    .drawWithContent {
                        val w = size.width.roundToInt()
                        val h = size.height.roundToInt()
                        var drewBlur = false
                        if (blurActive && w > 0 && h > 0) {
                            var drawable = blurHolder[0]
                            if (drawable == null) {
                                drawable = runCatching {
                                    hostView.viewRootImpl?.createBackgroundBlurDrawable()
                                }.getOrNull()
                                blurHolder[0] = drawable
                            }
                            val blurRad = (AxBlurConfig.getSystemBlurRadiusPx(context) * 0.75f).roundToInt()
                            if (drawable != null && blurRad > 0) {
                                drawable.setVisible(true, false)
                                drawable.setBlurRadius(blurRad)
                                drawable.alpha = (255f * progress).roundToInt().coerceIn(0, 255)
                                drawable.setColor(tintArgb)
                                drawable.setCornerRadius(radiusPx)
                                drawable.setBounds(0, 0, w, h)
                                drawIntoCanvas { canvas -> drawable.draw(canvas.nativeCanvas) }
                                drewBlur = true
                            }
                        }
                        if (!drewBlur) {
                            blurHolder[0]?.setVisible(false, false)
                            drawRect(color = fallbackColor)
                        }
                        drawContent()
                    }
                    .border(
                        width = 1.2.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.48f),
                        shape = shape,
                    ),
            )
        }
    }

    companion object {
        private const val TAG = "AxFlexibleOverlayWM"
        const val PREVIEW_NONE = 0
        const val PREVIEW_MINI = 1
        const val PREVIEW_FULLSCREEN = 2
    }
}
