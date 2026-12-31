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
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.os.Handler
import android.view.Display
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.view.WindowlessWindowManager
import android.widget.FrameLayout
import android.window.InputTransferToken
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.android.axion.blur.AxBlurConfig
import com.android.axion.blur.AxBlurSurfaceDefaults
import com.android.axion.blur.rememberAxBlurEnabled
import com.android.axion.compose.host.AxComposeView
import com.android.axion.compose.theme.AxionTheme
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.android.wm.shell.R as ShellR
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.common.ShellExecutor
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

class AxFlexibleDecorWindowManager private constructor(
    private val context: Context,
    configuration: Configuration,
    private val uiHandler: Handler,
    private val shellExecutor: ShellExecutor,
    val leash: SurfaceControl,
    private val callbacks: ChromeCallbacks,
) : WindowlessWindowManager(configuration, leash, InputTransferToken()) {

    interface ChromeCallbacks {
        fun onRequestFocus()
        fun onDragStart(rawX: Float, rawY: Float)
        fun onDragMove(rawX: Float, rawY: Float, dx: Float, dy: Float)
        fun onDragEnd(rawX: Float, rawY: Float, vx: Float, vy: Float)
        fun onResizeStart(resizeEdge: Int, rawX: Float, rawY: Float)
        fun onResizeMove(resizeEdge: Int, rawX: Float, rawY: Float, totalDx: Float, totalDy: Float)
        fun onResizeEnd(resizeEdge: Int)
        fun onActionMini()
        fun onActionSplit()
        fun onActionFullscreen()
        fun onActionBubble()
        fun onActionClose()
        fun onActionBack()
        fun onMiniSingleTap()
        fun onMiniDoubleTap()
        fun onStashTabTap()
        fun onStashTabVerticalDrag(dy: Float)
    }

    private class ChromeUiState {
        var visualW by mutableIntStateOf(400)
        var visualH by mutableIntStateOf(660)
        var cornerPx by mutableFloatStateOf(60f)
        var mode by mutableIntStateOf(MODE_NORMAL)
        var conciseCaption by mutableStateOf(true)
        var hasFocus by mutableStateOf(true)
        var menuExpanded by mutableStateOf(false)
        var idleDimmed by mutableStateOf(false)
        var activeDragHandle by mutableStateOf(false)
        var activeResizeEdge by mutableIntStateOf(RESIZE_NONE)
        var appIconBitmap by mutableStateOf<ImageBitmap?>(null)
    }

    private val density = context.resources.displayMetrics.density
    val outerPadPx: Int = (OUTER_PAD_DP * density).roundToInt()
    val headerBarHeightPx: Int = (HEADER_BAR_HEIGHT_DP * density).roundToInt()

    private val uiState = ChromeUiState()
    private val touchableRegion = Region()

    @Volatile private var latestTouchRegionSnapshot = Region()
    @Volatile private var hapticsEnabled = true

    private var viewHost: SurfaceControlViewHost? = null
    private var hostLayoutParams: WindowManager.LayoutParams? = null
    private var hostW = 0
    private var hostH = 0
    private var rootTouchContainer: TouchHostLayout? = null
    private var composeView: AxComposeView? = null
    private var cachedIconBitmap: Bitmap? = null

    fun init(display: Display, maxScreenDimensionPx: Int) {
        val initW = kotlin.math.min(maxScreenDimensionPx, dp(520f) + outerPadPx * 2)
        val initH = kotlin.math.min(maxScreenDimensionPx, dp(760f) + outerPadPx * 2)
        uiHandler.post {
            if (viewHost != null) return@post
            val host = SurfaceControlViewHost(context, display, this, TAG)
            val axCompose = AxComposeView(context).apply {
                setContent {
                    AxionTheme(applySystemBars = false) {
                        WindowChromeContent()
                    }
                }
            }
            val container = TouchHostLayout(context, axCompose)
            hostW = initW
            hostH = initH
            val lp = WindowManager.LayoutParams(
                initW,
                initH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT,
            ).apply {
                title = "AxFlexibleChrome"
                setTrustedOverlay()
                privateFlags = privateFlags or WindowManager.LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION
            }
            host.setView(container, lp)
            viewHost = host
            hostLayoutParams = lp
            composeView = axCompose
            rootTouchContainer = container
            container.recomputeHitRects()
            syncTouchRegionOnUi()
        }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        hapticsEnabled = enabled
    }

    fun updateChromeSettings(conciseCaption: Boolean, appIcon: Drawable?, config: Configuration) {
        setConfiguration(config)
        val iconBmp = if (appIcon != null && cachedIconBitmap == null) {
            val px = max(1, (24f * density).roundToInt())
            runCatching { appIcon.toBitmap(px, px) }.getOrNull().also { cachedIconBitmap = it }
        } else {
            cachedIconBitmap
        }
        val imageBitmap = iconBmp?.asImageBitmap()
        uiHandler.post {
            uiState.conciseCaption = conciseCaption
            if (imageBitmap != null) {
                uiState.appIconBitmap = imageBitmap
            }
            val host = viewHost
            val lp = hostLayoutParams
            if (host != null && lp != null) {
                host.relayout(lp)
            }
            rootTouchContainer?.recomputeHitRects()
            syncTouchRegionOnUi()
        }
    }

    fun updateVisualGeometry(
        visualWidthPx: Int,
        visualHeightPx: Int,
        cornerRadiusPx: Float,
        mode: Int,
        hasFocus: Boolean,
    ) {
        uiHandler.post {
            val w = max(1, visualWidthPx)
            val h = max(1, visualHeightPx)
            val changed = uiState.visualW != w ||
                uiState.visualH != h ||
                uiState.mode != mode ||
                uiState.hasFocus != hasFocus ||
                abs(uiState.cornerPx - cornerRadiusPx) > 0.5f
            if (!changed) return@post

            if (uiState.mode != mode && uiState.menuExpanded) {
                uiState.menuExpanded = false
            }
            uiState.visualW = w
            uiState.visualH = h
            uiState.cornerPx = cornerRadiusPx
            uiState.mode = mode
            uiState.hasFocus = hasFocus

            val neededW = max(w + outerPadPx * 2 + dp(16f), dp(MENU_WIDTH_DP + 48f) + outerPadPx * 2)
            val neededH = max(h + outerPadPx * 2 + dp(16f), dp(MENU_HEIGHT_DP + 64f) + outerPadPx * 2)
            val host = viewHost
            val lp = hostLayoutParams
            if (host != null && lp != null && (neededW > hostW || neededH > hostH)) {
                hostW = max(hostW, neededW)
                hostH = max(hostH, neededH)
                lp.width = hostW
                lp.height = hostH
                host.relayout(lp)
            }
            val container = rootTouchContainer ?: return@post
            container.recomputeHitRects()
            if (!container.isGestureActive) {
                syncTouchRegionOnUi()
            }
        }
    }

    fun dismissMenuIfNeeded() {
        uiHandler.post {
            if (uiState.menuExpanded) {
                uiState.menuExpanded = false
                rootTouchContainer?.recomputeHitRects()
                syncTouchRegionOnUi()
            }
        }
    }

    fun containsScreenTouch(rawX: Int, rawY: Int, sessionLeft: Float, sessionTop: Float): Boolean {
        val localX = (rawX - (sessionLeft - outerPadPx)).roundToInt()
        val localY = (rawY - (sessionTop - outerPadPx)).roundToInt()
        return latestTouchRegionSnapshot.contains(localX, localY)
    }

    fun performHapticTick() {
        if (!hapticsEnabled) return
        uiHandler.post {
            rootTouchContainer?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    fun release() {
        uiHandler.post {
            rootTouchContainer?.cleanup()
            uiState.appIconBitmap = null
            cachedIconBitmap = null
            viewHost?.release()
            viewHost = null
            hostLayoutParams = null
            composeView = null
            rootTouchContainer = null
            if (leash.isValid) {
                SurfaceControl.Transaction().use { tx ->
                    tx.remove(leash).apply()
                }
            }
        }
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    private fun syncTouchRegionOnUi() {
        val host = viewHost ?: return
        val container = rootTouchContainer ?: return
        touchableRegion.setEmpty()
        container.populateTouchRegion(touchableRegion)
        setTouchRegion(host.windowToken.asBinder(), touchableRegion)
        latestTouchRegionSnapshot = Region(touchableRegion)
    }

    private inner class TouchHostLayout(
        context: Context,
        composeChild: AxComposeView,
    ) : FrameLayout(context) {

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        val topHandleHit = Rect()
        val headerBarHit = Rect()
        val headerButtonsHit = Rect()
        val bottomHit = Rect()
        val leftCornerRegion = Region()
        val rightCornerRegion = Region()
        private val cornerScratchRect = Rect()
        val leftSideHit = Rect()
        val rightSideHit = Rect()
        val menuHit = Rect()
        val stashTabHit = Rect()

        private var activeHit = HIT_NONE
        private var movedPastSlop = false
        private var downRawX = 0f
        private var downRawY = 0f
        private var lastRawX = 0f
        private var lastRawY = 0f
        private var velocityTracker: VelocityTracker? = null

        val isGestureActive: Boolean
            get() = activeHit != HIT_NONE

        private val idleFadeRunnable = Runnable {
            uiState.idleDimmed = true
        }

        private val miniGestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (uiState.mode == MODE_MINI) {
                        performHapticTick()
                        shellExecutor.execute(callbacks::onMiniSingleTap)
                        return true
                    }
                    return false
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (uiState.mode == MODE_MINI) {
                        performHapticTick()
                        shellExecutor.execute(callbacks::onMiniDoubleTap)
                        return true
                    }
                    return false
                }
            },
        )

        init {
            clipChildren = false
            clipToPadding = false
            addView(composeChild, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            scheduleIdleFade()
        }

        fun wakeControls() {
            uiState.idleDimmed = false
            scheduleIdleFade()
        }

        private fun scheduleIdleFade() {
            uiHandler.removeCallbacks(idleFadeRunnable)
            uiHandler.postDelayed(idleFadeRunnable, IDLE_FADE_DELAY_MS)
        }

        fun recomputeHitRects() {
            val left = outerPadPx
            val top = outerPadPx
            val right = left + uiState.visualW
            val bottom = top + uiState.visualH
            val cx = (left + right) / 2

            if (uiState.conciseCaption) {
                val pillHalfW = dp(56f)
                topHandleHit.set(cx - pillHalfW, top - dp(10f), cx + pillHalfW, top + dp(26f))
                headerBarHit.setEmpty()
                headerButtonsHit.setEmpty()
            } else {
                val barTop = top - headerBarHeightPx
                headerBarHit.set(left, barTop, right, top + dp(4f))
                val btnsW = dp(94f)
                headerButtonsHit.set(right - btnsW, barTop, right, top + dp(2f))
                topHandleHit.set(left, barTop, right - btnsW, top + dp(4f))
            }

            val cornerOut = dp(CORNER_OUTSIDE_DP)
            val cornerArm = dp(CORNER_ARM_SPAN_DP)
            val cornerRimIn = dp(CORNER_RIM_INSIDE_DP)
            val cornerApexIn = dp(CORNER_APEX_INSIDE_DP)

            leftCornerRegion.setEmpty()
            cornerScratchRect.set(left - cornerOut, bottom - cornerRimIn, left + cornerArm, bottom + cornerOut)
            leftCornerRegion.op(cornerScratchRect, Region.Op.UNION)
            cornerScratchRect.set(left - cornerOut, bottom - cornerArm, left + cornerRimIn, bottom + cornerOut)
            leftCornerRegion.op(cornerScratchRect, Region.Op.UNION)
            cornerScratchRect.set(left - cornerOut, bottom - cornerApexIn, left + cornerApexIn, bottom + cornerOut)
            leftCornerRegion.op(cornerScratchRect, Region.Op.UNION)

            rightCornerRegion.setEmpty()
            cornerScratchRect.set(right - cornerArm, bottom - cornerRimIn, right + cornerOut, bottom + cornerOut)
            rightCornerRegion.op(cornerScratchRect, Region.Op.UNION)
            cornerScratchRect.set(right - cornerRimIn, bottom - cornerArm, right + cornerOut, bottom + cornerOut)
            rightCornerRegion.op(cornerScratchRect, Region.Op.UNION)
            cornerScratchRect.set(right - cornerApexIn, bottom - cornerApexIn, right + cornerOut, bottom + cornerOut)
            rightCornerRegion.op(cornerScratchRect, Region.Op.UNION)

            val bottomCenterHalfW = max(dp(28f), (uiState.visualW - cornerArm * 2) / 2)
            bottomHit.set(cx - bottomCenterHalfW, bottom - dp(4f), cx + bottomCenterHalfW, bottom + dp(18f))

            val sideOut = dp(SIDE_OUTSIDE_DP)
            val sideIn = dp(SIDE_INSIDE_DP)
            val sideTop = top + dp(28f)
            val sideBottom = max(sideTop, bottom - cornerArm)
            leftSideHit.set(left - sideOut, sideTop, left + sideIn, sideBottom)
            rightSideHit.set(right - sideIn, sideTop, right + sideOut, sideBottom)

            val menuW = dp(MENU_WIDTH_DP)
            val menuH = dp(MENU_HEIGHT_DP)
            val menuLeft = cx - menuW / 2
            val menuTop = if (uiState.conciseCaption) top + dp(22f) else top + dp(4f)
            menuHit.set(menuLeft, menuTop, menuLeft + menuW, menuTop + menuH)

            val tabW = dp(STASH_TAB_WIDTH_DP)
            val tabH = dp(STASH_TAB_HEIGHT_DP)
            val tabY = top + (uiState.visualH - tabH) / 2
            when (uiState.mode) {
                MODE_STASHED_LEFT -> {
                    stashTabHit.set(
                        right - dp(4f),
                        tabY - dp(8f),
                        right + tabW + dp(4f),
                        tabY + tabH + dp(8f),
                    )
                }
                MODE_STASHED_RIGHT -> {
                    stashTabHit.set(
                        left - tabW - dp(4f),
                        tabY - dp(8f),
                        left + dp(4f),
                        tabY + tabH + dp(8f),
                    )
                }
                else -> stashTabHit.setEmpty()
            }
        }

        fun populateTouchRegion(outRegion: Region) {
            when (uiState.mode) {
                MODE_HIDDEN -> return
                MODE_MINI -> {
                    outRegion.set(
                        outerPadPx,
                        outerPadPx,
                        outerPadPx + uiState.visualW,
                        outerPadPx + uiState.visualH,
                    )
                    return
                }
                MODE_STASHED_LEFT, MODE_STASHED_RIGHT -> {
                    outRegion.set(stashTabHit)
                    return
                }
            }
            if (uiState.menuExpanded) {
                val topEdge = if (uiState.conciseCaption) outerPadPx else outerPadPx - headerBarHeightPx
                outRegion.set(outerPadPx, topEdge, outerPadPx + uiState.visualW, outerPadPx + uiState.visualH)
                outRegion.op(menuHit, Region.Op.UNION)
                outRegion.op(leftCornerRegion, Region.Op.UNION)
                outRegion.op(rightCornerRegion, Region.Op.UNION)
                return
            }
            if (uiState.conciseCaption) {
                outRegion.op(topHandleHit, Region.Op.UNION)
            } else {
                outRegion.op(headerBarHit, Region.Op.UNION)
            }
            outRegion.op(bottomHit, Region.Op.UNION)
            outRegion.op(leftCornerRegion, Region.Op.UNION)
            outRegion.op(rightCornerRegion, Region.Op.UNION)
            outRegion.op(leftSideHit, Region.Op.UNION)
            outRegion.op(rightSideHit, Region.Op.UNION)
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                wakeControls()
                if (uiState.mode == MODE_NORMAL) {
                    shellExecutor.execute(callbacks::onRequestFocus)
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                if (uiState.menuExpanded) {
                    uiState.menuExpanded = false
                    syncTouchRegionOnUi()
                }
                return false
            }
            val x = ev.x.roundToInt()
            val y = ev.y.roundToInt()
            if (uiState.menuExpanded && uiState.mode == MODE_NORMAL && menuHit.contains(x, y)) {
                return false
            }
            if (!uiState.conciseCaption && uiState.mode == MODE_NORMAL && headerButtonsHit.contains(x, y)) {
                return false
            }
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_OUTSIDE) {
                if (uiState.menuExpanded) {
                    uiState.menuExpanded = false
                    syncTouchRegionOnUi()
                }
                return false
            }

            if (uiState.mode == MODE_MINI) {
                miniGestureDetector.onTouchEvent(event)
            }

            val rawX = event.rawX
            val rawY = event.rawY
            val x = event.x.roundToInt()
            val y = event.y.roundToInt()

            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    recycleVelocity()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    downRawX = rawX
                    downRawY = rawY
                    lastRawX = rawX
                    lastRawY = rawY
                    movedPastSlop = false
                    activeHit = HIT_NONE
                    uiState.activeResizeEdge = RESIZE_NONE

                    if (uiState.mode == MODE_MINI) {
                        activeHit = HIT_MINI_CARD
                        return true
                    }
                    if (uiState.mode == MODE_STASHED_LEFT || uiState.mode == MODE_STASHED_RIGHT) {
                        if (stashTabHit.contains(x, y)) {
                            activeHit = HIT_STASH_TAB
                            return true
                        }
                        return false
                    }
                    if (uiState.menuExpanded && !menuHit.contains(x, y)) {
                        uiState.menuExpanded = false
                        syncTouchRegionOnUi()
                        if (!topHandleHit.contains(x, y)) {
                            return true
                        }
                    }
                    when {
                        leftCornerRegion.contains(x, y) -> {
                            activeHit = HIT_RESIZE_CORNER_LEFT
                            uiState.activeResizeEdge = RESIZE_CORNER_LEFT
                            shellExecutor.execute { callbacks.onResizeStart(RESIZE_CORNER_LEFT, rawX, rawY) }
                            return true
                        }
                        rightCornerRegion.contains(x, y) -> {
                            activeHit = HIT_RESIZE_CORNER_RIGHT
                            uiState.activeResizeEdge = RESIZE_CORNER_RIGHT
                            shellExecutor.execute { callbacks.onResizeStart(RESIZE_CORNER_RIGHT, rawX, rawY) }
                            return true
                        }
                        topHandleHit.contains(x, y) -> {
                            activeHit = HIT_DRAG_HANDLE
                            uiState.activeDragHandle = true
                            return true
                        }
                        bottomHit.contains(x, y) -> {
                            activeHit = HIT_RESIZE_BOTTOM
                            return true
                        }
                        leftSideHit.contains(x, y) -> {
                            activeHit = HIT_RESIZE_LEFT
                            uiState.activeResizeEdge = RESIZE_EDGE_LEFT
                            shellExecutor.execute { callbacks.onResizeStart(RESIZE_EDGE_LEFT, rawX, rawY) }
                            return true
                        }
                        rightSideHit.contains(x, y) -> {
                            activeHit = HIT_RESIZE_RIGHT
                            uiState.activeResizeEdge = RESIZE_EDGE_RIGHT
                            shellExecutor.execute { callbacks.onResizeStart(RESIZE_EDGE_RIGHT, rawX, rawY) }
                            return true
                        }
                    }
                    return false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (activeHit == HIT_NONE) return false
                    velocityTracker?.addMovement(event)
                    val totalDx = rawX - downRawX
                    val totalDy = rawY - downRawY
                    val stepDx = rawX - lastRawX
                    val stepDy = rawY - lastRawY
                    lastRawX = rawX
                    lastRawY = rawY

                    if (!movedPastSlop && hypot(totalDx.toDouble(), totalDy.toDouble()) > touchSlop) {
                        movedPastSlop = true
                        if (activeHit == HIT_DRAG_HANDLE || activeHit == HIT_MINI_CARD) {
                            if (uiState.menuExpanded) {
                                uiState.menuExpanded = false
                            }
                            shellExecutor.execute { callbacks.onDragStart(rawX, rawY) }
                        } else if (activeHit == HIT_RESIZE_BOTTOM && totalDy > -dp(12f)) {
                            uiState.activeResizeEdge = RESIZE_EDGE_BOTTOM
                            val sx = downRawX
                            val sy = downRawY
                            shellExecutor.execute { callbacks.onResizeStart(RESIZE_EDGE_BOTTOM, sx, sy) }
                        }
                    }

                    if (movedPastSlop) {
                        val curEdge = uiState.activeResizeEdge
                        when {
                            activeHit == HIT_DRAG_HANDLE || activeHit == HIT_MINI_CARD -> {
                                shellExecutor.execute { callbacks.onDragMove(rawX, rawY, stepDx, stepDy) }
                            }
                            curEdge != RESIZE_NONE -> {
                                shellExecutor.execute {
                                    callbacks.onResizeMove(curEdge, rawX, rawY, totalDx, totalDy)
                                }
                            }
                            activeHit == HIT_STASH_TAB -> {
                                if (abs(totalDx) > dp(24f) && abs(totalDx) > abs(totalDy)) {
                                    activeHit = HIT_NONE
                                    performHapticTick()
                                    shellExecutor.execute(callbacks::onStashTabTap)
                                } else {
                                    shellExecutor.execute { callbacks.onStashTabVerticalDrag(stepDy) }
                                }
                            }
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (activeHit == HIT_NONE) return false
                    var vx = 0f
                    var vy = 0f
                    velocityTracker?.let { vt ->
                        vt.addMovement(event)
                        vt.computeCurrentVelocity(1000, AxFlexiblePhysicsEngine.MAX_FLING_VELOCITY_PX_S)
                        vx = vt.xVelocity
                        vy = vt.yVelocity
                    }
                    val hit = activeHit
                    val resizeEdge = uiState.activeResizeEdge
                    val moved = movedPastSlop
                    val totalDy = rawY - downRawY

                    activeHit = HIT_NONE
                    uiState.activeResizeEdge = RESIZE_NONE
                    uiState.activeDragHandle = false
                    movedPastSlop = false
                    recycleVelocity()

                    when {
                        hit == HIT_DRAG_HANDLE -> {
                            if (moved) {
                                val fvx = vx
                                val fvy = vy
                                shellExecutor.execute { callbacks.onDragEnd(rawX, rawY, fvx, fvy) }
                            } else if (action == MotionEvent.ACTION_UP) {
                                performHapticTick()
                                uiState.menuExpanded = !uiState.menuExpanded
                                recomputeHitRects()
                            }
                        }
                        hit == HIT_MINI_CARD -> {
                            if (moved) {
                                val fvx = vx
                                val fvy = vy
                                shellExecutor.execute { callbacks.onDragEnd(rawX, rawY, fvx, fvy) }
                            }
                        }
                        hit == HIT_RESIZE_BOTTOM && (!moved || resizeEdge == RESIZE_NONE) -> {
                            if (action == MotionEvent.ACTION_UP && totalDy <= dp(8f)) {
                                performHapticTick()
                                shellExecutor.execute(callbacks::onActionBack)
                            }
                        }
                        resizeEdge != RESIZE_NONE -> {
                            shellExecutor.execute { callbacks.onResizeEnd(resizeEdge) }
                        }
                        hit == HIT_STASH_TAB && !moved && action == MotionEvent.ACTION_UP -> {
                            performHapticTick()
                            shellExecutor.execute(callbacks::onStashTabTap)
                        }
                    }
                    syncTouchRegionOnUi()
                    return true
                }
            }
            return false
        }

        fun cleanup() {
            uiHandler.removeCallbacks(idleFadeRunnable)
            recycleVelocity()
        }

        private fun recycleVelocity() {
            velocityTracker?.recycle()
            velocityTracker = null
        }
    }

    @Composable
    private fun WindowChromeContent() {
        val mode = uiState.mode
        if (mode == MODE_HIDDEN) return

        val composeDensity = LocalDensity.current
        val leftPx = outerPadPx
        val topPx = outerPadPx
        val visWPx = uiState.visualW
        val visHPx = uiState.visualH
        val rightPx = leftPx + visWPx
        val bottomPx = topPx + visHPx
        val cxPx = (leftPx + rightPx) / 2
        val cardRadiusPx = max(dp(12f).toFloat(), uiState.cornerPx)
        val headerCapColor = MaterialTheme.colorScheme.surfaceContainerHigh

        Box(modifier = Modifier.fillMaxSize()) {
            if (mode == MODE_NORMAL) {
                val concise = uiState.conciseCaption
                val hasFocus = uiState.hasFocus
                val idle = uiState.idleDimmed
                val activeEdge = uiState.activeResizeEdge

                Canvas(modifier = Modifier.fillMaxSize()) {
                    if (!concise) {
                        val barTop = (topPx - headerBarHeightPx).toFloat()
                        val outerPath = Path().apply {
                            addRoundRect(
                                RoundRect(
                                    rect = ComposeRect(
                                        leftPx.toFloat(),
                                        barTop,
                                        rightPx.toFloat(),
                                        topPx + cardRadiusPx + 2.dp.toPx(),
                                    ),
                                    topLeft = CornerRadius(cardRadiusPx, cardRadiusPx),
                                    topRight = CornerRadius(cardRadiusPx, cardRadiusPx),
                                    bottomRight = CornerRadius.Zero,
                                    bottomLeft = CornerRadius.Zero,
                                )
                            )
                        }
                        val cutoutPath = Path().apply {
                            addRoundRect(
                                RoundRect(
                                    rect = ComposeRect(
                                        leftPx.toFloat(),
                                        topPx.toFloat(),
                                        rightPx.toFloat(),
                                        topPx + cardRadiusPx * 2f + 8.dp.toPx(),
                                    ),
                                    cornerRadius = CornerRadius(cardRadiusPx, cardRadiusPx),
                                )
                            )
                        }
                        val capPath = Path.combine(PathOperation.Difference, outerPath, cutoutPath)
                        drawPath(path = capPath, color = headerCapColor)
                    }

                    val activeLeft = activeEdge == RESIZE_CORNER_LEFT
                    val activeRight = activeEdge == RESIZE_CORNER_RIGHT
                    val anyResize = activeEdge != RESIZE_NONE
                    val baseAlpha = if (!hasFocus) 0.20f else if (idle) 0.28f else 0.54f
                    val leftAlpha = if (activeLeft) 0.98f else if (anyResize) 0.62f else baseAlpha
                    val rightAlpha = if (activeRight) 0.98f else if (anyResize) 0.62f else baseAlpha

                    val offL = (if (activeLeft) 5.8.dp else 4.2.dp).toPx()
                    val offR = (if (activeRight) 5.8.dp else 4.2.dp).toPx()
                    val radL = cardRadiusPx + offL
                    val radR = cardRadiusPx + offR
                    val strokeL = (if (activeLeft) 4.6.dp else 3.4.dp).toPx()
                    val strokeR = (if (activeRight) 4.6.dp else 3.4.dp).toPx()
                    val haloPad = 1.8.dp.toPx()

                    val rTopLeft = Offset(rightPx + offR - radR * 2f, bottomPx + offR - radR * 2f)
                    val rSize = Size(radR * 2f, radR * 2f)
                    drawArc(
                        color = Color.Black.copy(alpha = (rightAlpha * 0.45f).coerceIn(0f, 1f)),
                        startAngle = 10f,
                        sweepAngle = 70f,
                        useCenter = false,
                        topLeft = rTopLeft,
                        size = rSize,
                        style = Stroke(width = strokeR + haloPad, cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = Color.White.copy(alpha = rightAlpha.coerceIn(0f, 1f)),
                        startAngle = 10f,
                        sweepAngle = 70f,
                        useCenter = false,
                        topLeft = rTopLeft,
                        size = rSize,
                        style = Stroke(width = strokeR, cap = StrokeCap.Round),
                    )

                    val lTopLeft = Offset(leftPx - offL, bottomPx + offL - radL * 2f)
                    val lSize = Size(radL * 2f, radL * 2f)
                    drawArc(
                        color = Color.Black.copy(alpha = (leftAlpha * 0.45f).coerceIn(0f, 1f)),
                        startAngle = 100f,
                        sweepAngle = 70f,
                        useCenter = false,
                        topLeft = lTopLeft,
                        size = lSize,
                        style = Stroke(width = strokeL + haloPad, cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = Color.White.copy(alpha = leftAlpha.coerceIn(0f, 1f)),
                        startAngle = 100f,
                        sweepAngle = 70f,
                        useCenter = false,
                        topLeft = lTopLeft,
                        size = lSize,
                        style = Stroke(width = strokeL, cap = StrokeCap.Round),
                    )
                }

                val barColor = if (concise) {
                    val base = if (uiState.activeDragHandle) Color(0xFFDADADA) else Color(0xFFA6A6A6)
                    base.copy(alpha = if (hasFocus) 1.0f else 0.40f)
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = if (hasFocus) 0.72f else 0.38f)
                }
                val barW = 38.dp
                val barH = 3.6.dp
                val barHalfWPx = with(composeDensity) { (barW / 2).roundToPx() }
                val barY = if (concise) {
                    topPx + dp(11f)
                } else {
                    topPx - headerBarHeightPx + (headerBarHeightPx - dp(3.6f)) / 2
                }

                Box(
                    modifier = Modifier
                        .offset { IntOffset(cxPx - barHalfWPx, barY) }
                        .size(width = barW, height = barH)
                        .clip(CircleShape)
                        .background(barColor),
                )

                if (!concise) {
                    val barTop = topPx - headerBarHeightPx
                    uiState.appIconBitmap?.let { iconBmp ->
                        Image(
                            bitmap = iconBmp,
                            contentDescription = null,
                            modifier = Modifier
                                .offset {
                                    IntOffset(
                                        leftPx + dp(12f),
                                        barTop + (headerBarHeightPx - dp(18f)) / 2,
                                    )
                                }
                                .size(18.dp)
                                .clip(RoundedCornerShape(5.dp)),
                        )
                    }

                    val btnsW = dp(94f)
                    Row(
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    rightPx - btnsW,
                                    barTop + (headerBarHeightPx - dp(28f)) / 2,
                                )
                            }
                            .width(94.dp)
                            .height(28.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        HeaderCircleIconButton(ShellR.drawable.desktop_mode_ic_handle_menu_floating) {
                            performHapticTick()
                            shellExecutor.execute(callbacks::onActionMini)
                        }
                        HeaderCircleIconButton(ShellR.drawable.desktop_mode_ic_handle_menu_fullscreen) {
                            performHapticTick()
                            shellExecutor.execute(callbacks::onActionFullscreen)
                        }
                        HeaderCircleIconButton(ShellR.drawable.desktop_mode_ic_handle_menu_close) {
                            performHapticTick()
                            shellExecutor.execute(callbacks::onActionClose)
                        }
                    }
                }

                val menuLeft = cxPx - dp(MENU_WIDTH_DP) / 2
                val menuTop = if (concise) topPx + dp(22f) else topPx + dp(4f)
                Box(modifier = Modifier.offset { IntOffset(menuLeft, menuTop) }) {
                    AnimatedVisibility(
                        visible = uiState.menuExpanded,
                        enter = fadeIn(tween(130)) + scaleIn(
                            animationSpec = spring(dampingRatio = 0.84f, stiffness = 540f),
                            initialScale = 0.90f,
                            transformOrigin = TransformOrigin(0.5f, 0f),
                        ),
                        exit = fadeOut(tween(100)) + scaleOut(
                            animationSpec = tween(100),
                            targetScale = 0.92f,
                            transformOrigin = TransformOrigin(0.5f, 0f),
                        ),
                    ) {
                        DropdownMenuCard()
                    }
                }
            }

            if (mode == MODE_STASHED_LEFT || mode == MODE_STASHED_RIGHT) {
                val isLeft = mode == MODE_STASHED_LEFT
                val visibleWPx = dp(STASH_TAB_WIDTH_DP)
                val overhangPx = dp(STASH_BEZEL_OVERHANG_DP)
                val tabHPx = dp(STASH_TAB_HEIGHT_DP)
                val tabX = if (isLeft) rightPx - overhangPx else leftPx - visibleWPx
                val tabY = topPx + (visHPx - tabHPx) / 2
                StashEdgeTab(
                    isLeftSide = isLeft,
                    appIcon = uiState.appIconBitmap,
                    modifier = Modifier.offset { IntOffset(tabX, tabY) },
                )
            }
        }
    }

    @Composable
    private fun HeaderCircleIconButton(iconRes: Int, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }

    @Composable
    private fun WindowlessBlurSurface(
        shape: RoundedCornerShape,
        topStart: Dp,
        topEnd: Dp,
        bottomStart: Dp,
        bottomEnd: Dp,
        fallbackElevation: Dp,
        fallbackAlpha: Float = 1.0f,
        modifier: Modifier = Modifier,
        content: @Composable () -> Unit,
    ) {
        val context = LocalContext.current
        val hostView = LocalView.current
        val density = LocalDensity.current
        val axBlur = rememberAxBlurEnabled()
        val liveHwBlur = remember(context) {
            mutableStateOf(isLiveCrossWindowBlurActive(context))
        }
        DisposableEffect(context) {
            val refresh = { liveHwBlur.value = isLiveCrossWindowBlurActive(context) }
            refresh()
            val observer = object : android.database.ContentObserver(uiHandler) {
                override fun onChange(selfChange: Boolean) {
                    refresh()
                }
            }
            val cr = context.contentResolver
            runCatching {
                cr.registerContentObserver(
                    android.provider.Settings.Global.getUriFor(android.provider.Settings.Global.DISABLE_WINDOW_BLURS),
                    false,
                    observer,
                )
                cr.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(AxBlurConfig.KEY_SYSTEM_BLUR_RADIUS_PCT),
                    false,
                    observer,
                )
            }
            val wm = context.getSystemService(WindowManager::class.java)
            val consumer = java.util.function.Consumer<Boolean> { refresh() }
            runCatching { wm?.addCrossWindowBlurEnabledListener(context.mainExecutor, consumer) }
            onDispose {
                runCatching { cr.unregisterContentObserver(observer) }
                runCatching { wm?.removeCrossWindowBlurEnabledListener(consumer) }
            }
        }
        val blurActive = axBlur && liveHwBlur.value && isLiveCrossWindowBlurActive(context)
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

        val tintArgb = AxBlurSurfaceDefaults.tintColor().toArgb()
        val fallbackColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = fallbackAlpha)
        val tlPx = with(density) { topStart.toPx() }
        val trPx = with(density) { topEnd.toPx() }
        val blPx = with(density) { bottomStart.toPx() }
        val brPx = with(density) { bottomEnd.toPx() }

        val shadowMod = if (!blurActive && fallbackElevation > 0.dp) {
            Modifier.shadow(elevation = fallbackElevation, shape = shape, clip = false)
        } else {
            Modifier
        }

        Box(
            modifier = modifier
                .then(shadowMod)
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
                        val radiusPx = AxBlurConfig.getSystemBlurRadiusPx(context).roundToInt()
                        if (drawable != null && radiusPx > 0) {
                            drawable.setVisible(true, false)
                            drawable.setBlurRadius(radiusPx)
                            drawable.alpha = 255
                            drawable.setColor(tintArgb)
                            drawable.setCornerRadius(tlPx, trPx, blPx, brPx)
                            drawable.setBounds(0, 0, w, h)
                            drawIntoCanvas { canvas ->
                                drawable.draw(canvas.nativeCanvas)
                            }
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
                    width = 0.8.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.42f),
                    shape = shape,
                ),
        ) {
            content()
        }
    }

    @Composable
    private fun DropdownMenuCard() {
        val r = 20.dp
        val shape = RoundedCornerShape(r)
        WindowlessBlurSurface(
            shape = shape,
            topStart = r,
            topEnd = r,
            bottomStart = r,
            bottomEnd = r,
            fallbackElevation = 10.dp,
            modifier = Modifier.width(MENU_WIDTH_DP.dp),
        ) {
            Column(modifier = Modifier.padding(6.dp)) {
                MenuActionRow(
                    iconRes = ShellR.drawable.desktop_mode_ic_handle_menu_splitscreen,
                    label = "Split screen",
                ) {
                    closeMenuAndRun(callbacks::onActionSplit)
                }
                MenuActionRow(
                    iconRes = ShellR.drawable.desktop_mode_ic_handle_menu_floating,
                    label = "Mini window",
                ) {
                    closeMenuAndRun(callbacks::onActionMini)
                }
                MenuActionRow(
                    iconRes = ShellR.drawable.desktop_mode_ic_handle_menu_fullscreen,
                    label = "Full screen",
                ) {
                    closeMenuAndRun(callbacks::onActionFullscreen)
                }
                MenuActionRow(
                    iconRes = ShellR.drawable.desktop_mode_header_ic_minimize,
                    label = "Minimize",
                ) {
                    closeMenuAndRun(callbacks::onActionBubble)
                }
                MenuActionRow(
                    iconRes = ShellR.drawable.desktop_mode_ic_handle_menu_close,
                    label = "Close",
                ) {
                    closeMenuAndRun(callbacks::onActionClose)
                }
            }
        }
    }

    private fun closeMenuAndRun(action: () -> Unit) {
        performHapticTick()
        uiState.menuExpanded = false
        syncTouchRegionOnUi()
        shellExecutor.execute(action)
    }

    @Composable
    private fun MenuActionRow(iconRes: Int, label: String, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
        }
    }

    @Composable
    private fun StashEdgeTab(
        isLeftSide: Boolean,
        appIcon: ImageBitmap?,
        modifier: Modifier = Modifier,
    ) {
        val r = STASH_BEZEL_OVERHANG_DP.dp
        val shape = RoundedCornerShape(r)
        val chevronColor = MaterialTheme.colorScheme.onSurface
        val totalWidthDp = (STASH_TAB_WIDTH_DP + STASH_BEZEL_OVERHANG_DP).dp
        val innerPadModifier = if (isLeftSide) {
            Modifier.padding(start = r)
        } else {
            Modifier.padding(end = r)
        }

        WindowlessBlurSurface(
            shape = shape,
            topStart = r,
            topEnd = r,
            bottomStart = r,
            bottomEnd = r,
            fallbackElevation = 6.dp,
            modifier = modifier.size(width = totalWidthDp, height = STASH_TAB_HEIGHT_DP.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(innerPadModifier),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                if (appIcon != null) {
                    Image(
                        bitmap = appIcon,
                        contentDescription = null,
                        modifier = Modifier
                            .size(19.dp)
                            .clip(RoundedCornerShape(5.5.dp)),
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                }
                Canvas(modifier = Modifier.size(12.dp)) {
                    val cx = size.width * 0.5f
                    val cy = size.height * 0.5f
                    val arm = 4.4.dp.toPx()
                    val dx = if (isLeftSide) 2.1.dp.toPx() else -2.1.dp.toPx()
                    val p = Path().apply {
                        moveTo(cx - dx, cy - arm)
                        lineTo(cx + dx, cy)
                        lineTo(cx - dx, cy + arm)
                    }
                    drawPath(
                        path = p,
                        color = chevronColor,
                        style = Stroke(
                            width = 2.1.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        ),
                    )
                }
            }
        }
    }

    private fun isLiveCrossWindowBlurActive(ctx: Context): Boolean {
        if (android.os.SystemProperties.getBoolean("persist.sysui.disableBlur", false)) return false
        val wm = ctx.getSystemService(WindowManager::class.java)
        if (wm?.isCrossWindowBlurEnabled == false) return false
        val defaultEnabled = android.os.SystemProperties.getBoolean("ro.custom.blur.enable", true)
        val defaultDisabled = if (defaultEnabled) 0 else 1
        val globalDisabled = runCatching {
            android.provider.Settings.Global.getInt(
                ctx.contentResolver,
                android.provider.Settings.Global.DISABLE_WINDOW_BLURS,
                defaultDisabled,
            ) != 0
        }.getOrDefault(defaultDisabled != 0)
        if (globalDisabled) return false
        return AxBlurConfig.getSystemBlurRadiusPx(ctx) >= 1f
    }

    companion object {
        private const val TAG = "AxFlexibleDecorWM"

        const val MODE_NORMAL = 0
        const val MODE_MINI = 1
        const val MODE_STASHED_LEFT = 2
        const val MODE_STASHED_RIGHT = 3
        const val MODE_HIDDEN = 4

        const val RESIZE_NONE = 0
        const val RESIZE_CORNER_LEFT = 1
        const val RESIZE_CORNER_RIGHT = 2
        const val RESIZE_EDGE_BOTTOM = 3
        const val RESIZE_EDGE_LEFT = 4
        const val RESIZE_EDGE_RIGHT = 5

        const val OUTER_PAD_DP = 36.0f
        const val HEADER_BAR_HEIGHT_DP = 32.0f

        private const val MENU_WIDTH_DP = 174.0f
        private const val MENU_HEIGHT_DP = 212.0f
        private const val STASH_TAB_WIDTH_DP = 30.0f
        private const val STASH_BEZEL_OVERHANG_DP = 16.0f
        private const val STASH_TAB_HEIGHT_DP = 76.0f

        private const val CORNER_OUTSIDE_DP = 24.0f
        private const val CORNER_ARM_SPAN_DP = 24.0f
        private const val CORNER_RIM_INSIDE_DP = 5.0f
        private const val CORNER_APEX_INSIDE_DP = 10.0f
        private const val SIDE_OUTSIDE_DP = 16.0f
        private const val SIDE_INSIDE_DP = 4.0f
        private const val IDLE_FADE_DELAY_MS = 3000L

        private const val HIT_NONE = 0
        private const val HIT_DRAG_HANDLE = 1
        private const val HIT_RESIZE_CORNER_LEFT = 2
        private const val HIT_RESIZE_CORNER_RIGHT = 3
        private const val HIT_RESIZE_BOTTOM = 4
        private const val HIT_RESIZE_LEFT = 5
        private const val HIT_RESIZE_RIGHT = 6
        private const val HIT_MINI_CARD = 7
        private const val HIT_STASH_TAB = 8

        fun create(
            context: Context,
            configuration: Configuration,
            uiHandler: Handler,
            shellExecutor: ShellExecutor,
            rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
            displayId: Int,
            callbacks: ChromeCallbacks,
        ): AxFlexibleDecorWindowManager {
            val builder = SurfaceControl.Builder()
                .setContainerLayer()
                .setName("AxFlexibleDecor")
                .setCallsite("AxFlexibleDecorWM#create")
            rootTdaOrganizer.attachToDisplayArea(displayId, builder)
            val decorLeash = builder.build()
            return AxFlexibleDecorWindowManager(
                context = context,
                configuration = configuration,
                uiHandler = uiHandler,
                shellExecutor = shellExecutor,
                leash = decorLeash,
                callbacks = callbacks,
            )
        }
    }
}
