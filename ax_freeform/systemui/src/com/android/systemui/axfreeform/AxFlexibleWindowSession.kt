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

import android.app.ActivityManager.RunningTaskInfo
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.SystemClock
import android.util.SparseArray
import android.view.AxFreeformWindowingHelper
import android.view.Display
import android.view.SurfaceControl
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.ShellTaskOrganizer
import com.android.wm.shell.common.ShellExecutor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class AxFlexibleWindowSession(
    context: Context,
    config: Configuration,
    display: Display,
    maxScreenDim: Int,
    uiHandler: Handler,
    rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
    private val mainExecutor: ShellExecutor,
    private val animHandler: Handler,
    private val initialPackageName: String,
    val userId: Int,
    @JvmField var landscapeApp: Boolean,
    @JvmField var conciseCaption: Boolean,
    hapticsEnabled: Boolean,
    appIcon: Drawable?,
    launchStartBounds: Rect?,
    private val host: SessionHost,
) : ShellTaskOrganizer.TaskListener {

    interface SessionHost {
        fun onRootTaskAppeared(
            session: AxFlexibleWindowSession,
            taskInfo: RunningTaskInfo,
            leash: SurfaceControl,
        )
        fun onChildTaskAppeared(
            session: AxFlexibleWindowSession,
            taskInfo: RunningTaskInfo,
            leash: SurfaceControl,
        )
        fun onChildTaskChanged(session: AxFlexibleWindowSession, taskInfo: RunningTaskInfo)
        fun onChildTaskVanished(session: AxFlexibleWindowSession, taskInfo: RunningTaskInfo)
        fun onRootTaskVanished(session: AxFlexibleWindowSession)

        fun requestFocus(session: AxFlexibleWindowSession)
        fun requestSendBack(session: AxFlexibleWindowSession)
        fun requestMaximize(session: AxFlexibleWindowSession)
        fun requestSplitScreen(session: AxFlexibleWindowSession)
        fun requestMinimizeToBubble(session: AxFlexibleWindowSession)
        fun requestClose(session: AxFlexibleWindowSession)
        fun requestCommitLogicalHeight(session: AxFlexibleWindowSession, newLogicalHeight: Int)

        fun onSessionDragStart(session: AxFlexibleWindowSession, rawX: Float, rawY: Float)
        fun onSessionDragMove(
            session: AxFlexibleWindowSession,
            rawX: Float,
            rawY: Float,
            dx: Float,
            dy: Float,
        )
        fun onSessionDragEnd(
            session: AxFlexibleWindowSession,
            rawX: Float,
            rawY: Float,
            vx: Float,
            vy: Float,
        )
        fun onSessionResizeStart(
            session: AxFlexibleWindowSession,
            resizeEdge: Int,
            rawX: Float,
            rawY: Float,
        )
        fun onSessionResizeMove(
            session: AxFlexibleWindowSession,
            resizeEdge: Int,
            rawX: Float,
            rawY: Float,
            totalDx: Float,
            totalDy: Float,
        )
        fun onSessionResizeEnd(session: AxFlexibleWindowSession, resizeEdge: Int)
        fun onSessionEnterMini(session: AxFlexibleWindowSession, cornerIndex: Int)
        fun onSessionRestoreFromMini(session: AxFlexibleWindowSession)
        fun onSessionUnstash(session: AxFlexibleWindowSession)
        fun onSessionStashedVerticalMove(session: AxFlexibleWindowSession, dy: Float)
        fun onSessionVisualBoundsSettled(session: AxFlexibleWindowSession)
    }

    private val animFrameTx = SurfaceControl.Transaction()
    @Volatile private var released = false
    var cachedAppIcon: Drawable? = appIcon
        private set

    private val childLock = Any()
    var rootTaskInfo: RunningTaskInfo? = null
    var rootLeash: SurfaceControl? = null
    val childTasks = SparseArray<RunningTaskInfo>()
    val childLeashes = SparseArray<SurfaceControl>()
    val childTaskOrder = ArrayList<Int>()

    val logicalBounds = Rect()
    val visualBounds = Rect()
    val savedNormalBounds = Rect()
    val boundsBeforeIme = Rect()
    var pendingLaunchStartBounds: Rect? =
        if (launchStartBounds != null && !launchStartBounds.isEmpty) Rect(launchStartBounds) else null

    var currentScale = AxFreeformWindowingHelper.GLOBAL_FREEFORM_SCALE_BASE_PORT
    var savedNormalScale = AxFreeformWindowingHelper.GLOBAL_FREEFORM_SCALE_BASE_PORT
    var currentCropLogicalH = 2000f
    var savedNormalCropLogicalH = 2000f
    var defaultLogicalH = 2000f
    var currentX = 0f
    var currentY = 0f
    var currentAlpha = 1.0f

    var dragTargetX = 0f
    var dragTargetY = 0f
    var resizeStartScale = 1f
    var resizeStartCropLogicalH = 2000f
    val resizeStartVisualBounds = Rect()
    var lastBackingHeightExpandUptimeMs = 0L
    var dragPreviewMode = AxFlexibleOverlayWindowManager.PREVIEW_NONE

    var state = STATE_NORMAL
    var stateBeforeStash = STATE_NORMAL
    var stashedSide = 0
    var miniCornerIndex = 1
    var hasFocus = true
        private set
    var taskFocusable = true
    var hasPlayedOpenAnimation = false
    var readyForShadow = true
    var hiddenForKeyguard = false
    var imeShifted = false
    var cropLogicalHBeforeIme = 0f
    var closing = false
    var exitingToFullscreenOrSplit = false
    var lastInteractionUptimeMs = SystemClock.uptimeMillis()

    private val screenCornerRadiusPx: Float
    private val miniCornerRadiusPx: Float
    private val shadowRadiusPx: Float

    val decorManager: AxFlexibleDecorWindowManager
    val physics: AxFlexiblePhysicsEngine

    private val chromeCallbacks = object : AxFlexibleDecorWindowManager.ChromeCallbacks {
        override fun onRequestFocus() = host.requestFocus(this@AxFlexibleWindowSession)
        override fun onDragStart(rawX: Float, rawY: Float) =
            host.onSessionDragStart(this@AxFlexibleWindowSession, rawX, rawY)
        override fun onDragMove(rawX: Float, rawY: Float, dx: Float, dy: Float) =
            host.onSessionDragMove(this@AxFlexibleWindowSession, rawX, rawY, dx, dy)
        override fun onDragEnd(rawX: Float, rawY: Float, vx: Float, vy: Float) =
            host.onSessionDragEnd(this@AxFlexibleWindowSession, rawX, rawY, vx, vy)
        override fun onResizeStart(resizeEdge: Int, rawX: Float, rawY: Float) =
            host.onSessionResizeStart(this@AxFlexibleWindowSession, resizeEdge, rawX, rawY)
        override fun onResizeMove(
            resizeEdge: Int,
            rawX: Float,
            rawY: Float,
            totalDx: Float,
            totalDy: Float,
        ) = host.onSessionResizeMove(
            this@AxFlexibleWindowSession,
            resizeEdge,
            rawX,
            rawY,
            totalDx,
            totalDy,
        )
        override fun onResizeEnd(resizeEdge: Int) =
            host.onSessionResizeEnd(this@AxFlexibleWindowSession, resizeEdge)
        override fun onActionMini() =
            host.onSessionEnterMini(this@AxFlexibleWindowSession, miniCornerIndex)
        override fun onActionSplit() = host.requestSplitScreen(this@AxFlexibleWindowSession)
        override fun onActionFullscreen() = host.requestMaximize(this@AxFlexibleWindowSession)
        override fun onActionBubble() = host.requestMinimizeToBubble(this@AxFlexibleWindowSession)
        override fun onActionClose() = host.requestClose(this@AxFlexibleWindowSession)
        override fun onActionBack() = host.requestSendBack(this@AxFlexibleWindowSession)
        override fun onMiniSingleTap() = host.onSessionRestoreFromMini(this@AxFlexibleWindowSession)
        override fun onMiniDoubleTap() = host.requestMaximize(this@AxFlexibleWindowSession)
        override fun onStashTabTap() = host.onSessionUnstash(this@AxFlexibleWindowSession)
        override fun onStashTabVerticalDrag(dy: Float) =
            host.onSessionStashedVerticalMove(this@AxFlexibleWindowSession, dy)
    }

    init {
        val density = context.resources.displayMetrics.density
        screenCornerRadiusPx = AxFreeformWindowingHelper.CORNER_RADIUS_DP * density
        miniCornerRadiusPx = 18.0f * density
        shadowRadiusPx = 16.0f * density

        decorManager = AxFlexibleDecorWindowManager.create(
            context = context,
            configuration = config,
            uiHandler = uiHandler,
            shellExecutor = mainExecutor,
            rootTdaOrganizer = rootTdaOrganizer,
            displayId = display.displayId,
            callbacks = chromeCallbacks,
        )
        decorManager.init(display, maxScreenDim)
        decorManager.setHapticsEnabled(hapticsEnabled)
        decorManager.updateChromeSettings(conciseCaption, appIcon, config)

        physics = AxFlexiblePhysicsEngine(animHandler, mainExecutor, ::onPhysicsFrame)
    }

    val headerTopExtraPx: Int
        get() = if (!conciseCaption && state == STATE_NORMAL) decorManager.headerBarHeightPx else 0

    val rootTaskId: Int
        get() = rootTaskInfo?.taskId ?: -1

    val topLeafTaskId: Int
        get() = topLeafTaskInfo?.taskId ?: rootTaskId

    val topLeafTaskInfo: RunningTaskInfo?
        get() = synchronized(childLock) {
            for (i in childTaskOrder.size - 1 downTo 0) {
                val info = childTasks.get(childTaskOrder[i])
                if (info != null && info.isVisible) return@synchronized info
            }
            for (i in childTaskOrder.size - 1 downTo 0) {
                val info = childTasks.get(childTaskOrder[i])
                if (info != null) return@synchronized info
            }
            for (i in childTasks.size() - 1 downTo 0) {
                val info = childTasks.valueAt(i)
                if (info != null && info.isVisible) return@synchronized info
            }
            if (childTasks.size() > 0) childTasks.valueAt(childTasks.size() - 1) else null
        }

    var activeIconPackage: String = initialPackageName

    val packageName: String
        get() {
            val leaf = topLeafTaskInfo
            if (leaf != null) {
                val comp = resolveOwnerComponent(leaf)
                if (comp != null) return comp.packageName
                val basePkg = leaf.baseIntent?.component?.packageName
                if (basePkg != null && !isSystemPromptOverlayPackage(basePkg)) return basePkg
            }
            return initialPackageName
        }

    val baseLogicalWidth: Int
        get() = max(1, logicalBounds.width())

    val visualWidth: Int
        get() = max(1, (baseLogicalWidth * currentScale).roundToInt())

    val visualHeight: Int
        get() = max(1, (currentCropLogicalH * currentScale).roundToInt())

    val visualCornerRadiusPx: Float
        get() = if (state == STATE_MINI) miniCornerRadiusPx else screenCornerRadiusPx

    fun ownsTask(taskId: Int): Boolean {
        if (taskId <= 0) return false
        if (rootTaskInfo?.taskId == taskId) return true
        return synchronized(childLock) { childTasks.contains(taskId) }
    }

    fun ownsTaskInfo(taskInfo: RunningTaskInfo?): Boolean {
        if (taskInfo == null) return false
        if (ownsTask(taskInfo.taskId)) return true
        return taskInfo.hasParentTask() && ownsTask(taskInfo.parentTaskId)
    }

    fun findChildTaskByPackage(pkg: String): RunningTaskInfo? = synchronized(childLock) {
        for (i in childTaskOrder.size - 1 downTo 0) {
            val info = childTasks.get(childTaskOrder[i]) ?: continue
            val leafPkg = resolveOwnerComponent(info)?.packageName
                ?: info.baseIntent?.component?.packageName
            if (leafPkg == pkg) return@synchronized info
        }
        for (i in childTasks.size() - 1 downTo 0) {
            val info = childTasks.valueAt(i) ?: continue
            val leafPkg = resolveOwnerComponent(info)?.packageName
                ?: info.baseIntent?.component?.packageName
            if (leafPkg == pkg) return@synchronized info
        }
        null
    }

    fun containsPackage(pkg: String): Boolean {
        if (packageName == pkg) return true
        return findChildTaskByPackage(pkg) != null
    }

    fun promoteChildTaskOrder(taskId: Int) {
        synchronized(childLock) {
            childTaskOrder.remove(taskId)
            childTaskOrder.add(taskId)
        }
    }

    fun orderedChildTasks(): List<RunningTaskInfo> = synchronized(childLock) {
        val out = ArrayList<RunningTaskInfo>(childTasks.size())
        for (taskId in childTaskOrder) {
            childTasks.get(taskId)?.let(out::add)
        }
        for (i in 0 until childTasks.size()) {
            val child = childTasks.valueAt(i)
            if (child != null && !out.any { it.taskId == child.taskId }) {
                out.add(child)
            }
        }
        out
    }

    fun updateChromeSettingsOnMain(
        concise: Boolean,
        hapticsEnabled: Boolean,
        appIcon: Drawable?,
        config: Configuration,
    ) {
        mainExecutor.execute {
            conciseCaption = concise
            if (appIcon != null) cachedAppIcon = appIcon
            decorManager.setHapticsEnabled(hapticsEnabled)
            decorManager.updateChromeSettings(concise, cachedAppIcon, config)
            syncChromeGeometryOnMain(visualWidth, visualHeight, visualCornerRadiusPx)
        }
    }

    fun commitLogicalCropHeightToTask(targetLogicalH: Int) {
        val clamped = max(200, targetLogicalH)
        currentCropLogicalH = clamped.toFloat()
        if (logicalBounds.height() != clamped) {
            logicalBounds.bottom = logicalBounds.top + clamped
            host.requestCommitLogicalHeight(this, clamped)
        }
    }

    private fun onPhysicsFrame(x: Float, y: Float, scale: Float, cropLogicalH: Float, alpha: Float) {
        if (released) return
        currentX = x
        currentY = y
        currentScale = max(0.10f, scale)
        currentCropLogicalH = max(120f, cropLogicalH)
        currentAlpha = min(1f, max(0f, alpha))

        val visW = max(1, (baseLogicalWidth * currentScale).roundToInt())
        val visH = max(1, (currentCropLogicalH * currentScale).roundToInt())
        val ix = x.roundToInt()
        val iy = y.roundToInt()
        visualBounds.set(ix, iy, ix + visW, iy + visH)

        val rLeash = rootLeash ?: return
        if (!rLeash.isValid) return

        applyLeashTransformToTransaction(
            animFrameTx,
            rLeash,
            decorManager.leash,
            x,
            y,
            currentScale,
            currentCropLogicalH,
            currentAlpha,
        )
        animFrameTx.apply()

        syncChromeGeometryOnMain(visW, visH, visualCornerRadiusPx)
    }

    fun applyLeashTransformToTransaction(
        tx: SurfaceControl.Transaction,
        rLeash: SurfaceControl,
        decorLeash: SurfaceControl?,
        x: Float,
        y: Float,
        scale: Float,
        cropLogicalH: Float,
        alpha: Float,
    ) {
        val visible = !hiddenForKeyguard && state != STATE_BUBBLED && alpha > 0.005f
        if (!visible) {
            tx.hide(rLeash)
            if (decorLeash != null && decorLeash.isValid) {
                tx.hide(decorLeash)
            }
            return
        }

        val safeScale = max(0.10f, scale)
        val cropW = baseLogicalWidth
        val maxBackingH = max(120, logicalBounds.height())
        val cropH = cropLogicalH.roundToInt().coerceIn(120, maxBackingH)
        val leashCorner = visualCornerRadiusPx / safeScale

        if (state == STATE_STASHED) {
            tx.show(rLeash)
                .setPosition(rLeash, x, y)
                .setMatrix(rLeash, safeScale, 0f, 0f, safeScale)
                .setWindowCrop(rLeash, cropW, cropH)
                .setCornerRadius(rLeash, leashCorner)
                .setShadowRadius(rLeash, 0f)
                .setAlpha(rLeash, 1f)
            for (i in 0 until childLeashes.size()) {
                val childSc = childLeashes.valueAt(i)
                if (childSc != null && childSc.isValid) {
                    tx.hide(childSc)
                }
            }
        } else {
            tx.show(rLeash)
                .setPosition(rLeash, x, y)
                .setMatrix(rLeash, safeScale, 0f, 0f, safeScale)
                .setWindowCrop(rLeash, cropW, cropH)
                .setCornerRadius(rLeash, leashCorner)
                .setShadowRadius(
                    rLeash,
                    if (readyForShadow && !closing && !exitingToFullscreenOrSplit) shadowRadiusPx else 0f,
                )
                .setAlpha(rLeash, alpha)
            synchronized(childLock) {
                if (released) return
                val topId = topLeafTaskId
                val count = childLeashes.size()
                for (i in 0 until count) {
                    val taskId = childLeashes.keyAt(i)
                    val childSc = childLeashes.valueAt(i)
                    if (childSc != null && childSc.isValid) {
                        if (count > 1 && taskId != topId) {
                            tx.hide(childSc)
                        } else {
                            tx.show(childSc)
                                .setAlpha(childSc, 1f)
                                .setPosition(childSc, 0f, 0f)
                                .setMatrix(childSc, 1f, 0f, 0f, 1f)
                                .setWindowCrop(childSc, cropW, cropH)
                                .setCornerRadius(childSc, leashCorner)
                        }
                    }
                }
            }
        }

        if (decorLeash != null && decorLeash.isValid) {
            val pad = decorManager.outerPadPx
            if (exitingToFullscreenOrSplit) {
                tx.hide(decorLeash)
            } else {
                tx.show(decorLeash)
                    .setPosition(decorLeash, x - pad, y - pad)
                    .setRelativeLayer(decorLeash, rLeash, 1)
                    .setAlpha(decorLeash, alpha)
            }
        }
    }

    fun syncChromeGeometryOnMain(visW: Int, visH: Int, cornerPx: Float) {
        val decorMode = when {
            hiddenForKeyguard ||
                childTasks.size() == 0 ||
                state == STATE_BUBBLED ||
                closing ||
                exitingToFullscreenOrSplit ->
                AxFlexibleDecorWindowManager.MODE_HIDDEN
            state == STATE_MINI -> AxFlexibleDecorWindowManager.MODE_MINI
            state == STATE_STASHED ->
                if (stashedSide < 0) AxFlexibleDecorWindowManager.MODE_STASHED_LEFT
                else AxFlexibleDecorWindowManager.MODE_STASHED_RIGHT
            else -> AxFlexibleDecorWindowManager.MODE_NORMAL
        }
        decorManager.updateVisualGeometry(visW, visH, cornerPx, decorMode, hasFocus)
    }

    fun applyImmediateVisualStateOnMain(
        x: Float,
        y: Float,
        scale: Float,
        cropLogicalH: Float,
        alpha: Float,
    ) {
        physics.setImmediateState(x, y, scale, cropLogicalH, alpha)
    }

    fun reapplyLiveSurfaceStateOnMain(tx: SurfaceControl.Transaction) {
        if (closing || exitingToFullscreenOrSplit) return
        val rLeash = rootLeash ?: return
        if (!rLeash.isValid) return
        applyLeashTransformToTransaction(
            tx,
            rLeash,
            decorManager.leash,
            currentX,
            currentY,
            currentScale,
            currentCropLogicalH,
            currentAlpha,
        )
        syncChromeGeometryOnMain(visualWidth, visualHeight, visualCornerRadiusPx)
    }

    override fun onTaskAppeared(taskInfo: RunningTaskInfo, leash: SurfaceControl) {
        val rInfo = rootTaskInfo
        if (rInfo == null || rInfo.taskId == taskInfo.taskId) {
            rootTaskInfo = taskInfo
            rootLeash = leash
            host.onRootTaskAppeared(this, taskInfo, leash)
        } else {
            synchronized(childLock) {
                childTasks.put(taskInfo.taskId, taskInfo)
                childLeashes.put(taskInfo.taskId, leash)
                childTaskOrder.remove(taskInfo.taskId)
                childTaskOrder.add(taskInfo.taskId)
            }
            host.onChildTaskAppeared(this, taskInfo, leash)
        }
    }

    override fun onTaskInfoChanged(taskInfo: RunningTaskInfo) {
        if (rootTaskInfo?.taskId == taskInfo.taskId) {
            rootTaskInfo = taskInfo
        } else {
            val matched = synchronized(childLock) {
                if (!childTasks.contains(taskInfo.taskId)) {
                    false
                } else {
                    val prev = childTasks.get(taskInfo.taskId)
                    childTasks.put(taskInfo.taskId, taskInfo)
                    if (taskInfo.isFocused || (taskInfo.isVisible && prev?.isVisible != true)) {
                        childTaskOrder.remove(taskInfo.taskId)
                        childTaskOrder.add(taskInfo.taskId)
                    }
                    true
                }
            }
            if (matched) {
                host.onChildTaskChanged(this, taskInfo)
            }
        }
    }

    override fun onTaskVanished(taskInfo: RunningTaskInfo) {
        if (rootTaskInfo?.taskId == taskInfo.taskId) {
            host.onRootTaskVanished(this)
        } else {
            val removed = synchronized(childLock) {
                if (!childTasks.contains(taskInfo.taskId)) {
                    false
                } else {
                    childTasks.remove(taskInfo.taskId)
                    childLeashes.remove(taskInfo.taskId)
                    childTaskOrder.remove(taskInfo.taskId)
                    true
                }
            }
            if (removed) {
                host.onChildTaskVanished(this, taskInfo)
            }
        }
    }

    override fun attachChildSurfaceToTask(taskId: Int, b: SurfaceControl.Builder) {
        findTaskSurface(taskId)?.let { b.setParent(it) }
    }

    override fun reparentChildSurfaceToTask(
        taskId: Int,
        sc: SurfaceControl,
        t: SurfaceControl.Transaction,
    ) {
        findTaskSurface(taskId)?.let { t.reparent(sc, it) }
    }

    private fun findTaskSurface(taskId: Int): SurfaceControl? {
        if (rootTaskInfo?.taskId == taskId) return rootLeash
        return synchronized(childLock) { childLeashes.get(taskId) }
    }

    fun updateFocused(focused: Boolean) {
        if (hasFocus != focused) {
            hasFocus = focused
            if (!focused) {
                decorManager.dismissMenuIfNeeded()
            }
            syncChromeGeometryOnMain(visualWidth, visualHeight, visualCornerRadiusPx)
        }
    }

    fun updateHiddenForKeyguard(hidden: Boolean) {
        if (hiddenForKeyguard == hidden) return
        hiddenForKeyguard = hidden
        val rLeash = rootLeash
        if (rLeash != null && rLeash.isValid) {
            SurfaceControl.Transaction().use { tx ->
                applyLeashTransformToTransaction(
                    tx,
                    rLeash,
                    decorManager.leash,
                    currentX,
                    currentY,
                    currentScale,
                    currentCropLogicalH,
                    currentAlpha,
                )
                tx.apply()
            }
        }
        syncChromeGeometryOnMain(visualWidth, visualHeight, visualCornerRadiusPx)
    }

    fun release() {
        if (released) return
        released = true
        physics.cancel()
        animHandler.post {
            try {
                animFrameTx.close()
            } catch (_: Throwable) {
            }
        }
        cachedAppIcon = null
        decorManager.release()
        synchronized(childLock) {
            childTasks.clear()
            childLeashes.clear()
            childTaskOrder.clear()
        }
        rootLeash = null
        rootTaskInfo = null
    }

    companion object {
        const val STATE_NORMAL = 0
        const val STATE_MINI = 1
        const val STATE_STASHED = 2
        const val STATE_BUBBLED = 3

        fun isSystemPromptOverlayPackage(pkg: String?): Boolean {
            return pkg == "com.android.applocker" ||
                pkg == "com.android.axion.sandbox" ||
                pkg == "com.android.permissioncontroller" ||
                pkg == "com.google.android.permissioncontroller" ||
                pkg == "com.android.intentresolver" ||
                pkg == "android"
        }

        fun resolveOwnerComponent(info: RunningTaskInfo): ComponentName? {
            val top = info.topActivity
            if (top != null && !isSystemPromptOverlayPackage(top.packageName)) {
                return top
            }
            val real = info.realActivity
            if (real != null && !isSystemPromptOverlayPackage(real.packageName)) {
                return real
            }
            val base = info.baseActivity
            if (base != null && !isSystemPromptOverlayPackage(base.packageName)) {
                return base
            }
            val intentComp = info.baseIntent?.component
            if (intentComp != null && !isSystemPromptOverlayPackage(intentComp.packageName)) {
                return intentComp
            }
            return top ?: real ?: base ?: intentComp
        }
    }
}
