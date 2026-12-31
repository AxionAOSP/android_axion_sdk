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

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityManager.RunningTaskInfo
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.app.axfreeform.AxFreeformManager
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.IBinder
import android.util.ArrayMap
import android.view.SurfaceControl
import android.view.animation.PathInterpolator
import android.window.TransitionInfo
import android.window.TransitionRequestInfo
import android.window.WindowContainerTransaction
import com.android.wm.shell.common.ScreenshotUtils
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.shared.TransitionUtil
import com.android.wm.shell.transition.Transitions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class AxFlexibleTransitionController(
    private val context: Context,
    private val mainExecutor: ShellExecutor,
    private val animHandler: Handler,
    private val host: TransitionHost,
) : Transitions.TransitionHandler, Transitions.TransitionObserver {

    interface TransitionHost {
        val sessions: List<AxFlexibleWindowSession>
        val freeformManager: AxFreeformManager?
        val gestureCoordinator: AxFlexibleGestureCoordinator

        fun findSessionByTaskInfo(taskInfo: RunningTaskInfo?): AxFlexibleWindowSession?
        fun isManagedTask(taskInfo: android.app.TaskInfo?): Boolean
        fun markManagedTask(taskId: Int)
        fun tryAdoptLaunchedFreeformTask(taskInfo: RunningTaskInfo): Boolean
        fun sanitizeOrphanFreeformTask(taskInfo: RunningTaskInfo)
        fun onHomeOrRecentsActivated()
        fun requestFocus(session: AxFlexibleWindowSession)
        fun restoreSessionFromBubble(session: AxFlexibleWindowSession, bubbleBounds: Rect?)
        fun cleanupAndDeleteSession(session: AxFlexibleWindowSession)
        fun onSessionVisualBoundsSettled(session: AxFlexibleWindowSession)
        fun reapplyAllOpenSessionsSurfaceState()
    }

    override fun onTransitionFinished(transition: IBinder, aborted: Boolean) {
        host.reapplyAllOpenSessionsSurfaceState()
    }

    data class MaximizeSpec(
        val leafTaskId: Int,
        val fromVisualBounds: Rect,
        val fromCornerRadiusPx: Float,
        val session: AxFlexibleWindowSession,
    )

    private val pendingOpenTransitions = ArrayMap<IBinder, AxFlexibleWindowSession>()
    private val pendingRaiseTransitions = ArrayMap<IBinder, AxFlexibleWindowSession>()
    private val pendingCloseTransitions = ArrayMap<IBinder, AxFlexibleWindowSession>()
    private val pendingMaximizes = ArrayMap<IBinder, MaximizeSpec>()
    private val activeTransitionFinishers = ArrayMap<IBinder, Runnable>()

    fun trackOpen(token: IBinder, session: AxFlexibleWindowSession) {
        pendingOpenTransitions[token] = session
    }

    fun trackRaise(token: IBinder, session: AxFlexibleWindowSession) {
        pendingRaiseTransitions[token] = session
    }

    fun trackClose(token: IBinder, session: AxFlexibleWindowSession) {
        pendingCloseTransitions[token] = session
    }

    fun trackMaximize(token: IBinder, spec: MaximizeSpec) {
        pendingMaximizes[token] = spec
    }

    override fun handleRequest(
        transition: IBinder,
        request: TransitionRequestInfo,
    ): WindowContainerTransaction? = null

    override fun mergeAnimation(
        transition: IBinder,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishT: SurfaceControl.Transaction,
        mergeTarget: IBinder,
        finishCallback: Transitions.TransitionFinishCallback,
    ) {
        activeTransitionFinishers.remove(mergeTarget)?.run()
    }

    override fun onTransitionConsumed(
        transition: IBinder,
        aborted: Boolean,
        finishTransaction: SurfaceControl.Transaction?,
    ) {
        activeTransitionFinishers.remove(transition)
        pendingOpenTransitions.remove(transition)
        pendingRaiseTransitions.remove(transition)
        pendingCloseTransitions.remove(transition)?.let { closingSession ->
            mainExecutor.execute { host.cleanupAndDeleteSession(closingSession) }
        }
        pendingMaximizes.remove(transition)?.let { maxSpec ->
            mainExecutor.execute { host.cleanupAndDeleteSession(maxSpec.session) }
        }
    }

    override fun startAnimation(
        transition: IBinder,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishT: SurfaceControl.Transaction,
        finishCallback: Transitions.TransitionFinishCallback,
    ): Boolean {
        if (info.type == Transitions.TRANSIT_START_RECENTS_TRANSITION ||
            info.type == Transitions.TRANSIT_END_RECENTS_TRANSITION
        ) {
            if (info.type == Transitions.TRANSIT_START_RECENTS_TRANSITION) {
                host.onHomeOrRecentsActivated()
            }
            preserveOtherOpenSessionsInTransition(null, info, startT, finishT)
            return false
        }

        pendingMaximizes.remove(transition)?.let { maxSpec ->
            preserveOtherOpenSessionsInTransition(maxSpec.session, info, startT, finishT)
            return animateMaximizeTransition(transition, maxSpec, info, startT, finishCallback)
        }

        pendingCloseTransitions.remove(transition)?.let { closingSession ->
            preserveOtherOpenSessionsInTransition(closingSession, info, startT, finishT)
            return animateCloseTransition(transition, closingSession, info, startT, finishCallback)
        }

        pendingRaiseTransitions.remove(transition)?.let { raisedSession ->
            preserveOtherOpenSessionsInTransition(raisedSession, info, startT, finishT)
            val rootChange = info.changes.firstOrNull {
                it.taskInfo?.taskId == raisedSession.rootTaskInfo?.taskId
            }
            preserveOpenSessionLeashes(raisedSession, rootChange, info, startT, finishT)
            for (c in info.changes) {
                if (TransitionUtil.isOpeningType(c.mode)) {
                    startT.show(c.leash).setAlpha(c.leash, 1f)
                }
            }
            startT.apply()
            finishCallback.onTransitionFinished(null)
            return true
        }

        val explicitOpenSession = pendingOpenTransitions.remove(transition)
        val isExplicitOpen = explicitOpenSession != null
        var matchedSession = explicitOpenSession
        var matchedRootChange: TransitionInfo.Change? = null
        var allSessionChangesClosing = true
        var hasSessionChanges = false
        var hasNonSessionChanges = false
        var matchedSessionOpening = false
        var homeOrRecentsOpening = false
        val adoptedLeashes = ArrayList<SurfaceControl>()

        for (change in info.changes) {
            val s = resolveOwningSession(change, info)
            if (s != null && !s.exitingToFullscreenOrSplit) {
                change.taskInfo?.let { host.markManagedTask(it.taskId) }
                hasSessionChanges = true
                if (!TransitionUtil.isClosingType(change.mode)) {
                    allSessionChangesClosing = false
                }
                if (matchedSession == null) matchedSession = s
                if (s === matchedSession && TransitionUtil.isOpeningType(change.mode)) {
                    matchedSessionOpening = true
                }
                if (s === matchedSession &&
                    change.taskInfo != null &&
                    s.rootTaskInfo?.taskId == change.taskInfo?.taskId
                ) {
                    matchedRootChange = change
                }
            } else if (!change.hasFlags(TransitionInfo.FLAG_IS_WALLPAPER)) {
                val ti = change.taskInfo
                var adoptedThisChange = false
                if (ti != null && TransitionUtil.isOpeningType(change.mode)) {
                    if (ti.activityType == android.app.WindowConfiguration.ACTIVITY_TYPE_HOME ||
                        ti.activityType == android.app.WindowConfiguration.ACTIVITY_TYPE_RECENTS
                    ) {
                        homeOrRecentsOpening = true
                    } else if (ti.windowingMode == android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM &&
                        !ti.hasParentTask() &&
                        !host.isManagedTask(ti)
                    ) {
                        if (host.tryAdoptLaunchedFreeformTask(ti)) {
                            adoptedThisChange = true
                            adoptedLeashes.add(change.leash)
                            startT.hide(change.leash).setAlpha(change.leash, 0f)
                            finishT.hide(change.leash).setAlpha(change.leash, 0f)
                        } else {
                            host.sanitizeOrphanFreeformTask(ti)
                        }
                    }
                }
                if (!adoptedThisChange) {
                    hasNonSessionChanges = true
                }
            }
        }

        if (homeOrRecentsOpening && !isExplicitOpen && !matchedSessionOpening) {
            host.onHomeOrRecentsActivated()
        }

        if (matchedSession == null && adoptedLeashes.isNotEmpty()) {
            preserveOtherOpenSessionsInTransition(null, info, startT, finishT)
            startT.apply()
            finishCallback.onTransitionFinished(null)
            return true
        }

        val session = matchedSession ?: return false
        val rootLeash = session.rootLeash ?: return false

        if (hasSessionChanges && allSessionChangesClosing) {
            session.closing = true
            return animateCloseTransition(transition, session, info, startT, finishCallback)
        }

        preserveOtherOpenSessionsInTransition(session, info, startT, finishT)

        if (session.hasPlayedOpenAnimation && !isExplicitOpen && matchedSessionOpening) {
            when (session.state) {
                AxFlexibleWindowSession.STATE_BUBBLED -> {
                    session.topLeafTaskInfo?.let { leaf ->
                        host.freeformManager?.notifyFlexibleTaskOperate(
                            AxFreeformManager.OPERATE_RESTORE_FROM_BUBBLE,
                            leaf,
                            false,
                        )
                    }
                    host.restoreSessionFromBubble(session, null)
                }
                AxFlexibleWindowSession.STATE_STASHED -> {
                    session.stateBeforeStash = AxFlexibleWindowSession.STATE_NORMAL
                    host.gestureCoordinator.unstashSession(session)
                }
                AxFlexibleWindowSession.STATE_MINI -> {
                    host.gestureCoordinator.restoreFromMini(session)
                }
                AxFlexibleWindowSession.STATE_NORMAL -> {
                    host.requestFocus(session)
                }
            }
        }

        if (session.hasPlayedOpenAnimation && !isExplicitOpen) {
            preserveOpenSessionLeashes(session, matchedRootChange, info, startT, finishT)
            if (hasNonSessionChanges) {
                return false
            }
            for (c in info.changes) {
                if (TransitionUtil.isOpeningType(c.mode) && !adoptedLeashes.contains(c.leash)) {
                    startT.show(c.leash).setAlpha(c.leash, 1f)
                }
            }
            startT.apply()
            finishCallback.onTransitionFinished(null)
            return true
        }
        session.hasPlayedOpenAnimation = true

        val finalLeashCorner = session.visualCornerRadiusPx / max(0.10f, session.currentScale)
        for (change in info.changes) {
            val ti = change.taskInfo
            if (ti != null && session.ownsTaskInfo(ti)) {
                if (session.rootTaskInfo != null && ti.taskId != session.rootTaskInfo?.taskId) {
                    val childLeash = change.leash
                    reparentChildToRoot(
                        startT,
                        childLeash,
                        rootLeash,
                        session.logicalBounds,
                        finalLeashCorner,
                    )
                    reparentChildToRoot(
                        finishT,
                        childLeash,
                        rootLeash,
                        session.logicalBounds,
                        finalLeashCorner,
                    )
                }
                continue
            }
            if (TransitionUtil.isOpeningType(change.mode) && !adoptedLeashes.contains(change.leash)) {
                startT.show(change.leash).setAlpha(change.leash, 1f)
            }
        }

        val targetX = session.currentX
        val targetY = session.currentY
        val targetScale = session.currentScale
        val targetCropH = session.currentCropLogicalH
        val targetVisW = (session.baseLogicalWidth * targetScale).roundToInt()
        val targetVisH = (targetCropH * targetScale).roundToInt()

        val launchRect = session.pendingLaunchStartBounds
        session.pendingLaunchStartBounds = null
        val startScale: Float
        val startX: Float
        val startY: Float
        if (launchRect != null && !launchRect.isEmpty) {
            startScale = max(
                0.16f,
                min(targetScale, launchRect.width() / max(1, session.logicalBounds.width()).toFloat()),
            )
            val startW = session.logicalBounds.width() * startScale
            val startH = session.logicalBounds.height() * startScale
            startX = launchRect.centerX() - startW * 0.5f
            startY = launchRect.centerY() - startH * 0.5f
        } else {
            startScale = targetScale * 0.78f
            startX = targetX + (targetVisW - session.logicalBounds.width() * startScale) * 0.5f
            startY = targetY + (targetVisH - session.logicalBounds.height() * startScale) * 0.5f
        }

        session.applyLeashTransformToTransaction(
            finishT,
            rootLeash,
            session.decorManager.leash,
            targetX,
            targetY,
            targetScale,
            targetCropH,
            1.0f,
        )
        if (matchedRootChange != null && matchedRootChange.leash != rootLeash) {
            val rootAnimLeash = matchedRootChange.leash
            finishT.setPosition(rootAnimLeash, targetX, targetY)
                .setMatrix(rootAnimLeash, targetScale, 0f, 0f, targetScale)
                .setWindowCrop(rootAnimLeash, session.baseLogicalWidth, targetCropH.roundToInt())
                .setCornerRadius(rootAnimLeash, session.visualCornerRadiusPx / targetScale)
        }

        val finishOnce = wrapTransitionFinish(transition, finishCallback, 850L)
        session.readyForShadow = false
        session.applyLeashTransformToTransaction(
            startT,
            rootLeash,
            session.decorManager.leash,
            startX,
            startY,
            startScale,
            targetCropH,
            0.0f,
        )
        startT.apply()

        session.physics.animateTo(
            startX, startY, startScale, targetCropH, 0.0f,
            false,
            targetX, targetY, targetScale, targetCropH, 1.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.TRANSIT_OPEN_STIFFNESS,
            AxFlexiblePhysicsEngine.TRANSIT_OPEN_DAMPING,
            Runnable {
                session.syncChromeGeometryOnMain(targetVisW, targetVisH, session.visualCornerRadiusPx)
            },
            Runnable {
                session.readyForShadow = true
                finishOnce.run()
                session.applyImmediateVisualStateOnMain(
                    targetX,
                    targetY,
                    targetScale,
                    targetCropH,
                    1.0f,
                )
                host.onSessionVisualBoundsSettled(session)
            },
        )
        return true
    }

    fun runStandaloneCloseShrink(
        session: AxFlexibleWindowSession,
        finishCallback: Transitions.TransitionFinishCallback?,
    ) {
        val density = context.resources.displayMetrics.density
        val shrinkScale = max(0.14f, session.currentScale * 0.78f)
        val cx = session.currentX +
            (session.visualWidth - session.baseLogicalWidth * shrinkScale) * 0.5f
        val cy = session.currentY +
            (session.visualHeight - session.currentCropLogicalH * shrinkScale) * 0.5f +
            8f * density

        session.readyForShadow = false
        session.physics.animateTo(
            session.currentX, session.currentY, session.currentScale,
            session.currentCropLogicalH, 1.0f,
            true,
            cx, cy, shrinkScale, session.currentCropLogicalH, 0.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.TRANSIT_CLOSE_STIFFNESS,
            AxFlexiblePhysicsEngine.TRANSIT_CLOSE_DAMPING,
            null,
            Runnable {
                finishCallback?.onTransitionFinished(null)
                host.cleanupAndDeleteSession(session)
            },
        )
    }

    private fun animateCloseTransition(
        transition: IBinder,
        session: AxFlexibleWindowSession,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishCallback: Transitions.TransitionFinishCallback,
    ): Boolean {
        val finishOnce = wrapTransitionFinish(transition, finishCallback, 650L)
        val rootLeash = session.rootLeash
        if (rootLeash == null || !rootLeash.isValid) {
            for (c in info.changes) {
                if (TransitionUtil.isOpeningType(c.mode)) {
                    startT.show(c.leash).setAlpha(c.leash, 1f)
                }
            }
            startT.apply()
            host.cleanupAndDeleteSession(session)
            finishOnce.run()
            return true
        }

        val leashCorner = session.visualCornerRadiusPx / max(0.10f, session.currentScale)
        for (change in info.changes) {
            val ti = change.taskInfo
            if (ti != null && session.ownsTaskInfo(ti)) {
                if (session.rootTaskInfo != null && ti.taskId != session.rootTaskInfo?.taskId) {
                    reparentChildToRoot(
                        startT,
                        change.leash,
                        rootLeash,
                        session.logicalBounds,
                        leashCorner,
                    )
                }
                continue
            }
            if (TransitionUtil.isOpeningType(change.mode)) {
                startT.show(change.leash).setAlpha(change.leash, 1f)
            }
        }
        session.applyLeashTransformToTransaction(
            startT,
            rootLeash,
            session.decorManager.leash,
            session.currentX,
            session.currentY,
            session.currentScale,
            session.currentCropLogicalH,
            1.0f,
        )
        startT.apply()
        runStandaloneCloseShrink(
            session,
            Transitions.TransitionFinishCallback { finishOnce.run() },
        )
        return true
    }

    private fun animateMaximizeTransition(
        transition: IBinder,
        spec: MaximizeSpec,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishCallback: Transitions.TransitionFinishCallback,
    ): Boolean {
        var targetChange: TransitionInfo.Change? = null
        for (c in info.changes) {
            val ti = c.taskInfo ?: continue
            if (ti.taskId == spec.leafTaskId) {
                targetChange = c
                break
            }
            if (ti.windowingMode == WINDOWING_MODE_FULLSCREEN && targetChange == null) {
                targetChange = c
            }
        }
        val change = targetChange ?: run {
            host.cleanupAndDeleteSession(spec.session)
            return false
        }

        val finishOnce = wrapTransitionFinish(transition, finishCallback, 750L)
        val leash = change.leash
        val endBounds = change.endAbsBounds
        val endW = max(1, endBounds.width())
        val endH = max(1, endBounds.height())
        val startSx = spec.fromVisualBounds.width() / endW.toFloat()
        val startX = spec.fromVisualBounds.left.toFloat()
        val startY = spec.fromVisualBounds.top.toFloat()

        var veilSc: SurfaceControl? = null
        val rootLeash = spec.session.rootLeash
        if (rootLeash != null && rootLeash.isValid) {
            try {
                veilSc = ScreenshotUtils.takeScreenshot(
                    startT,
                    rootLeash,
                    leash,
                    Rect(0, 0, spec.session.logicalBounds.width(), spec.session.logicalBounds.height()),
                    Int.MAX_VALUE - 1,
                )
                if (veilSc != null) {
                    val veilSx = endW / max(1, spec.session.logicalBounds.width()).toFloat()
                    val veilSy = endH / max(1, spec.session.logicalBounds.height()).toFloat()
                    startT.setScale(veilSc, veilSx, veilSy).setAlpha(veilSc, 1f)
                }
            } catch (_: Throwable) {
            }
            startT.hide(rootLeash)
        }
        val decorLeash = spec.session.decorManager.leash
        if (decorLeash.isValid) {
            startT.hide(decorLeash)
        }

        val startCropH = min(
            endH,
            max(1, (spec.fromVisualBounds.height() / max(0.1f, startSx)).roundToInt()),
        )
        startT.show(leash)
            .setAlpha(leash, 1f)
            .setPosition(leash, startX, startY)
            .setScale(leash, startSx, startSx)
            .setWindowCrop(leash, endW, startCropH)
            .setCornerRadius(leash, spec.fromCornerRadiusPx / max(0.1f, startSx))
        startT.apply()

        val finalVeil = veilSc
        val veilCleaned = AtomicBoolean(false)
        val releaseVeil = Runnable {
            if (veilCleaned.compareAndSet(false, true) && finalVeil != null && finalVeil.isValid) {
                SurfaceControl.Transaction().use { tx ->
                    tx.remove(finalVeil).apply()
                }
                finalVeil.release()
            }
        }

        animHandler.post {
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 290L
                interpolator = EMPHASIZED_DECEL
            }
            val frameTx = SurfaceControl.Transaction()
            anim.addUpdateListener { a ->
                if (!leash.isValid) return@addUpdateListener
                val p = a.animatedValue as Float
                val sx = startSx + (1f - startSx) * p
                val x = startX * (1f - p)
                val y = startY * (1f - p)
                val cropH = (startCropH + (endH - startCropH) * p).roundToInt()
                val corner = (spec.fromCornerRadiusPx * (1f - p)) / max(0.1f, sx)
                frameTx.setPosition(leash, x, y)
                    .setScale(leash, sx, sx)
                    .setWindowCrop(leash, endW, cropH)
                    .setCornerRadius(leash, corner)
                if (finalVeil != null && finalVeil.isValid && !veilCleaned.get()) {
                    frameTx.setAlpha(finalVeil, max(0f, 1f - (p / 0.45f)))
                }
                frameTx.apply()
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                private var ended = false

                private fun finishAndClean() {
                    if (ended) return
                    ended = true
                    frameTx.close()
                    releaseVeil.run()
                    mainExecutor.execute {
                        finishOnce.run()
                        host.cleanupAndDeleteSession(spec.session)
                    }
                }

                override fun onAnimationCancel(animation: Animator) = finishAndClean()
                override fun onAnimationEnd(animation: Animator) = finishAndClean()
            })
            anim.start()
        }
        return true
    }

    private fun preserveOtherOpenSessionsInTransition(
        excludedSession: AxFlexibleWindowSession?,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishT: SurfaceControl.Transaction,
    ) {
        for (other in host.sessions) {
            if (other === excludedSession ||
                !other.hasPlayedOpenAnimation ||
                other.closing ||
                other.exitingToFullscreenOrSplit ||
                other.rootLeash == null
            ) {
                continue
            }
            var otherRootChange: TransitionInfo.Change? = null
            var present = false
            for (c in info.changes) {
                if (resolveOwningSession(c, info) === other) {
                    present = true
                    if (c.taskInfo != null && other.rootTaskInfo?.taskId == c.taskInfo?.taskId) {
                        otherRootChange = c
                    }
                }
            }
            if (present) {
                preserveOpenSessionLeashes(other, otherRootChange, info, startT, finishT)
            }
        }
    }

    private fun preserveOpenSessionLeashes(
        session: AxFlexibleWindowSession,
        matchedRootChange: TransitionInfo.Change?,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishT: SurfaceControl.Transaction,
    ) {
        val rootLeash = session.rootLeash ?: return
        if (!rootLeash.isValid) return
        val scale = max(0.10f, session.currentScale)
        val leashCorner = session.visualCornerRadiusPx / scale
        val cropBounds = Rect(
            0,
            0,
            session.baseLogicalWidth,
            max(120, session.currentCropLogicalH.roundToInt()),
        )
        val topChildSc = if (session.childLeashes.size() > 0) {
            session.childLeashes.valueAt(session.childLeashes.size() - 1)
        } else {
            null
        }
        for (change in info.changes) {
            if (resolveOwningSession(change, info) !== session) continue
            val ti = change.taskInfo
            if (ti != null) {
                if (session.rootTaskInfo != null && ti.taskId != session.rootTaskInfo?.taskId) {
                    reparentChildToRoot(startT, change.leash, rootLeash, cropBounds, leashCorner)
                    reparentChildToRoot(finishT, change.leash, rootLeash, cropBounds, leashCorner)
                }
            } else if (change.parent == null) {
                val targetParent = if (topChildSc != null && topChildSc.isValid) topChildSc else rootLeash
                reparentChildToRoot(startT, change.leash, targetParent, cropBounds, leashCorner)
                reparentChildToRoot(finishT, change.leash, targetParent, cropBounds, leashCorner)
            }
        }
        session.applyLeashTransformToTransaction(
            startT,
            rootLeash,
            session.decorManager.leash,
            session.currentX,
            session.currentY,
            scale,
            session.currentCropLogicalH,
            1.0f,
        )
        session.applyLeashTransformToTransaction(
            finishT,
            rootLeash,
            session.decorManager.leash,
            session.currentX,
            session.currentY,
            scale,
            session.currentCropLogicalH,
            1.0f,
        )
        if (matchedRootChange != null && matchedRootChange.leash != rootLeash) {
            val rootAnimLeash = matchedRootChange.leash
            startT.show(rootAnimLeash)
                .setAlpha(rootAnimLeash, 1f)
                .setPosition(rootAnimLeash, session.currentX, session.currentY)
                .setMatrix(rootAnimLeash, scale, 0f, 0f, scale)
                .setWindowCrop(rootAnimLeash, cropBounds.width(), cropBounds.height())
                .setCornerRadius(rootAnimLeash, leashCorner)
            finishT.show(rootAnimLeash)
                .setAlpha(rootAnimLeash, 1f)
                .setPosition(rootAnimLeash, session.currentX, session.currentY)
                .setMatrix(rootAnimLeash, scale, 0f, 0f, scale)
                .setWindowCrop(rootAnimLeash, cropBounds.width(), cropBounds.height())
                .setCornerRadius(rootAnimLeash, leashCorner)
        }
    }

    private fun resolveOwningSession(
        change: TransitionInfo.Change,
        info: TransitionInfo,
    ): AxFlexibleWindowSession? {
        var cur: TransitionInfo.Change? = change
        var depth = 0
        while (cur != null && depth < 6) {
            val ti = cur.taskInfo
            if (ti != null) {
                host.findSessionByTaskInfo(ti)?.let { return it }
            }
            val token = cur.container
            if (token != null) {
                for (s in host.sessions) {
                    if (s.rootTaskInfo?.token == token) return s
                    for (i in 0 until s.childTasks.size()) {
                        if (s.childTasks.valueAt(i)?.token == token) return s
                    }
                }
            }
            val parentToken = cur.parent ?: break
            cur = info.getChange(parentToken)
            depth++
        }
        return null
    }

    private fun reparentChildToRoot(
        tx: SurfaceControl.Transaction,
        childLeash: SurfaceControl,
        rootLeash: SurfaceControl,
        logicalBounds: Rect,
        leashCorner: Float,
    ) {
        tx.reparent(childLeash, rootLeash)
            .show(childLeash)
            .setAlpha(childLeash, 1f)
            .setPosition(childLeash, 0f, 0f)
            .setMatrix(childLeash, 1f, 0f, 0f, 1f)
            .setWindowCrop(childLeash, logicalBounds.width(), logicalBounds.height())
            .setCornerRadius(childLeash, leashCorner)
    }

    private fun wrapTransitionFinish(
        transition: IBinder,
        finishCallback: Transitions.TransitionFinishCallback,
        watchdogMs: Long,
    ): Runnable {
        val done = AtomicBoolean(false)
        val finishOnce = Runnable {
            if (done.compareAndSet(false, true)) {
                mainExecutor.execute {
                    activeTransitionFinishers.remove(transition)
                    finishCallback.onTransitionFinished(null)
                }
            }
        }
        activeTransitionFinishers[transition] = finishOnce
        mainExecutor.executeDelayed(finishOnce, watchdogMs)
        return finishOnce
    }

    companion object {
        private val EMPHASIZED_DECEL = PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)
    }
}
