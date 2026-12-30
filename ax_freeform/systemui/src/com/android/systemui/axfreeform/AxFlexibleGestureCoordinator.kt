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
import android.graphics.Rect
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.AxFreeformWindowingHelper
import android.view.Display
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class AxFlexibleGestureCoordinator(
    context: Context,
    private val overlayManager: AxFlexibleOverlayWindowManager,
    private val callbacks: ActionCallbacks,
) {

    interface ActionCallbacks {
        fun onRequestMaximize(session: AxFlexibleWindowSession)
        fun onRequestFocus(session: AxFlexibleWindowSession)
        fun onSyncTaskFocusable(session: AxFlexibleWindowSession, focusable: Boolean)
        fun onVisualTargetChanged(
            session: AxFlexibleWindowSession,
            targetBounds: Rect,
            targetScale: Float,
        )
        fun onVisualStateSettled(session: AxFlexibleWindowSession)
        fun resolveStashTargetY(
            session: AxFlexibleWindowSession,
            side: Int,
            desiredY: Float,
            minTop: Int,
            maxTop: Int,
        ): Float
    }

    var screenW: Int = 1080
        private set
    var screenH: Int = 2400
        private set
    var densityDpi: Int = DisplayMetrics.DENSITY_XHIGH
        private set
    var density: Float = 3.0f
        private set
    private var topInsetPx: Int = 0
    private var bottomInsetPx: Int = 0

    init {
        val dm = context.resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        densityDpi = dm.densityDpi
        density = dm.density
    }

    fun updateDisplayMetrics(
        display: Display,
        widthPx: Int,
        heightPx: Int,
        dpi: Int,
        topInset: Int,
        bottomInset: Int,
    ) {
        screenW = max(1, widthPx)
        screenH = max(1, heightPx)
        densityDpi = dpi
        density = dpi / DisplayMetrics.DENSITY_DEFAULT.toFloat()
        topInsetPx = topInset
        bottomInsetPx = bottomInset
        overlayManager.ensureInitialized(display, screenW, screenH)
    }

    private fun dp(v: Float): Int = (v * density).roundToInt()

    fun computeInitialNormalScale(logicalBounds: Rect, landscapeApp: Boolean): Float {
        val preferred = AxFreeformWindowingHelper.getDefaultNormalScale(
            screenW,
            screenH,
            landscapeApp,
        )
        val usableW = max(dp(220f), screenW - dp(28f))
        val usableH = max(dp(240f), screenH - topInsetPx - bottomInsetPx - dp(44f))
        val maxByW = (usableW * 0.88f) / max(1, logicalBounds.width())
        val maxByH = (usableH * 0.86f) / max(1, logicalBounds.height())
        return max(0.36f, min(preferred, min(maxByW, maxByH)))
    }

    private var activeDragStartRawY = 0f

    fun onDragStart(s: AxFlexibleWindowSession, rawX: Float, rawY: Float) {
        s.lastInteractionUptimeMs = SystemClock.uptimeMillis()
        activeDragStartRawY = rawY
        s.dragTargetX = s.currentX
        s.dragTargetY = s.currentY
        s.dragPreviewMode = AxFlexibleOverlayWindowManager.PREVIEW_NONE
        val mini = s.state == AxFlexibleWindowSession.STATE_MINI
        s.physics.beginDrag(s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, mini)
    }

    fun onDragMove(s: AxFlexibleWindowSession, rawX: Float, rawY: Float, dx: Float, dy: Float) {
        s.dragTargetX += dx
        s.dragTargetY += dy
        val mini = s.state == AxFlexibleWindowSession.STATE_MINI
        s.physics.updateDragTarget(s.dragTargetX, s.dragTargetY, mini)

        if (mini) {
            if (s.dragPreviewMode != AxFlexibleOverlayWindowManager.PREVIEW_NONE) {
                s.dragPreviewMode = AxFlexibleOverlayWindowManager.PREVIEW_NONE
                overlayManager.hidePreview()
            }
            return
        }

        val isLandscapeDisplay = screenW > screenH
        val topCornerThreshold = if (isLandscapeDisplay) {
            max(topInsetPx + dp(10f), dp(40f))
        } else {
            max(topInsetPx + dp(20f), dp(54f))
        }
        val topFullThreshold = max(topInsetPx + dp(8f), dp(38f))
        val bottomThreshold = if (isLandscapeDisplay) {
            screenH - max(bottomInsetPx + dp(14f), dp(36f))
        } else {
            screenH - max(bottomInsetPx + dp(22f), dp(54f))
        }
        val draggedUpward = rawY < activeDragStartRawY - dp(24f)
        val draggedDownward = rawY > activeDragStartRawY + dp(32f)

        val inTopCornerMiniZone = rawY <= topCornerThreshold && draggedUpward &&
            (rawX < screenW * 0.22f || rawX > screenW * 0.78f)
        val inTopMiddleFullZone = !isLandscapeDisplay &&
            rawY <= topFullThreshold && draggedUpward &&
            rawX >= screenW * 0.25f && rawX <= screenW * 0.75f
        val inBottomMiddleFullZone = rawY >= bottomThreshold && draggedDownward &&
            rawX >= screenW * 0.22f && rawX <= screenW * 0.78f

        var nextPreview = AxFlexibleOverlayWindowManager.PREVIEW_NONE
        if (inTopCornerMiniZone) {
            nextPreview = AxFlexibleOverlayWindowManager.PREVIEW_MINI
            s.miniCornerIndex = if (rawX < screenW * 0.5f) 0 else 1
        } else if (inTopMiddleFullZone || inBottomMiddleFullZone) {
            nextPreview = AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN
        }

        if (nextPreview != s.dragPreviewMode) {
            s.dragPreviewMode = nextPreview
            when (nextPreview) {
                AxFlexibleOverlayWindowManager.PREVIEW_NONE -> overlayManager.hidePreview()
                AxFlexibleOverlayWindowManager.PREVIEW_MINI -> {
                    s.decorManager.performHapticTick()
                    val miniTarget = computeMiniCornerBounds(s, s.miniCornerIndex)
                    overlayManager.showPreview(
                        AxFlexibleOverlayWindowManager.PREVIEW_MINI,
                        s.visualBounds,
                        miniTarget,
                        s.rootLeash,
                    )
                }
                AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN -> {
                    s.decorManager.performHapticTick()
                    overlayManager.showPreview(
                        AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN,
                        s.visualBounds,
                        Rect(0, 0, screenW, screenH),
                        s.rootLeash,
                    )
                }
            }
        }
    }

    fun onDragEnd(s: AxFlexibleWindowSession, rawX: Float, rawY: Float, vx: Float, vy: Float) {
        overlayManager.hidePreview()
        val previewMode = s.dragPreviewMode
        s.dragPreviewMode = AxFlexibleOverlayWindowManager.PREVIEW_NONE

        if (s.state == AxFlexibleWindowSession.STATE_NORMAL) {
            if (previewMode == AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN) {
                s.decorManager.performHapticTick()
                callbacks.onRequestMaximize(s)
                return
            }
            if (previewMode == AxFlexibleOverlayWindowManager.PREVIEW_MINI) {
                enterMiniWindow(s, s.miniCornerIndex)
                return
            }
        }

        val visW = s.visualWidth
        val visH = s.visualHeight
        val projectedX = s.currentX + vx * 0.055f
        val pushedLeft = s.currentX < -visW * STASH_OFFSCREEN_FRACTION ||
            (s.currentX < dp(4f) && vx < -STASH_FLING_VX_THRESHOLD)
        val pushedRight = (s.currentX + visW) > (screenW + visW * STASH_OFFSCREEN_FRACTION) ||
            ((s.currentX + visW) > (screenW - dp(4f)) && vx > STASH_FLING_VX_THRESHOLD)

        if (pushedLeft) {
            stashSession(s, -1, vx, vy)
            return
        }
        if (pushedRight) {
            stashSession(s, 1, vx, vy)
            return
        }

        if (s.state == AxFlexibleWindowSession.STATE_MINI) {
            val projectedY = s.currentY + vy * 0.07f
            val corner = pickNearestCorner(projectedX + visW * 0.5f, projectedY + visH * 0.5f)
            s.miniCornerIndex = corner
            val cornerRect = computeMiniCornerBounds(s, corner)
            s.physics.animateTo(
                s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
                true,
                cornerRect.left.toFloat(), cornerRect.top.toFloat(),
                s.currentScale, s.currentCropLogicalH, 1.0f,
                vx, vy,
                AxFlexiblePhysicsEngine.SETTLE_EDGE_STIFFNESS,
                AxFlexiblePhysicsEngine.SETTLE_EDGE_DAMPING,
                null,
                Runnable { callbacks.onVisualStateSettled(s) },
            )
            return
        }

        val margin = dp(SAFE_MARGIN_DP)
        val minTop = max(topInsetPx + margin / 2, dp(32f)) + s.headerTopExtraPx
        val bottomSafe = max(bottomInsetPx + margin, dp(22f))
        val maxTop = max(minTop, screenH - bottomSafe - visH)
        val minLeft = margin
        val maxLeft = max(minLeft, screenW - visW - margin)

        val clampedX = max(minLeft.toFloat(), min(maxLeft.toFloat(), s.currentX + vx * 0.045f))
        val clampedY = max(minTop.toFloat(), min(maxTop.toFloat(), s.currentY + vy * 0.045f))
        s.savedNormalBounds.set(
            clampedX.roundToInt(),
            clampedY.roundToInt(),
            clampedX.roundToInt() + visW,
            clampedY.roundToInt() + visH,
        )
        s.savedNormalScale = s.currentScale
        s.savedNormalCropLogicalH = s.currentCropLogicalH

        s.physics.animateTo(
            s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
            true,
            clampedX, clampedY, s.currentScale, s.currentCropLogicalH, 1.0f,
            vx, vy,
            AxFlexiblePhysicsEngine.SETTLE_EDGE_STIFFNESS,
            AxFlexiblePhysicsEngine.SETTLE_EDGE_DAMPING,
            null,
            Runnable { callbacks.onVisualStateSettled(s) },
        )
    }

    fun onResizeStart(s: AxFlexibleWindowSession, resizeEdge: Int, rawX: Float, rawY: Float) {
        s.lastInteractionUptimeMs = SystemClock.uptimeMillis()
        s.resizeStartScale = s.currentScale
        s.resizeStartCropLogicalH = s.currentCropLogicalH
        s.resizeStartVisualBounds.set(s.visualBounds)
        s.dragPreviewMode = AxFlexibleOverlayWindowManager.PREVIEW_NONE
        s.lastBackingHeightExpandUptimeMs = 0L
    }

    fun onResizeMove(
        s: AxFlexibleWindowSession,
        resizeEdge: Int,
        rawX: Float,
        rawY: Float,
        totalDx: Float,
        totalDy: Float,
    ) {
        val startW = max(1, s.resizeStartVisualBounds.width())
        val startH = max(1, s.resizeStartVisualBounds.height())
        var rawVisW = startW.toFloat()
        var rawVisH = startH.toFloat()

        when (resizeEdge) {
            AxFlexibleDecorWindowManager.RESIZE_CORNER_RIGHT -> {
                rawVisW = startW + totalDx
                rawVisH = startH + totalDy
            }
            AxFlexibleDecorWindowManager.RESIZE_CORNER_LEFT -> {
                rawVisW = startW - totalDx
                rawVisH = startH + totalDy
            }
            AxFlexibleDecorWindowManager.RESIZE_EDGE_RIGHT -> rawVisW = startW + totalDx
            AxFlexibleDecorWindowManager.RESIZE_EDGE_LEFT -> rawVisW = startW - totalDx
            AxFlexibleDecorWindowManager.RESIZE_EDGE_BOTTOM -> rawVisH = startH + totalDy
        }

        val minNormalW = dp(MIN_NORMAL_WIDTH_DP).toFloat()
        val maxNormalW = max(minNormalW + dp(40f), screenW * 0.90f)
        val dampMinW = dp(DAMP_MIN_WIDTH_DP).toFloat()
        val dampMaxW = screenW * 0.985f

        val minNormalH = dp(MIN_NORMAL_HEIGHT_DP).toFloat()
        val maxNormalH = max(
            minNormalH + dp(60f),
            (screenH - topInsetPx - bottomInsetPx - dp(24f)) * 0.90f,
        )
        val dampMinH = dp(DAMP_MIN_HEIGHT_DP).toFloat()
        val dampMaxH = (screenH - topInsetPx) * 0.98f

        val dampedVisW = AxFlexiblePhysicsEngine.computeDampedValue(
            rawVisW, minNormalW, maxNormalW, dampMinW, dampMaxW,
        )
        val dampedVisH = AxFlexiblePhysicsEngine.computeDampedValue(
            rawVisH, minNormalH, maxNormalH, dampMinH, dampMaxH,
        )

        val baseLogicalW = max(1, s.baseLogicalWidth)
        val newScale = max(0.14f, dampedVisW / baseLogicalW)
        val newCropLogicalH = max(160f, dampedVisH / newScale)

        val now = SystemClock.uptimeMillis()
        if (newCropLogicalH > s.logicalBounds.height() + 24f &&
            now - s.lastBackingHeightExpandUptimeMs > 90L
        ) {
            s.lastBackingHeightExpandUptimeMs = now
            s.commitLogicalCropHeightToTask((newCropLogicalH + 96f).roundToInt())
        }

        val anchorLeftEdge = resizeEdge == AxFlexibleDecorWindowManager.RESIZE_CORNER_RIGHT ||
            resizeEdge == AxFlexibleDecorWindowManager.RESIZE_EDGE_RIGHT
        val anchorRightEdge = resizeEdge == AxFlexibleDecorWindowManager.RESIZE_CORNER_LEFT ||
            resizeEdge == AxFlexibleDecorWindowManager.RESIZE_EDGE_LEFT

        val newX = when {
            anchorLeftEdge -> s.resizeStartVisualBounds.left.toFloat()
            anchorRightEdge -> s.resizeStartVisualBounds.right - dampedVisW
            else -> s.resizeStartVisualBounds.centerX() - dampedVisW * 0.5f
        }
        val newY = s.resizeStartVisualBounds.top.toFloat()

        s.physics.updateLiveResize(newX, newY, newScale, newCropLogicalH)

        val isCorner = resizeEdge == AxFlexibleDecorWindowManager.RESIZE_CORNER_LEFT ||
            resizeEdge == AxFlexibleDecorWindowManager.RESIZE_CORNER_RIGHT
        val alreadyMiniPreview = s.dragPreviewMode == AxFlexibleOverlayWindowManager.PREVIEW_MINI
        val miniWThresh = dp(if (alreadyMiniPreview) ENTER_MINI_FROM_RESIZE_WIDTH_DP + 8f else ENTER_MINI_FROM_RESIZE_WIDTH_DP)
        val miniHThresh = dp(if (alreadyMiniPreview) ENTER_MINI_FROM_RESIZE_HEIGHT_DP + 10f else ENTER_MINI_FROM_RESIZE_HEIGHT_DP)
        val deepMiniPull = when (resizeEdge) {
            AxFlexibleDecorWindowManager.RESIZE_CORNER_LEFT,
            AxFlexibleDecorWindowManager.RESIZE_CORNER_RIGHT ->
                (dampedVisW <= miniWThresh || dampedVisH <= miniHThresh) &&
                    dampedVisW <= dp(200f) && dampedVisH <= dp(245f)
            AxFlexibleDecorWindowManager.RESIZE_EDGE_BOTTOM ->
                dampedVisH <= miniHThresh && dampedVisW <= dp(285f)
            AxFlexibleDecorWindowManager.RESIZE_EDGE_LEFT,
            AxFlexibleDecorWindowManager.RESIZE_EDGE_RIGHT ->
                dampedVisW <= miniWThresh && dampedVisH <= dp(310f)
            else -> false
        }
        val deepFullscreenPull = dampedVisW >= screenW * 0.94f && dampedVisH >= maxNormalH * 1.03f

        var nextPreview = AxFlexibleOverlayWindowManager.PREVIEW_NONE
        if (deepFullscreenPull) {
            nextPreview = AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN
        } else if (deepMiniPull) {
            nextPreview = AxFlexibleOverlayWindowManager.PREVIEW_MINI
            val preferRight = when (resizeEdge) {
                AxFlexibleDecorWindowManager.RESIZE_CORNER_LEFT,
                AxFlexibleDecorWindowManager.RESIZE_EDGE_LEFT -> true
                AxFlexibleDecorWindowManager.RESIZE_CORNER_RIGHT,
                AxFlexibleDecorWindowManager.RESIZE_EDGE_RIGHT -> false
                else -> s.visualBounds.centerX() >= screenW * 0.5f
            }
            val preferBottom = s.visualBounds.centerY() >= screenH * 0.58f
            s.miniCornerIndex = if (preferBottom) (if (preferRight) 3 else 2) else (if (preferRight) 1 else 0)
        }

        if (nextPreview != s.dragPreviewMode) {
            s.dragPreviewMode = nextPreview
            when (nextPreview) {
                AxFlexibleOverlayWindowManager.PREVIEW_NONE -> overlayManager.hidePreview()
                AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN -> {
                    s.decorManager.performHapticTick()
                    overlayManager.showPreview(
                        AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN,
                        s.visualBounds,
                        Rect(0, 0, screenW, screenH),
                        s.rootLeash,
                    )
                }
                AxFlexibleOverlayWindowManager.PREVIEW_MINI -> {
                    s.decorManager.performHapticTick()
                    overlayManager.showPreview(
                        AxFlexibleOverlayWindowManager.PREVIEW_MINI,
                        s.visualBounds,
                        computeMiniCornerBounds(s, s.miniCornerIndex),
                        s.rootLeash,
                    )
                }
            }
        }
    }

    fun onResizeEnd(s: AxFlexibleWindowSession, resizeEdge: Int) {
        overlayManager.hidePreview()
        val preview = s.dragPreviewMode
        s.dragPreviewMode = AxFlexibleOverlayWindowManager.PREVIEW_NONE

        if (preview == AxFlexibleOverlayWindowManager.PREVIEW_FULLSCREEN) {
            s.decorManager.performHapticTick()
            callbacks.onRequestMaximize(s)
            return
        }
        if (preview == AxFlexibleOverlayWindowManager.PREVIEW_MINI) {
            s.savedNormalScale = max(0.42f, s.resizeStartScale)
            s.savedNormalCropLogicalH = max(240f, s.resizeStartCropLogicalH)
            s.savedNormalBounds.set(s.resizeStartVisualBounds)
            enterMiniWindow(s, s.miniCornerIndex)
            return
        }

        val minNormalW = dp(MIN_NORMAL_WIDTH_DP).toFloat()
        val maxNormalW = max(minNormalW + dp(40f), screenW * 0.90f)
        val minNormalH = dp(MIN_NORMAL_HEIGHT_DP).toFloat()
        val maxNormalH = max(
            minNormalH + dp(60f),
            (screenH - topInsetPx - bottomInsetPx - dp(24f)) * 0.90f,
        )

        val curVisW = s.baseLogicalWidth * s.currentScale
        val curVisH = s.currentCropLogicalH * s.currentScale
        val settledVisW = max(minNormalW, min(maxNormalW, curVisW))
        val settledVisH = max(minNormalH, min(maxNormalH, curVisH))

        val settledScale = settledVisW / max(1, s.baseLogicalWidth)
        val settledCropLogicalH = settledVisH / max(0.10f, settledScale)

        val margin = dp(SAFE_MARGIN_DP)
        val minTop = max(topInsetPx + margin / 2, dp(32f)) + s.headerTopExtraPx
        val visWInt = settledVisW.roundToInt()
        val visHInt = settledVisH.roundToInt()

        var targetX = when (resizeEdge) {
            AxFlexibleDecorWindowManager.RESIZE_CORNER_LEFT,
            AxFlexibleDecorWindowManager.RESIZE_EDGE_LEFT ->
                (s.visualBounds.right - visWInt).toFloat()
            AxFlexibleDecorWindowManager.RESIZE_CORNER_RIGHT,
            AxFlexibleDecorWindowManager.RESIZE_EDGE_RIGHT ->
                s.visualBounds.left.toFloat()
            else -> s.visualBounds.centerX() - settledVisW * 0.5f
        }
        targetX = max(margin.toFloat(), min(max(margin, screenW - visWInt - margin).toFloat(), targetX))
        val targetY = max(minTop.toFloat(), min(max(minTop, screenH - bottomInsetPx - dp(76f)).toFloat(), s.currentY))

        s.savedNormalScale = settledScale
        s.savedNormalCropLogicalH = settledCropLogicalH
        s.savedNormalBounds.set(
            targetX.roundToInt(),
            targetY.roundToInt(),
            targetX.roundToInt() + visWInt,
            targetY.roundToInt() + visHInt,
        )

        s.physics.animateTo(
            s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
            true,
            targetX, targetY, settledScale, settledCropLogicalH, 1.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.SCALE_SNAP_STIFFNESS,
            AxFlexiblePhysicsEngine.SCALE_SNAP_DAMPING,
            null,
            Runnable {
                s.commitLogicalCropHeightToTask(settledCropLogicalH.roundToInt())
                callbacks.onVisualStateSettled(s)
            },
        )
    }

    fun enterMiniWindow(s: AxFlexibleWindowSession, cornerIndex: Int) {
        if (s.state == AxFlexibleWindowSession.STATE_NORMAL) {
            s.savedNormalScale = max(0.38f, s.currentScale)
            s.savedNormalCropLogicalH = max(200f, s.currentCropLogicalH)
            s.savedNormalBounds.set(s.visualBounds)
        }
        s.state = AxFlexibleWindowSession.STATE_MINI
        s.stashedSide = 0
        s.miniCornerIndex = cornerIndex
        s.decorManager.dismissMenuIfNeeded()
        callbacks.onSyncTaskFocusable(s, false)
        s.decorManager.performHapticTick()

        val miniScale = AxFreeformWindowingHelper.getMiniScale(screenW, screenH)
        val minAllowedCropH = s.baseLogicalWidth * 0.85f
        val maxBackingH = max(minAllowedCropH, s.logicalBounds.height().toFloat())
        val miniCropH = s.currentCropLogicalH.coerceIn(minAllowedCropH, maxBackingH)
        val target = computeMiniCornerBounds(s, cornerIndex, miniScale, miniCropH)
        val fVisW = target.width()
        val fVisH = target.height()

        s.physics.animateTo(
            s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
            true,
            target.left.toFloat(), target.top.toFloat(), miniScale, miniCropH, 1.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.MODE_TO_MINI_STIFFNESS,
            AxFlexiblePhysicsEngine.MODE_TO_MINI_DAMPING,
            Runnable { s.syncChromeGeometryOnMain(fVisW, fVisH, s.visualCornerRadiusPx) },
            Runnable { callbacks.onVisualStateSettled(s) },
        )
    }

    fun restoreFromMini(s: AxFlexibleWindowSession) {
        s.state = AxFlexibleWindowSession.STATE_NORMAL
        s.stashedSide = 0
        callbacks.onRequestFocus(s)
        val margin = dp(SAFE_MARGIN_DP)
        val minTop = max(topInsetPx + margin / 2, dp(32f)) + s.headerTopExtraPx
        val bottomSafe = max(bottomInsetPx + margin, dp(22f))
        val maxAvailVisW = max(dp(200f), screenW - margin * 2)
        val maxAvailVisH = max(dp(200f), screenH - minTop - bottomSafe)

        val defaultScale = computeInitialNormalScale(s.logicalBounds, s.landscapeApp)
        var targetScale = if (s.savedNormalScale > 0.34f) s.savedNormalScale else defaultScale
        val refCropH = if (s.savedNormalCropLogicalH > 180f) {
            min(s.savedNormalCropLogicalH, s.defaultLogicalH)
        } else {
            s.defaultLogicalH
        }
        val maxFitScaleW = maxAvailVisW.toFloat() / max(1, s.baseLogicalWidth)
        val maxFitScaleH = maxAvailVisH.toFloat() / max(220f, refCropH)
        targetScale = if (screenW > screenH) {
            min(targetScale, min(defaultScale * 1.10f, min(maxFitScaleW, maxFitScaleH)))
        } else {
            min(targetScale, min(maxFitScaleW, max(defaultScale, maxFitScaleH)))
        }.coerceAtLeast(0.36f)

        var targetCropH = if (s.savedNormalCropLogicalH > 180f) {
            s.savedNormalCropLogicalH
        } else {
            s.defaultLogicalH
        }
        targetCropH = min(targetCropH, maxAvailVisH.toFloat() / max(0.10f, targetScale))
            .coerceAtLeast(220f)

        val visW = (s.baseLogicalWidth * targetScale).roundToInt()
        val visH = (targetCropH * targetScale).roundToInt()
        val maxLeft = max(margin, screenW - visW - margin)
        val maxTop = max(minTop, screenH - bottomSafe - visH)

        val tx: Float
        val ty: Float
        if (!s.savedNormalBounds.isEmpty) {
            tx = s.savedNormalBounds.left.coerceIn(margin, maxLeft).toFloat()
            ty = s.savedNormalBounds.top.coerceIn(minTop, maxTop).toFloat()
        } else {
            val def = AxFreeformWindowingHelper.computeScaledVisualBounds(
                screenW, screenH, densityDpi, s.logicalBounds, targetScale, 0,
            )
            tx = def.left.coerceIn(margin, maxLeft).toFloat()
            ty = def.top.coerceIn(minTop, maxTop).toFloat()
        }
        s.savedNormalScale = targetScale
        s.savedNormalCropLogicalH = targetCropH
        s.savedNormalBounds.set(
            tx.roundToInt(),
            ty.roundToInt(),
            tx.roundToInt() + visW,
            ty.roundToInt() + visH,
        )

        if (targetCropH > s.logicalBounds.height() + 4f) {
            s.commitLogicalCropHeightToTask(targetCropH.roundToInt())
        }

        s.physics.animateTo(
            s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
            true,
            tx, ty, targetScale, targetCropH, 1.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.MODE_TO_NORMAL_STIFFNESS,
            AxFlexiblePhysicsEngine.MODE_TO_NORMAL_DAMPING,
            Runnable { s.syncChromeGeometryOnMain(visW, visH, s.visualCornerRadiusPx) },
            Runnable {
                s.commitLogicalCropHeightToTask(targetCropH.roundToInt())
                callbacks.onVisualStateSettled(s)
            },
        )
    }

    fun stashSession(s: AxFlexibleWindowSession, side: Int, vx: Float, vy: Float) {
        if (s.state != AxFlexibleWindowSession.STATE_STASHED) {
            s.stateBeforeStash = s.state
        }
        s.state = AxFlexibleWindowSession.STATE_STASHED
        s.stashedSide = side
        s.decorManager.dismissMenuIfNeeded()
        callbacks.onSyncTaskFocusable(s, false)
        s.decorManager.performHapticTick()

        val visW = s.visualWidth
        val visH = s.visualHeight
        val targetX = if (side < 0) -visW.toFloat() else screenW.toFloat()
        val minTop = max(topInsetPx + dp(12f), dp(36f))
        val maxTop = max(minTop, screenH - bottomInsetPx - visH - dp(12f))
        val clampedY = max(minTop.toFloat(), min(maxTop.toFloat(), s.currentY))
        val targetY = callbacks.resolveStashTargetY(s, side, clampedY, minTop, maxTop)

        s.physics.animateTo(
            s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
            true,
            targetX, targetY, s.currentScale, s.currentCropLogicalH, 1.0f,
            vx, vy,
            AxFlexiblePhysicsEngine.SETTLE_EDGE_STIFFNESS,
            AxFlexiblePhysicsEngine.SETTLE_EDGE_DAMPING,
            Runnable { s.syncChromeGeometryOnMain(visW, visH, s.visualCornerRadiusPx) },
            Runnable { callbacks.onVisualStateSettled(s) },
        )
    }

    fun unstashSession(s: AxFlexibleWindowSession) {
        val restoreState = if (s.stateBeforeStash == AxFlexibleWindowSession.STATE_MINI) {
            AxFlexibleWindowSession.STATE_MINI
        } else {
            AxFlexibleWindowSession.STATE_NORMAL
        }
        val side = s.stashedSide
        s.state = restoreState
        s.stashedSide = 0

        val visW: Int
        val visH: Int
        val targetX: Float
        val targetY: Float
        val targetScale: Float
        val targetCropH: Float
        if (restoreState == AxFlexibleWindowSession.STATE_MINI) {
            val isBottom = s.miniCornerIndex >= 2
            s.miniCornerIndex = if (isBottom) {
                if (side > 0) 3 else 2
            } else {
                if (side > 0) 1 else 0
            }
            callbacks.onSyncTaskFocusable(s, false)
            val miniBounds = computeMiniCornerBounds(s, s.miniCornerIndex)
            visW = miniBounds.width()
            visH = miniBounds.height()
            targetX = miniBounds.left.toFloat()
            targetY = miniBounds.top.toFloat()
            targetScale = AxFreeformWindowingHelper.getMiniScale(screenW, screenH)
            targetCropH = s.currentCropLogicalH
        } else {
            callbacks.onRequestFocus(s)
            val margin = dp(SAFE_MARGIN_DP)
            val minTop = max(topInsetPx + margin / 2, dp(32f)) + s.headerTopExtraPx
            val bottomSafe = max(bottomInsetPx + margin, dp(22f))
            val maxAvailVisH = max(dp(200f), screenH - minTop - bottomSafe)
            val defScale = computeInitialNormalScale(s.logicalBounds, s.landscapeApp)
            targetScale = if (screenW > screenH) {
                min(max(0.36f, s.savedNormalScale), defScale * 1.10f)
            } else {
                max(0.36f, s.savedNormalScale)
            }
            val rawCrop = if (s.savedNormalCropLogicalH > 180f) s.savedNormalCropLogicalH else s.currentCropLogicalH
            targetCropH = min(rawCrop, maxAvailVisH.toFloat() / max(0.10f, targetScale)).coerceAtLeast(220f)
            visW = (s.baseLogicalWidth * targetScale).roundToInt()
            visH = (targetCropH * targetScale).roundToInt()
            targetX = if (side < 0) margin.toFloat() else max(margin, screenW - visW - margin).toFloat()
            val maxTop = max(minTop, screenH - bottomSafe - visH)
            targetY = max(minTop.toFloat(), min(maxTop.toFloat(), s.currentY))
        }

        s.physics.animateTo(
            s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
            true,
            targetX, targetY, targetScale, targetCropH, 1.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.MODE_TO_NORMAL_STIFFNESS,
            AxFlexiblePhysicsEngine.MODE_TO_NORMAL_DAMPING,
            Runnable { s.syncChromeGeometryOnMain(visW, visH, s.visualCornerRadiusPx) },
            Runnable { callbacks.onVisualStateSettled(s) },
        )
    }

    fun moveStashedVertically(s: AxFlexibleWindowSession, dy: Float) {
        val visH = s.visualHeight
        val minTop = max(topInsetPx + dp(12f), dp(36f))
        val maxTop = max(minTop, screenH - bottomInsetPx - visH - dp(12f))
        val targetY = max(minTop.toFloat(), min(maxTop.toFloat(), s.currentY + dy))
        s.physics.setImmediateState(s.currentX, targetY, s.currentScale, s.currentCropLogicalH, 1.0f)
    }

    fun onImeVisibilityChanged(s: AxFlexibleWindowSession, imeVisible: Boolean, imeTopOnScreen: Int) {
        if (s.state != AxFlexibleWindowSession.STATE_NORMAL) return
        val gapPx = dp(10f)
        if (imeVisible) {
            val scale = max(0.10f, s.currentScale)
            val baseCropH = if (s.imeShifted && s.cropLogicalHBeforeIme > 100f) {
                s.cropLogicalHBeforeIme
            } else {
                s.currentCropLogicalH
            }
            val baseVisH = (baseCropH * scale).roundToInt()
            val refTop = if (s.imeShifted) s.boundsBeforeIme.top else s.visualBounds.top
            val refBottom = refTop + baseVisH
            val maxAllowedBottom = imeTopOnScreen - gapPx
            if (refBottom > maxAllowedBottom) {
                if (!s.imeShifted) {
                    s.boundsBeforeIme.set(s.visualBounds)
                    s.cropLogicalHBeforeIme = s.currentCropLogicalH
                    s.imeShifted = true
                }
                val isLandscapeDisplay = screenW > screenH
                val minTopFloor = if (isLandscapeDisplay) dp(10f) else dp(28f)
                val minTopPad = if (isLandscapeDisplay) dp(4f) else dp(6f)
                val minTop = max(topInsetPx + minTopPad, minTopFloor) + s.headerTopExtraPx
                val availVisH = maxAllowedBottom - minTop
                val targetTop: Float
                val targetCropH: Float
                if (availVisH < baseVisH) {
                    val croppedVisH = max(dp(120f), availVisH)
                    targetTop = minTop.toFloat()
                    targetCropH = croppedVisH / scale
                } else {
                    targetTop = max(minTop, maxAllowedBottom - baseVisH).toFloat()
                    targetCropH = baseCropH
                }
                val finalVisW = s.visualWidth
                val finalVisH = (targetCropH * scale).roundToInt()
                val targetLeft = s.currentX.roundToInt()
                val targetTopInt = targetTop.roundToInt()
                callbacks.onVisualTargetChanged(
                    s,
                    Rect(targetLeft, targetTopInt, targetLeft + finalVisW, targetTopInt + finalVisH),
                    s.currentScale,
                )
                s.physics.animateTo(
                    s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
                    true,
                    s.currentX, targetTop, s.currentScale, targetCropH, 1.0f,
                    0f, 0f,
                    AxFlexiblePhysicsEngine.MODE_TO_NORMAL_STIFFNESS,
                    AxFlexiblePhysicsEngine.MODE_TO_NORMAL_DAMPING,
                    Runnable { s.syncChromeGeometryOnMain(finalVisW, finalVisH, s.visualCornerRadiusPx) },
                    Runnable { callbacks.onVisualStateSettled(s) },
                )
            } else {
                callbacks.onVisualTargetChanged(s, s.visualBounds, s.currentScale)
            }
        } else if (s.imeShifted) {
            s.imeShifted = false
            val restoreTop = s.boundsBeforeIme.top.toFloat()
            val restoreCropH = if (s.cropLogicalHBeforeIme > 100f) {
                s.cropLogicalHBeforeIme
            } else {
                s.currentCropLogicalH
            }
            s.cropLogicalHBeforeIme = 0f
            val finalVisW = s.visualWidth
            val finalVisH = (restoreCropH * max(0.10f, s.currentScale)).roundToInt()
            val targetLeft = s.currentX.roundToInt()
            val targetTopInt = restoreTop.roundToInt()
            callbacks.onVisualTargetChanged(
                s,
                Rect(targetLeft, targetTopInt, targetLeft + finalVisW, targetTopInt + finalVisH),
                s.currentScale,
            )
            s.physics.animateTo(
                s.currentX, s.currentY, s.currentScale, s.currentCropLogicalH, 1.0f,
                true,
                s.currentX, restoreTop, s.currentScale, restoreCropH, 1.0f,
                0f, 0f,
                AxFlexiblePhysicsEngine.MODE_TO_NORMAL_STIFFNESS,
                AxFlexiblePhysicsEngine.MODE_TO_NORMAL_DAMPING,
                Runnable { s.syncChromeGeometryOnMain(finalVisW, finalVisH, s.visualCornerRadiusPx) },
                Runnable { callbacks.onVisualStateSettled(s) },
            )
        }
    }

    fun computeMiniCornerBounds(s: AxFlexibleWindowSession, cornerIndex: Int): Rect {
        val miniScale = AxFreeformWindowingHelper.getMiniScale(screenW, screenH)
        val minAllowedCropH = s.baseLogicalWidth * 0.85f
        val maxBackingH = max(minAllowedCropH, s.logicalBounds.height().toFloat())
        val cropH = s.currentCropLogicalH.coerceIn(minAllowedCropH, maxBackingH)
        return computeMiniCornerBounds(s, cornerIndex, miniScale, cropH)
    }

    private fun computeMiniCornerBounds(
        s: AxFlexibleWindowSession,
        cornerIndex: Int,
        miniScale: Float,
        cropLogicalH: Float,
    ): Rect {
        val edgeMargin = dp(14f)
        val topSafe = max(topInsetPx + dp(10f), dp(48f))
        val bottomSafe = max(bottomInsetPx + dp(16f), dp(36f))
        val miniW = (s.baseLogicalWidth * miniScale).roundToInt()
        val miniH = (cropLogicalH * miniScale).roundToInt()

        val alignRight = cornerIndex == 1 || cornerIndex == 3
        val alignBottom = cornerIndex == 2 || cornerIndex == 3
        val left = if (alignRight) max(edgeMargin, screenW - miniW - edgeMargin) else edgeMargin
        val top = if (alignBottom) max(topSafe, screenH - miniH - bottomSafe) else topSafe
        return Rect(left, top, left + miniW, top + miniH)
    }

    private fun pickNearestCorner(cx: Float, cy: Float): Int {
        val right = cx >= screenW * 0.5f
        val bottom = cy >= screenH * 0.5f
        return if (bottom) (if (right) 3 else 2) else (if (right) 1 else 0)
    }

    companion object {
        private const val SAFE_MARGIN_DP = 12.0f
        private const val STASH_OFFSCREEN_FRACTION = 0.38f
        private const val STASH_FLING_VX_THRESHOLD = 4200.0f

        private const val MIN_NORMAL_WIDTH_DP = 185.0f
        private const val MIN_NORMAL_HEIGHT_DP = 220.0f
        private const val DAMP_MIN_WIDTH_DP = 76.0f
        private const val DAMP_MIN_HEIGHT_DP = 95.0f
        private const val ENTER_MINI_FROM_RESIZE_WIDTH_DP = 156.0f
        private const val ENTER_MINI_FROM_RESIZE_HEIGHT_DP = 188.0f
    }
}
