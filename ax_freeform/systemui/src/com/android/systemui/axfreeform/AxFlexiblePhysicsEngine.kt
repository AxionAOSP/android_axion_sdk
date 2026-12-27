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

import android.os.Handler
import android.os.Process
import android.view.Choreographer
import com.android.wm.shell.common.ShellExecutor
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class AxFlexiblePhysicsEngine(
    private val animHandler: Handler,
    private val callbackExecutor: ShellExecutor,
    private val listener: (x: Float, y: Float, scale: Float, cropLogicalH: Float, alpha: Float) -> Unit,
) {

    private class SpringChannel(
        private val posEpsilon: Float,
        private val velEpsilon: Float,
    ) {
        var value = 0f
        var velocity = 0f
        var target = 0f
        var startValue = 0f
        var stiffness = MODE_TO_NORMAL_STIFFNESS
        var dampingRatio = MODE_TO_NORMAL_DAMPING
        var active = false

        fun snap(v: Float) {
            value = v
            target = v
            startValue = v
            velocity = 0f
            active = false
        }

        fun animateTo(newTarget: Float, initialVel: Float, k: Float, zeta: Float) {
            startValue = value
            target = newTarget
            velocity = initialVel
            stiffness = k
            dampingRatio = zeta
            if (abs(newTarget - value) <= posEpsilon && abs(initialVel) <= velEpsilon) {
                snap(newTarget)
            } else {
                active = true
            }
        }

        fun retargetLive(newTarget: Float, k: Float, zeta: Float) {
            target = newTarget
            stiffness = k
            dampingRatio = zeta
            if (abs(newTarget - value) > posEpsilon || abs(velocity) > velEpsilon) {
                active = true
            }
        }

        fun step(dt: Float): Boolean {
            if (!active) return false
            val omega = sqrt(stiffness.toDouble()).toFloat()
            val c = 2.0f * dampingRatio * omega
            var remaining = dt
            while (remaining > 1e-5f) {
                val h = min(remaining, SUBSTEP_DT_SEC)
                val disp = value - target
                val accel = -stiffness * disp - c * velocity
                velocity += accel * h
                value += velocity * h
                remaining -= h
            }
            if (abs(target - value) <= posEpsilon && abs(velocity) <= velEpsilon) {
                value = target
                velocity = 0f
                active = false
            }
            return active
        }

        fun progress(): Float {
            val total = abs(target - startValue)
            if (total <= posEpsilon) return 1.0f
            val covered = abs(value - startValue)
            return min(1.0f, max(0.0f, covered / total))
        }
    }

    private val springX = SpringChannel(POS_EPSILON_PX, VEL_EPSILON_PX_S)
    private val springY = SpringChannel(POS_EPSILON_PX, VEL_EPSILON_PX_S)
    private val springScale = SpringChannel(SCALE_EPSILON, SCALE_EPSILON * 6f)
    private val springCropH = SpringChannel(POS_EPSILON_PX * 1.5f, VEL_EPSILON_PX_S * 1.5f)
    private val springAlpha = SpringChannel(ALPHA_EPSILON, ALPHA_EPSILON * 6f)

    private var choreographer: Choreographer? = null
    private var running = false
    private var priorityBoosted = false
    private var lastFrameTimeNanos = 0L

    private var earlyUnlockCallback: Runnable? = null
    private var earlyUnlockDispatched = false
    private var endCallback: Runnable? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            var dt = if (lastFrameTimeNanos == 0L) {
                0.008333f
            } else {
                (frameTimeNanos - lastFrameTimeNanos) * 1e-9f
            }
            lastFrameTimeNanos = frameTimeNanos
            if (dt <= 0f) dt = 0.008333f
            if (dt > MAX_FRAME_DT_SEC) dt = MAX_FRAME_DT_SEC

            val ax = springX.step(dt)
            val ay = springY.step(dt)
            val aScale = springScale.step(dt)
            val aCropH = springCropH.step(dt)
            val aAlpha = springAlpha.step(dt)

            listener(
                springX.value,
                springY.value,
                springScale.value,
                springCropH.value,
                springAlpha.value,
            )

            val earlyCb = earlyUnlockCallback
            if (!earlyUnlockDispatched && earlyCb != null) {
                val p = min(
                    min(springX.progress(), springY.progress()),
                    min(springScale.progress(), springCropH.progress()),
                )
                if (p >= EARLY_UNLOCK_PROGRESS) {
                    earlyUnlockDispatched = true
                    earlyUnlockCallback = null
                    callbackExecutor.execute(earlyCb)
                }
            }

            if (ax || ay || aScale || aCropH || aAlpha) {
                choreographer?.postFrameCallback(this)
            } else {
                running = false
                lastFrameTimeNanos = 0L
                val remEarly = earlyUnlockCallback
                earlyUnlockCallback = null
                if (!earlyUnlockDispatched && remEarly != null) {
                    earlyUnlockDispatched = true
                    callbackExecutor.execute(remEarly)
                }
                val done = endCallback
                endCallback = null
                if (done != null) {
                    callbackExecutor.execute(done)
                }
            }
        }
    }

    fun setImmediateState(x: Float, y: Float, scale: Float, cropLogicalH: Float, alpha: Float) {
        animHandler.post {
            cancelCallbacksInternal()
            springX.snap(x)
            springY.snap(y)
            springScale.snap(scale)
            springCropH.snap(cropLogicalH)
            springAlpha.snap(alpha)
            listener(x, y, scale, cropLogicalH, alpha)
        }
    }

    fun beginDrag(startX: Float, startY: Float, currentScale: Float, currentCropH: Float, isMini: Boolean) {
        animHandler.post {
            boostAnimThreadIfNeeded()
            cancelCallbacksInternal()
            springX.snap(startX)
            springY.snap(startY)
            springScale.snap(currentScale)
            springCropH.snap(currentCropH)
            springAlpha.snap(1.0f)
            springX.stiffness = if (isMini) DRAG_MINI_STIFFNESS else DRAG_NORMAL_STIFFNESS
            springX.dampingRatio = if (isMini) DRAG_MINI_DAMPING else DRAG_NORMAL_DAMPING
            springY.stiffness = springX.stiffness
            springY.dampingRatio = springX.dampingRatio
        }
    }

    fun updateDragTarget(targetX: Float, targetY: Float, isMini: Boolean) {
        animHandler.post {
            val k = if (isMini) DRAG_MINI_STIFFNESS else DRAG_NORMAL_STIFFNESS
            val z = if (isMini) DRAG_MINI_DAMPING else DRAG_NORMAL_DAMPING
            springX.retargetLive(targetX, k, z)
            springY.retargetLive(targetY, k, z)
            ensureLoopRunning()
        }
    }

    fun updateLiveResize(x: Float, y: Float, dampedScale: Float, dampedCropLogicalH: Float) {
        animHandler.post {
            cancelCallbacksInternal()
            springX.snap(x)
            springY.snap(y)
            springScale.snap(dampedScale)
            springCropH.snap(dampedCropLogicalH)
            springAlpha.snap(1.0f)
            listener(x, y, dampedScale, dampedCropLogicalH, 1.0f)
        }
    }

    fun animateTo(
        fromX: Float,
        fromY: Float,
        fromScale: Float,
        fromCropH: Float,
        fromAlpha: Float,
        useCurrentIfRunning: Boolean,
        toX: Float,
        toY: Float,
        toScale: Float,
        toCropH: Float,
        toAlpha: Float,
        velX: Float,
        velY: Float,
        stiffness: Float,
        dampingRatio: Float,
        onEarlyUnlock: Runnable?,
        onEnd: Runnable?,
    ) {
        animHandler.post {
            boostAnimThreadIfNeeded()
            val keepCurrent = useCurrentIfRunning && running
            val vx = if (keepCurrent) springX.velocity + velX else velX
            val vy = if (keepCurrent) springY.velocity + velY else velY
            val vs = if (keepCurrent) springScale.velocity else 0f
            val vc = if (keepCurrent) springCropH.velocity else 0f

            if (!keepCurrent) {
                springX.snap(fromX)
                springY.snap(fromY)
                springScale.snap(fromScale)
                springCropH.snap(fromCropH)
                springAlpha.snap(fromAlpha)
            }
            cancelCallbacksInternal()

            earlyUnlockCallback = onEarlyUnlock
            earlyUnlockDispatched = onEarlyUnlock == null
            endCallback = onEnd

            springX.animateTo(toX, clampVel(vx), stiffness, dampingRatio)
            springY.animateTo(toY, clampVel(vy), stiffness, dampingRatio)
            springScale.animateTo(toScale, vs, stiffness, dampingRatio)
            springCropH.animateTo(toCropH, vc, stiffness, dampingRatio)
            val alphaK = if (toAlpha >= springAlpha.value) {
                TRANSIT_ALPHA_OPEN_STIFFNESS
            } else {
                TRANSIT_ALPHA_CLOSE_STIFFNESS
            }
            springAlpha.animateTo(toAlpha, 0f, alphaK, 1.0f)

            listener(
                springX.value,
                springY.value,
                springScale.value,
                springCropH.value,
                springAlpha.value,
            )

            if (springX.active || springY.active || springScale.active ||
                springCropH.active || springAlpha.active
            ) {
                ensureLoopRunning()
            } else {
                val early = earlyUnlockCallback
                earlyUnlockCallback = null
                if (!earlyUnlockDispatched && early != null) {
                    earlyUnlockDispatched = true
                    callbackExecutor.execute(early)
                }
                val done = endCallback
                endCallback = null
                if (done != null) {
                    callbackExecutor.execute(done)
                }
            }
        }
    }

    fun cancel() {
        animHandler.post(this::cancelCallbacksInternal)
    }

    private fun cancelCallbacksInternal() {
        if (running) {
            choreographer?.removeFrameCallback(frameCallback)
            running = false
        }
        lastFrameTimeNanos = 0L
        val early = earlyUnlockCallback
        earlyUnlockCallback = null
        if (!earlyUnlockDispatched && early != null) {
            earlyUnlockDispatched = true
            callbackExecutor.execute(early)
        }
        val preemptedEnd = endCallback
        endCallback = null
        if (preemptedEnd != null) {
            callbackExecutor.execute(preemptedEnd)
        }
    }

    private fun ensureLoopRunning() {
        if (choreographer == null) {
            choreographer = Choreographer.getInstance()
        }
        if (!running) {
            running = true
            lastFrameTimeNanos = 0L
            choreographer?.postFrameCallback(frameCallback)
        }
    }

    private fun boostAnimThreadIfNeeded() {
        if (!priorityBoosted) {
            priorityBoosted = true
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        const val DRAG_NORMAL_STIFFNESS = 14251.0f
        const val DRAG_NORMAL_DAMPING = 0.70f
        const val DRAG_MINI_STIFFNESS = 12791.0f
        const val DRAG_MINI_DAMPING = 1.02f

        const val SETTLE_EDGE_STIFFNESS = 1421.0f
        const val SETTLE_EDGE_DAMPING = 1.22f

        const val MODE_TO_MINI_STIFFNESS = 265.0f
        const val MODE_TO_MINI_DAMPING = 0.88f
        const val MODE_TO_NORMAL_STIFFNESS = 420.0f
        const val MODE_TO_NORMAL_DAMPING = 1.04f
        const val SCALE_SNAP_STIFFNESS = 610.0f
        const val SCALE_SNAP_DAMPING = 0.94f
        const val TRANSIT_OPEN_STIFFNESS = 380.0f
        const val TRANSIT_OPEN_DAMPING = 0.88f
        const val TRANSIT_CLOSE_STIFFNESS = 560.0f
        const val TRANSIT_CLOSE_DAMPING = 1.02f

        private const val TRANSIT_ALPHA_OPEN_STIFFNESS = 1150.0f
        private const val TRANSIT_ALPHA_CLOSE_STIFFNESS = 840.0f

        const val MAX_FLING_VELOCITY_PX_S = 24000.0f
        const val EARLY_UNLOCK_PROGRESS = 0.70f

        private const val POS_EPSILON_PX = 0.45f
        private const val VEL_EPSILON_PX_S = 8.0f
        private const val SCALE_EPSILON = 0.0012f
        private const val ALPHA_EPSILON = 0.008f
        private const val MAX_FRAME_DT_SEC = 0.032f
        private const val SUBSTEP_DT_SEC = 0.004f

        fun computeDampedValue(
            rawVal: Float,
            minVal: Float,
            maxVal: Float,
            minDampLimit: Float,
            maxDampLimit: Float,
        ): Float {
            if (rawVal > maxVal) {
                val span = max(1e-4f, maxDampLimit - maxVal)
                val ratio = min(1.0f, (rawVal - maxVal) / (span * 2.1f))
                val oneMinus = ratio - 1.0f
                val arc = sqrt(max(0.0f, 2.0f - oneMinus * oneMinus)) - 1.0f
                return maxVal + span * max(0.0f, min(1.0f, arc))
            }
            if (rawVal < minVal) {
                val span = max(1e-4f, minVal - minDampLimit)
                val ratio = min(1.0f, (minVal - rawVal) / (span * 2.1f))
                val oneMinus = ratio - 1.0f
                val arc = sqrt(max(0.0f, 2.0f - oneMinus * oneMinus)) - 1.0f
                return minVal - span * max(0.0f, min(1.0f, arc))
            }
            return rawVal
        }

        private fun clampVel(v: Float): Float =
            max(-MAX_FLING_VELOCITY_PX_S, min(MAX_FLING_VELOCITY_PX_S, v))
    }
}
