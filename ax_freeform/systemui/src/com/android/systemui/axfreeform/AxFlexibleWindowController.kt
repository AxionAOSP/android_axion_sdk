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

import android.app.ActivityManager
import android.app.ActivityManager.RunningTaskInfo
import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.PendingIntent
import android.app.TaskInfo
import android.app.WindowConfiguration.ACTIVITY_TYPE_HOME
import android.app.WindowConfiguration.ACTIVITY_TYPE_RECENTS
import android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.app.WindowConfiguration.WINDOWING_MODE_PINNED
import android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED
import android.app.axfreeform.AxFreeformManager
import android.app.axfreeform.IAxFlexibleShellController
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.ArrayMap
import android.util.Slog
import android.view.AxFreeformWindowingHelper
import android.view.Display.DEFAULT_DISPLAY
import android.view.InputChannel
import android.view.InputDevice
import android.view.InputEvent
import android.view.InputEventReceiver
import android.view.InputMonitor
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.WindowInsets
import android.view.WindowManager
import android.window.TaskOrganizer
import android.window.WindowContainerTransaction
import com.android.internal.logging.InstanceIdSequence
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.ShellTaskOrganizer
import com.android.wm.shell.common.DisplayController
import com.android.wm.shell.common.DisplayImeController
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.freeform.AxFlexibleShellBridge
import com.android.wm.shell.shared.split.SplitScreenConstants.SNAP_TO_2_50_50
import com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_BOTTOM_OR_RIGHT
import com.android.wm.shell.shared.split.SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT
import com.android.wm.shell.splitscreen.SplitScreen
import com.android.wm.shell.splitscreen.SplitScreenController
import com.android.wm.shell.sysui.KeyguardChangeListener
import com.android.wm.shell.sysui.ShellController
import com.android.wm.shell.transition.Transitions
import java.util.Collections
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class AxFlexibleWindowController(
    private val context: Context,
    private val uiHandler: Handler,
    private val shellController: ShellController,
    private val taskOrganizer: ShellTaskOrganizer,
    private val rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
    private val displayController: DisplayController,
    private val displayImeController: DisplayImeController,
    private val transitions: Transitions,
    private val splitScreenController: Optional<SplitScreenController>,
    private val shellMainHandler: Handler,
    private val mainExecutor: ShellExecutor,
    private val animHandler: Handler,
) : DisplayController.OnDisplaysChangedListener,
    DisplayImeController.ImePositionProcessor,
    ShellTaskOrganizer.FocusListener,
    KeyguardChangeListener,
    AxFlexibleWindowSession.SessionHost,
    AxFlexibleTransitionController.TransitionHost {

    private data class PendingChildLaunch(
        val packageName: String,
        val activityName: String?,
        val userId: Int,
        val existingTaskId: Int,
        val pendingIntent: PendingIntent?,
        val fillInIntent: Intent?,
        val adoptedOnly: Boolean = false,
    )

    override val sessions = ArrayList<AxFlexibleWindowSession>()
    private val pendingChildLaunches = ArrayMap<AxFlexibleWindowSession, PendingChildLaunch>()
    private val pendingAdoptedTasks = android.util.SparseArray<RunningTaskInfo>()
    private val managedTaskIds: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())

    override var freeformManager: AxFreeformManager? = null
        private set
    private lateinit var overlayManager: AxFlexibleOverlayWindowManager
    override lateinit var gestureCoordinator: AxFlexibleGestureCoordinator
        private set
    private lateinit var transitionController: AxFlexibleTransitionController

    private var keyguardVisible = false
    private var conciseCaption = true
    private var autoMiniOutside = false
    private var gestureHaptics = true
    private val maxNormalWindows: Int
    private val maxMiniWindows: Int

    private var outsideInputMonitor: InputMonitor? = null
    private var outsideInputChannel: InputChannel? = null
    private var outsideInputReceiver: InputEventReceiver? = null

    private var pendingSplitPrimaryTaskId = -1
    private var pendingSplitPrimaryPos = SPLIT_POSITION_TOP_OR_LEFT
    private var pendingSplitEnteredUptimeMs = 0L
    private var outsideDownX = 0
    private var outsideDownY = 0
    private var outsideTouchStartedOutside = false
    private var navBarSwipeTracking = false
    private var imeVisible = false
    private var imeIsFloating = false
    private var imeShownTop = 0
    private val splitInstanceIdSeq = InstanceIdSequence(1 shl 16)
    private var lastRaiseUptimeMs = 0L

    init {
        var lowRam = false
        try {
            val am = context.getSystemService(ActivityManager::class.java)
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                lowRam = am.isLowRamDevice || (mi.totalMem / (1024L * 1024L)) < 4200L
            }
        } catch (_: Throwable) {
        }
        maxNormalWindows = if (lowRam) 2 else 3
        maxMiniWindows = if (lowRam) 1 else 2
    }

    fun init() {
        AxFlexibleShellBridge.setManagedTaskPredicate(this::isBridgeManagedTask)
        AxFlexibleShellBridge.setBeforeBackNavHook(this::onBeforeStartBackNavigation)
        freeformManager = AxFreeformManager.from(context)
        val cfg = context.resources.configuration
        overlayManager = AxFlexibleOverlayWindowManager(
            context,
            cfg,
            uiHandler,
            rootTdaOrganizer,
            DEFAULT_DISPLAY,
        )
        gestureCoordinator = AxFlexibleGestureCoordinator(
            context,
            overlayManager,
            object : AxFlexibleGestureCoordinator.ActionCallbacks {
                override fun onRequestMaximize(session: AxFlexibleWindowSession) =
                    requestMaximize(session)

                override fun onRequestFocus(session: AxFlexibleWindowSession) =
                    requestFocus(session)

                override fun onSyncTaskFocusable(
                    session: AxFlexibleWindowSession,
                    focusable: Boolean,
                ) = syncSessionTaskFocusable(session, focusable)

                override fun onVisualTargetChanged(
                    session: AxFlexibleWindowSession,
                    targetBounds: Rect,
                    targetScale: Float,
                ) {
                    if (!session.closing && !session.exitingToFullscreenOrSplit) {
                        freeformManager?.updateFlexibleTaskVisualState(
                            session.rootTaskId,
                            session.topLeafTaskId,
                            targetBounds,
                            targetScale,
                        )
                    }
                }

                override fun onVisualStateSettled(session: AxFlexibleWindowSession) =
                    onSessionVisualBoundsSettled(session)

                override fun resolveStashTargetY(
                    session: AxFlexibleWindowSession,
                    side: Int,
                    desiredY: Float,
                    minTop: Int,
                    maxTop: Int,
                ): Float = computeNonOverlappingStashY(session, side, desiredY, minTop, maxTop)
            },
        )
        transitionController = AxFlexibleTransitionController(
            context,
            mainExecutor,
            animHandler,
            this,
        )

        reloadUserSettings()
        registerSettingsObserver()
        refreshDisplayMetrics()
        displayController.addDisplayWindowListener(this)
        displayImeController.addPositionProcessor(this)
        taskOrganizer.addFocusListener(this)
        shellController.addKeyguardChangeListener(this)
        transitions.addHandler(transitionController)
        transitions.registerObserver(transitionController)
        registerCallStateCallback()
        freeformManager?.registerFlexibleShellController(shellBinder)
        sanitizeOrphanedFreeformTasksOnDefaultDisplay()
        mainExecutor.executeDelayed(::sanitizeOrphanedFreeformTasksOnDefaultDisplay, 400L)
    }

    private fun isBridgeManagedTask(taskInfo: TaskInfo?): Boolean {
        if (isManagedTask(taskInfo)) return true
        if (taskInfo == null || isAxPcModeOnDefaultDisplay()) return false
        return taskInfo.displayId == DEFAULT_DISPLAY &&
            taskInfo.windowingMode == WINDOWING_MODE_FREEFORM
    }

    override fun isManagedTask(taskInfo: TaskInfo?): Boolean {
        if (taskInfo == null) return false
        if (managedTaskIds.contains(taskInfo.taskId)) return true
        return taskInfo.hasParentTask() && managedTaskIds.contains(taskInfo.parentTaskId)
    }

    override fun markManagedTask(taskId: Int) {
        if (taskId > 0) managedTaskIds.add(taskId)
    }

    private fun isAxPcModeOnDefaultDisplay(): Boolean {
        return try {
            Settings.Global.getInt(context.contentResolver, "ax_pc_mode_enabled", 0) == 1 &&
                Settings.Global.getInt(context.contentResolver, "ax_pc_mode_target_display_id", -1) ==
                DEFAULT_DISPLAY
        } catch (_: Throwable) {
            false
        }
    }

    private fun sanitizeOrphanedFreeformTasksOnDefaultDisplay() {
        if (isAxPcModeOnDefaultDisplay()) return
        try {
            val running = taskOrganizer.getRunningTasks(DEFAULT_DISPLAY)
            var wct: WindowContainerTransaction? = null
            for (t in running) {
                if (t.windowingMode == WINDOWING_MODE_FREEFORM &&
                    !t.hasParentTask() &&
                    !isManagedTask(t) &&
                    t.token != null
                ) {
                    val tx = wct ?: WindowContainerTransaction().also { wct = it }
                    tx.setWindowingMode(t.token, WINDOWING_MODE_UNDEFINED)
                    tx.setBounds(t.token, Rect())
                }
            }
            wct?.let { taskOrganizer.applyTransaction(it) }
        } catch (e: Throwable) {
            Slog.w(TAG, "Failed sanitizing orphaned freeform tasks", e)
        }
    }

    override fun tryAdoptLaunchedFreeformTask(taskInfo: RunningTaskInfo): Boolean {
        if (keyguardVisible || isAxPcModeOnDefaultDisplay()) return false
        if (taskInfo.displayId != DEFAULT_DISPLAY || taskInfo.token == null) return false
        val hasOpenSession = sessions.any {
            !it.closing && !it.exitingToFullscreenOrSplit &&
                it.state != AxFlexibleWindowSession.STATE_BUBBLED
        }
        if (!hasOpenSession) return false

        val comp = AxFlexibleWindowSession.resolveOwnerComponent(taskInfo)
        val pkg = comp?.packageName ?: taskInfo.baseIntent?.component?.packageName
        if (pkg.isNullOrEmpty() ||
            AxFlexibleWindowSession.isSystemPromptOverlayPackage(pkg) ||
            AxFreeformWindowingHelper.isPackageBlacklisted(pkg) ||
            isInCallComponent(comp) ||
            isInCallComponent(taskInfo.topActivity)
        ) {
            return false
        }

        val adoptedId = taskInfo.taskId
        managedTaskIds.add(adoptedId)
        pendingAdoptedTasks.put(adoptedId, taskInfo)
        mainExecutor.execute {
            var handedOff = false
            try {
                val liveInfo = findRunningTaskOnDefaultDisplayById(adoptedId)
                if (liveInfo == null) {
                    return@execute
                }
                val existing = findSessionByPackage(pkg, taskInfo.userId)
                if (existing != null && !existing.closing) {
                    pendingAdoptedTasks.remove(adoptedId)
                    val rootInfo = existing.rootTaskInfo
                    if (rootInfo != null && liveInfo.token != null && !existing.ownsTask(adoptedId)) {
                        val wct = WindowContainerTransaction()
                        wct.reparent(liveInfo.token, rootInfo.token, true)
                        wct.setWindowingMode(liveInfo.token, WINDOWING_MODE_UNDEFINED)
                        wct.setBounds(liveInfo.token, existing.logicalBounds)
                        taskOrganizer.applyTransaction(wct)
                        handedOff = true
                    } else if (existing.ownsTask(adoptedId) ||
                        pendingChildLaunches[existing]?.existingTaskId == adoptedId
                    ) {
                        handedOff = true
                    }
                    focusAndRestoreExistingSession(existing, null, null, null, pkg)
                } else {
                    handedOff = launchAppOnMain(
                        pkg,
                        comp?.className,
                        taskInfo.userId,
                        adoptedId,
                        null,
                        null,
                        null,
                        adoptedOnly = true,
                    )
                }
            } finally {
                if (!handedOff) {
                    pendingAdoptedTasks.remove(adoptedId)
                    managedTaskIds.remove(adoptedId)
                }
            }
        }
        return true
    }

    override fun sanitizeOrphanFreeformTask(taskInfo: RunningTaskInfo) {
        if (isAxPcModeOnDefaultDisplay()) return
        val tok = taskInfo.token ?: return
        if (taskInfo.displayId != DEFAULT_DISPLAY ||
            taskInfo.hasParentTask() ||
            isManagedTask(taskInfo)
        ) {
            return
        }
        try {
            val wct = WindowContainerTransaction()
            wct.setWindowingMode(tok, WINDOWING_MODE_UNDEFINED)
            wct.setBounds(tok, Rect())
            taskOrganizer.applyTransaction(wct)
        } catch (_: Throwable) {
        }
    }

    override fun onHomeOrRecentsActivated() {
        tuckNormalWindowsForHomeOrRecents(fromNavGesture = false)
    }

    private fun tuckNormalWindowsForHomeOrRecents(fromNavGesture: Boolean) {
        if (pendingSplitPrimaryTaskId > 0) return
        val now = SystemClock.uptimeMillis()
        for (s in ArrayList(sessions)) {
            if (s.closing || s.exitingToFullscreenOrSplit) continue
            if (!fromNavGesture &&
                (!s.hasPlayedOpenAnimation || (now - s.lastInteractionUptimeMs) <= 650L)
            ) {
                continue
            }
            s.decorManager.dismissMenuIfNeeded()
            s.updateFocused(false)
            if (s.state == AxFlexibleWindowSession.STATE_NORMAL &&
                (fromNavGesture || (now - s.lastInteractionUptimeMs) > 650L)
            ) {
                onSessionEnterMini(s, s.miniCornerIndex)
            } else if (s.state != AxFlexibleWindowSession.STATE_NORMAL && s.taskFocusable) {
                syncSessionTaskFocusable(s, false)
            }
        }
    }

    private fun onBeforeStartBackNavigation(touchX: Float, touchY: Float, @Suppress("UNUSED_PARAMETER") swipeEdge: Int) {
        if (sessions.isEmpty() || keyguardVisible) return
        val rx = touchX.roundToInt()
        val ry = touchY.roundToInt()
        val focusedSession = sessions.lastOrNull {
            !it.closing && !it.exitingToFullscreenOrSplit &&
                it.state == AxFlexibleWindowSession.STATE_NORMAL &&
                (it.hasFocus || it.taskFocusable)
        } ?: return

        val bezelMarginPx = (18f * context.resources.displayMetrics.density).roundToInt()
        val inOuterBezel = rx <= bezelMarginPx || rx >= gestureCoordinator.screenW - bezelMarginPx
        if (focusedSession.hasFocus && !inOuterBezel && focusedSession.visualBounds.contains(rx, ry)) {
            return
        }

        for (s in sessions) {
            s.decorManager.dismissMenuIfNeeded()
            s.updateFocused(false)
        }

        try {
            val underlying = taskOrganizer.getRunningTasks(DEFAULT_DISPLAY).firstOrNull { t ->
                t.isVisible &&
                    !isManagedTask(t) &&
                    t.windowingMode != android.app.WindowConfiguration.WINDOWING_MODE_PINNED
            }
            if (underlying != null &&
                underlying.activityType != ACTIVITY_TYPE_HOME &&
                underlying.activityType != ACTIVITY_TYPE_RECENTS
            ) {
                ActivityTaskManager.getService().setFocusedTask(underlying.taskId)
            } else {
                for (s in sessions) {
                    if (s.state == AxFlexibleWindowSession.STATE_NORMAL && s.taskFocusable) {
                        syncSessionTaskFocusable(s, false)
                        mainExecutor.executeDelayed({
                            if (!s.closing && !s.exitingToFullscreenOrSplit &&
                                s.state == AxFlexibleWindowSession.STATE_NORMAL
                            ) {
                                syncSessionTaskFocusable(s, true)
                            }
                        }, 450L)
                    }
                }
            }
        } catch (t: Throwable) {
            Slog.w(TAG, "Failed transferring focus before edge-back navigation", t)
        }
    }

    private val shellBinder = object : IAxFlexibleShellController.Stub() {
        override fun launchFlexibleApp(
            packageName: String?,
            activityName: String?,
            userId: Int,
            startBounds: Rect?,
            pendingIntent: PendingIntent?,
            fillInIntent: Intent?,
        ) {
            val startCopy = startBounds?.let(::Rect)
            val fillCopy = fillInIntent?.let(::Intent)
            mainExecutor.execute {
                launchAppOnMain(
                    packageName,
                    activityName,
                    userId,
                    -1,
                    startCopy,
                    pendingIntent,
                    fillCopy,
                )
            }
        }

        override fun launchFlexibleTask(taskId: Int, startBounds: Rect?) {
            val startCopy = startBounds?.let(::Rect)
            mainExecutor.execute { launchExistingTaskOnMain(taskId, startCopy) }
        }

        override fun minimizeFlexibleTask(taskId: Int) {
            mainExecutor.execute {
                findSessionByAnyTaskId(taskId)?.let(::requestMinimizeToBubble)
            }
        }

        override fun restoreFlexibleTask(taskId: Int, startBounds: Rect?) {
            val startCopy = startBounds?.let(::Rect)
            mainExecutor.execute {
                findSessionByAnyTaskId(taskId)?.let { restoreSessionFromBubble(it, startCopy) }
            }
        }

        override fun maximizeFlexibleTask(taskId: Int) {
            mainExecutor.execute {
                findSessionByAnyTaskId(taskId)?.let(::requestMaximize)
            }
        }

        override fun closeFlexibleTask(taskId: Int) {
            mainExecutor.execute {
                findSessionByAnyTaskId(taskId)?.let(::requestClose)
            }
        }

        override fun closeAllFlexibleTasks() {
            mainExecutor.execute {
                ArrayList(sessions).forEach(::requestClose)
            }
        }

        override fun bringAllWindowsToBack() {
            mainExecutor.execute {
                for (s in sessions) {
                    if (s.state == AxFlexibleWindowSession.STATE_NORMAL) {
                        val side = if (s.visualBounds.centerX() < gestureCoordinator.screenW / 2) -1 else 1
                        gestureCoordinator.stashSession(s, side, 0f, 0f)
                    }
                }
            }
        }

        override fun moveFlexibleTaskToSplitScreen(taskId: Int, topOrLeft: Boolean) {
            mainExecutor.execute {
                findSessionByAnyTaskId(taskId)?.let { requestSplitScreen(it, topOrLeft) }
            }
        }
    }

    private fun launchExistingTaskOnMain(taskId: Int, startBounds: Rect?) {
        val existing = findSessionByAnyTaskId(taskId)
        if (existing != null) {
            focusAndRestoreExistingSession(existing, startBounds, null, null)
            return
        }
        val running = findRunningTaskOnDefaultDisplayById(taskId)
        if (running != null) {
            val comp = running.topActivity ?: running.baseActivity
            val pkg = comp?.packageName ?: running.baseIntent?.component?.packageName
            if (pkg.isNullOrEmpty() || AxFreeformWindowingHelper.isPackageBlacklisted(pkg)) return
            launchAppOnMain(pkg, comp?.className, running.userId, taskId, startBounds, null, null)
            return
        }
        val recent = findRecentTaskById(taskId) ?: return
        val comp = recent.topActivity ?: recent.baseActivity ?: recent.realActivity
        val pkg = comp?.packageName ?: recent.baseIntent?.component?.packageName
        if (pkg.isNullOrEmpty() || AxFreeformWindowingHelper.isPackageBlacklisted(pkg)) return
        launchAppOnMain(pkg, comp?.className, recent.userId, taskId, startBounds, null, null)
    }

    private fun launchAppOnMain(
        packageName: String?,
        activityName: String?,
        userId: Int,
        explicitTaskId: Int,
        startBounds: Rect?,
        pendingIntent: PendingIntent?,
        fillInIntent: Intent?,
        adoptedOnly: Boolean = false,
    ): Boolean {
        val resolvedUser = if (userId == UserHandle.USER_CURRENT || userId < 0) {
            ActivityManager.getCurrentUser()
        } else {
            userId
        }
        var pkg = packageName
        if (pkg.isNullOrEmpty() && pendingIntent != null) {
            pkg = pendingIntent.creatorPackage
        }
        if (pkg.isNullOrEmpty() || AxFreeformWindowingHelper.isPackageBlacklisted(pkg)) return false

        if (pendingSplitPrimaryTaskId > 0 && isPendingSplitSelectionWaiting()) {
            if (pairAppIntoPendingSplitScreen(
                    pkg,
                    activityName,
                    resolvedUser,
                    explicitTaskId,
                    pendingIntent,
                    fillInIntent,
                )
            ) {
                return false
            }
        }

        val existing = findSessionByPackage(pkg, resolvedUser)
        if (existing != null && !existing.closing) {
            focusAndRestoreExistingSession(existing, startBounds, pendingIntent, fillInIntent, pkg)
            return false
        }

        refreshDisplayMetrics()
        ensureNormalCapacity()

        val runningTask = when {
            explicitTaskId > 0 -> findRunningTaskOnDefaultDisplayById(explicitTaskId)
            pendingIntent == null -> findRunningStandardTaskByPackage(pkg, resolvedUser)
            else -> null
        }
        if (adoptedOnly && runningTask == null) {
            return false
        }

        val landscapeApp = resolveIsLandscapeApp(pkg, activityName, resolvedUser, runningTask)
        val display = displayController.getDisplay(DEFAULT_DISPLAY) ?: return false
        val screenW = gestureCoordinator.screenW
        val screenH = gestureCoordinator.screenH
        val maxDim = max(screenW, screenH)

        reloadUserSettings()
        val session = AxFlexibleWindowSession(
            context = context,
            config = context.resources.configuration,
            display = display,
            maxScreenDim = maxDim,
            uiHandler = uiHandler,
            rootTdaOrganizer = rootTdaOrganizer,
            mainExecutor = mainExecutor,
            animHandler = animHandler,
            initialPackageName = pkg,
            userId = resolvedUser,
            landscapeApp = landscapeApp,
            conciseCaption = conciseCaption,
            hapticsEnabled = gestureHaptics,
            appIcon = loadAppIcon(pkg, resolvedUser),
            launchStartBounds = startBounds,
            host = this,
        )

        val logical = AxFreeformWindowingHelper.getLogicalTaskBounds(screenW, screenH, landscapeApp)
        val initScale = gestureCoordinator.computeInitialNormalScale(logical, landscapeApp)
        val activeNormals = countSessionsInState(AxFlexibleWindowSession.STATE_NORMAL)
        val initVisual = AxFreeformWindowingHelper.computeScaledVisualBounds(
            screenW,
            screenH,
            gestureCoordinator.densityDpi,
            logical,
            initScale,
            activeNormals,
        )

        session.logicalBounds.set(logical)
        session.defaultLogicalH = logical.height().toFloat()
        session.currentCropLogicalH = logical.height().toFloat()
        session.savedNormalCropLogicalH = logical.height().toFloat()
        session.currentScale = initScale
        session.savedNormalScale = initScale
        val minMargin = (14f * gestureCoordinator.density).roundToInt()
        val maxLeft = max(minMargin, screenW - minMargin - initVisual.width())
        val maxTop = max(
            session.headerTopExtraPx + minMargin,
            screenH - minMargin - initVisual.height(),
        )
        var clampedLeft = initVisual.left.coerceIn(minMargin, maxLeft)
        var clampedTop = (initVisual.top + session.headerTopExtraPx).coerceIn(
            session.headerTopExtraPx + minMargin,
            maxTop,
        )
        val topNormal = sessions.lastOrNull {
            !it.closing && !it.exitingToFullscreenOrSplit &&
                it.state == AxFlexibleWindowSession.STATE_NORMAL
        }
        val overlapThreshold = (14f * gestureCoordinator.density).roundToInt()
        val stepOffset = (22f * gestureCoordinator.density).roundToInt()
        if (topNormal != null &&
            abs(clampedLeft - topNormal.visualBounds.left) < overlapThreshold &&
            abs(clampedTop - topNormal.visualBounds.top) < overlapThreshold
        ) {
            val nextLeft = if (clampedLeft + stepOffset <= maxLeft) {
                clampedLeft + stepOffset
            } else {
                max(minMargin, clampedLeft - stepOffset)
            }
            val nextTop = if (clampedTop + stepOffset <= maxTop) {
                clampedTop + stepOffset
            } else {
                max(session.headerTopExtraPx + minMargin, clampedTop - stepOffset)
            }
            clampedLeft = nextLeft
            clampedTop = nextTop
        }
        initVisual.offsetTo(clampedLeft, clampedTop)
        session.currentX = initVisual.left.toFloat()
        session.currentY = initVisual.top.toFloat()
        session.visualBounds.set(initVisual)
        session.savedNormalBounds.set(initVisual)
        session.hiddenForKeyguard = keyguardVisible

        for (other in sessions) {
            other.decorManager.dismissMenuIfNeeded()
            other.updateFocused(false)
        }
        sessions.add(session)
        syncOutsideTouchMonitor()
        pendingChildLaunches[session] = PendingChildLaunch(
            packageName = pkg,
            activityName = activityName,
            userId = resolvedUser,
            existingTaskId = runningTask?.taskId ?: explicitTaskId,
            pendingIntent = pendingIntent,
            fillInIntent = fillInIntent,
            adoptedOnly = adoptedOnly,
        )

        val req = TaskOrganizer.CreateRootTaskRequest()
            .setDisplayId(DEFAULT_DISPLAY)
            .setWindowingMode(WINDOWING_MODE_FREEFORM)
            .setRemoveWithTaskOrganizer(true)
        taskOrganizer.createRootTask(req, session)
        return true
    }

    private fun focusAndRestoreExistingSession(
        s: AxFlexibleWindowSession,
        startBounds: Rect?,
        pendingIntent: PendingIntent?,
        fillInIntent: Intent?,
        requestedPackage: String? = null,
    ) {
        if (!requestedPackage.isNullOrEmpty() && s.packageName != requestedPackage) {
            val targetChild = s.findChildTaskByPackage(requestedPackage)
            if (targetChild?.token != null) {
                s.promoteChildTaskOrder(targetChild.taskId)
                val wct = WindowContainerTransaction()
                wct.reorder(targetChild.token, true)
                taskOrganizer.applyTransaction(wct)
                syncTopLeafChromeAndOrientation(s, targetChild)
            }
        }
        val wasBubbled = s.state == AxFlexibleWindowSession.STATE_BUBBLED
        when (s.state) {
            AxFlexibleWindowSession.STATE_BUBBLED -> restoreSessionFromBubble(s, startBounds)
            AxFlexibleWindowSession.STATE_STASHED -> gestureCoordinator.unstashSession(s)
            AxFlexibleWindowSession.STATE_MINI -> {
                ensureNormalCapacity()
                gestureCoordinator.restoreFromMini(s)
            }
        }
        if (!wasBubbled) {
            requestFocus(s, forceReorder = true)
        }
        val rootInfo = s.rootTaskInfo
        if (pendingIntent != null && rootInfo != null) {
            try {
                val opts = ActivityOptions.makeBasic().apply {
                    setLaunchRootTask(rootInfo.token)
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                    )
                }
                val wct = WindowContainerTransaction()
                wct.sendPendingIntent(pendingIntent, fillInIntent, opts.toBundle())
                taskOrganizer.applyTransaction(wct)
            } catch (e: Exception) {
                Slog.w(TAG, "Failed delivering pendingIntent to existing flexible session", e)
            }
        }
    }

    override fun onRootTaskAppeared(
        session: AxFlexibleWindowSession,
        taskInfo: RunningTaskInfo,
        leash: SurfaceControl,
    ) {
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing) return
        managedTaskIds.add(rootInfo.taskId)

        val pending = pendingChildLaunches.remove(session) ?: return
        if (leash.isValid) {
            SurfaceControl.Transaction().use { tx ->
                tx.setAlpha(leash, 0f)
                    .setPosition(leash, session.currentX, session.currentY)
                    .setScale(leash, session.currentScale, session.currentScale)
                    .setWindowCrop(leash, session.logicalBounds.width(), session.logicalBounds.height())
                    .apply()
            }
        }

        val wct = WindowContainerTransaction()
        wct.setBounds(rootInfo.token, session.logicalBounds)
        wct.setAlwaysOnTop(rootInfo.token, true)
        wct.reorder(rootInfo.token, true, true)

        val existingTask = if (pending.existingTaskId > 0) {
            val adopted = pendingAdoptedTasks.get(pending.existingTaskId)
            pendingAdoptedTasks.remove(pending.existingTaskId)
            val live = findRunningTaskOnDefaultDisplayById(pending.existingTaskId)
            live ?: if (!pending.adoptedOnly) adopted else null
        } else {
            null
        }
        if (pending.adoptedOnly && existingTask?.token == null) {
            if (pending.existingTaskId > 0) {
                managedTaskIds.remove(pending.existingTaskId)
            }
            cleanupAndDeleteSession(session)
            return
        }
        if (existingTask?.token != null) {
            val splitCtrl = splitScreenController.orElse(null)
            if (splitCtrl != null && splitCtrl.isTaskInSplitScreen(existingTask.taskId)) {
                val pulledStage = splitCtrl.getStageOfTask(existingTask.taskId)
                val remainingStage = if (pulledStage == SplitScreen.STAGE_TYPE_MAIN) {
                    SplitScreen.STAGE_TYPE_SIDE
                } else {
                    SplitScreen.STAGE_TYPE_MAIN
                }
                splitCtrl.prepareExitSplitScreen(
                    wct,
                    remainingStage,
                    SplitScreenController.EXIT_REASON_UNKNOWN,
                )
            }
            managedTaskIds.add(existingTask.taskId)
            wct.reparent(existingTask.token, rootInfo.token, true)
            wct.setWindowingMode(existingTask.token, WINDOWING_MODE_UNDEFINED)
            wct.setBounds(existingTask.token, session.logicalBounds)
            val transit = transitions.startTransition(WindowManager.TRANSIT_CHANGE, wct, transitionController)
            transitionController.trackOpen(transit, session)
            return
        }

        val opts = ActivityOptions.makeBasic().apply {
            setLaunchRootTask(rootInfo.token)
            setLaunchBounds(session.logicalBounds)
            launchWindowingMode = WINDOWING_MODE_FREEFORM
            launchDisplayId = DEFAULT_DISPLAY
            setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
        }

        if (pending.pendingIntent != null) {
            wct.sendPendingIntent(pending.pendingIntent, pending.fillInIntent, opts.toBundle())
            val transit = transitions.startTransition(WindowManager.TRANSIT_OPEN, wct, transitionController)
            transitionController.trackOpen(transit, session)
            return
        }

        if (pending.existingTaskId > 0) {
            try {
                managedTaskIds.add(pending.existingTaskId)
                wct.startTask(pending.existingTaskId, opts.toBundle())
                val transit = transitions.startTransition(WindowManager.TRANSIT_OPEN, wct, transitionController)
                transitionController.trackOpen(transit, session)
                mainExecutor.executeDelayed({
                    if (sessions.contains(session) &&
                        session.childTasks.size() == 0 &&
                        !session.closing
                    ) {
                        managedTaskIds.remove(pending.existingTaskId)
                        cleanupAndDeleteSession(session)
                    }
                }, 2200L)
                return
            } catch (e: Throwable) {
                managedTaskIds.remove(pending.existingTaskId)
                Slog.w(TAG, "wct.startTask fallback to launchIntent for task=${pending.existingTaskId}", e)
            }
        }

        taskOrganizer.applyTransaction(wct)
        val launchIntent = buildLaunchIntent(pending.packageName, pending.activityName, pending.userId)
        if (launchIntent == null) {
            cleanupAndDeleteSession(session)
            return
        }
        try {
            context.startActivityAsUser(launchIntent, opts.toBundle(), UserHandle.of(pending.userId))
            mainExecutor.executeDelayed({
                if (sessions.contains(session) &&
                    session.childTasks.size() == 0 &&
                    !session.closing
                ) {
                    cleanupAndDeleteSession(session)
                }
            }, 2200L)
        } catch (e: Exception) {
            Slog.e(TAG, "Failed starting activity in flexible root task: ${pending.packageName}", e)
            cleanupAndDeleteSession(session)
        }
    }

    override fun onChildTaskAppeared(
        session: AxFlexibleWindowSession,
        taskInfo: RunningTaskInfo,
        leash: SurfaceControl,
    ) {
        managedTaskIds.add(taskInfo.taskId)
        if (isInCallComponent(taskInfo.topActivity)) {
            mainExecutor.execute { requestMaximize(session) }
            return
        }
        if (syncTopLeafChromeAndOrientation(session, taskInfo)) {
            safeNotifyTaskOperate(AxFreeformManager.OPERATE_ENTER_FREEFORM, taskInfo, false)
            return
        }
        val childBounds = taskInfo.configuration.windowConfiguration.bounds
        if (taskInfo.token != null && session.logicalBounds != childBounds) {
            val wct = WindowContainerTransaction()
            wct.setBounds(taskInfo.token, session.logicalBounds)
            taskOrganizer.applyTransaction(wct)
        }
        session.physics.setImmediateState(
            session.currentX,
            session.currentY,
            session.currentScale,
            session.currentCropLogicalH,
            1.0f,
        )
        onSessionVisualBoundsSettled(session)
        safeNotifyTaskOperate(AxFreeformManager.OPERATE_ENTER_FREEFORM, taskInfo, false)
    }

    override fun onChildTaskChanged(session: AxFlexibleWindowSession, taskInfo: RunningTaskInfo) {
        if (taskInfo.windowingMode == WINDOWING_MODE_PINNED) {
            managedTaskIds.remove(taskInfo.taskId)
            session.childTasks.remove(taskInfo.taskId)
            session.childLeashes.remove(taskInfo.taskId)
            session.childTaskOrder.remove(taskInfo.taskId)
            safeNotifyTaskOperate(AxFreeformManager.OPERATE_EXIT_FREEFORM, taskInfo, false)
            if (session.childTasks.size() == 0 && !session.closing) {
                cleanupAndDeleteSession(session)
            } else {
                session.topLeafTaskInfo?.let { syncTopLeafChromeAndOrientation(session, it) }
                onSessionVisualBoundsSettled(session)
            }
            return
        }
        managedTaskIds.add(taskInfo.taskId)

        if (!session.closing && !session.exitingToFullscreenOrSplit &&
            isInCallComponent(taskInfo.topActivity)
        ) {
            requestMaximize(session)
            return
        }

        if (taskInfo.taskId == session.topLeafTaskId &&
            syncTopLeafChromeAndOrientation(session, taskInfo)
        ) {
            return
        }

        val childBounds = taskInfo.configuration.windowConfiguration.bounds
        if (!session.exitingToFullscreenOrSplit &&
            taskInfo.token != null &&
            session.logicalBounds != childBounds
        ) {
            val wct = WindowContainerTransaction()
            wct.setBounds(taskInfo.token, session.logicalBounds)
            taskOrganizer.applyTransaction(wct)
        }
    }

    private fun applyDynamicOrientationSwitch(session: AxFlexibleWindowSession, toLandscape: Boolean) {
        val rootInfo = session.rootTaskInfo ?: return
        session.landscapeApp = toLandscape
        val screenW = gestureCoordinator.screenW
        val screenH = gestureCoordinator.screenH
        val newLogical = AxFreeformWindowingHelper.getLogicalTaskBounds(screenW, screenH, toLandscape)
        val newScale = gestureCoordinator.computeInitialNormalScale(newLogical, toLandscape)
        val newVisW = (newLogical.width() * newScale).roundToInt()
        val newVisH = (newLogical.height() * newScale).roundToInt()

        val oldCenterX = session.visualBounds.centerX().toFloat()
        val oldCenterY = session.visualBounds.centerY().toFloat()
        val density = context.resources.displayMetrics.density
        val margin = (12f * density).roundToInt()
        val minTop = (36f * density).roundToInt() + session.headerTopExtraPx
        val targetX = max(
            margin.toFloat(),
            min(max(margin, screenW - newVisW - margin).toFloat(), oldCenterX - newVisW * 0.5f),
        )
        val targetY = max(
            minTop.toFloat(),
            min(max(minTop, screenH - newVisH - margin * 2).toFloat(), oldCenterY - newVisH * 0.5f),
        )

        session.logicalBounds.set(newLogical)
        session.defaultLogicalH = newLogical.height().toFloat()
        session.savedNormalScale = newScale
        session.savedNormalCropLogicalH = newLogical.height().toFloat()
        session.savedNormalBounds.set(
            targetX.roundToInt(),
            targetY.roundToInt(),
            targetX.roundToInt() + newVisW,
            targetY.roundToInt() + newVisH,
        )

        val wct = WindowContainerTransaction()
        wct.setBounds(rootInfo.token, newLogical)
        for (i in 0 until session.childTasks.size()) {
            val child = session.childTasks.valueAt(i)
            if (child?.token != null) {
                wct.setBounds(child.token, newLogical)
            }
        }
        taskOrganizer.applyTransaction(wct)

        when (session.state) {
            AxFlexibleWindowSession.STATE_MINI -> {
                val mini = gestureCoordinator.computeMiniCornerBounds(session, session.miniCornerIndex)
                val miniScale = AxFreeformWindowingHelper.getMiniScale(screenW, screenH)
                session.physics.animateTo(
                    session.currentX, session.currentY, session.currentScale,
                    session.currentCropLogicalH, 1.0f,
                    true,
                    mini.left.toFloat(), mini.top.toFloat(),
                    miniScale, newLogical.height().toFloat(), 1.0f,
                    0f, 0f,
                    AxFlexiblePhysicsEngine.MODE_TO_MINI_STIFFNESS,
                    AxFlexiblePhysicsEngine.MODE_TO_MINI_DAMPING,
                    null,
                    Runnable { onSessionVisualBoundsSettled(session) },
                )
            }
            AxFlexibleWindowSession.STATE_NORMAL -> {
                session.physics.animateTo(
                    session.currentX, session.currentY, session.currentScale,
                    session.currentCropLogicalH, 1.0f,
                    true,
                    targetX, targetY, newScale, newLogical.height().toFloat(), 1.0f,
                    0f, 0f,
                    AxFlexiblePhysicsEngine.MODE_TO_NORMAL_STIFFNESS,
                    AxFlexiblePhysicsEngine.MODE_TO_NORMAL_DAMPING,
                    null,
                    Runnable { onSessionVisualBoundsSettled(session) },
                )
            }
            else -> session.currentCropLogicalH = newLogical.height().toFloat()
        }
    }

    private fun syncTopLeafChromeAndOrientation(
        session: AxFlexibleWindowSession,
        leafInfo: RunningTaskInfo,
    ): Boolean {
        if (session.closing || session.exitingToFullscreenOrSplit) return false
        val ownerComp = AxFlexibleWindowSession.resolveOwnerComponent(leafInfo)
        val topPkg = ownerComp?.packageName
            ?: leafInfo.baseIntent?.component?.packageName
        if (!topPkg.isNullOrEmpty() && topPkg != session.activeIconPackage) {
            session.activeIconPackage = topPkg
            session.updateChromeSettingsOnMain(
                session.conciseCaption,
                gestureHaptics,
                loadAppIcon(topPkg, session.userId),
                context.resources.configuration,
            )
        }
        val topAi = leafInfo.topActivityInfo
        if (topAi != null && session.rootTaskInfo != null) {
            val reqOrient = topAi.screenOrientation
            val fixedLand = ActivityInfo.isFixedOrientationLandscape(reqOrient)
            val fixedPort = ActivityInfo.isFixedOrientationPortrait(reqOrient)
            val wantsPort = fixedPort || (!fixedLand && session.landscapeApp && session.childTasks.size() <= 1 &&
                !resolveIsLandscapeApp(topPkg ?: session.packageName, leafInfo.topActivity?.className, session.userId, leafInfo))
            if ((fixedLand && !session.landscapeApp) || (wantsPort && session.landscapeApp)) {
                applyDynamicOrientationSwitch(session, fixedLand)
                return true
            }
        }
        return false
    }

    override fun onChildTaskVanished(session: AxFlexibleWindowSession, taskInfo: RunningTaskInfo) {
        managedTaskIds.remove(taskInfo.taskId)
        pendingAdoptedTasks.remove(taskInfo.taskId)
        freeformManager?.clearFlexibleTaskVisualState(-1, taskInfo.taskId)
        if (session.childTasks.size() == 0 && !session.exitingToFullscreenOrSplit && !session.closing) {
            safeNotifyTaskOperate(AxFreeformManager.OPERATE_CLOSE_FREEFORM, taskInfo, false)
            cleanupAndDeleteSession(session)
        } else if (!session.exitingToFullscreenOrSplit && !session.closing) {
            session.topLeafTaskInfo?.let { remainingTop ->
                if (!syncTopLeafChromeAndOrientation(session, remainingTop)) {
                    onSessionVisualBoundsSettled(session)
                }
            }
        }
    }

    override fun onRootTaskVanished(session: AxFlexibleWindowSession) {
        val leaf = session.topLeafTaskInfo
        if (leaf != null && !session.exitingToFullscreenOrSplit && !session.closing) {
            safeNotifyTaskOperate(AxFreeformManager.OPERATE_CLOSE_FREEFORM, leaf, false)
        }
        clearVisualStateInService(session)
        for (i in 0 until session.childTasks.size()) {
            val cid = session.childTasks.keyAt(i)
            managedTaskIds.remove(cid)
            pendingAdoptedTasks.remove(cid)
        }
        pendingChildLaunches.remove(session)?.let { pending ->
            if (pending.existingTaskId > 0) {
                managedTaskIds.remove(pending.existingTaskId)
                pendingAdoptedTasks.remove(pending.existingTaskId)
            }
        }
        session.rootTaskInfo?.let { managedTaskIds.remove(it.taskId) }
        sessions.remove(session)
        session.release()
        syncOutsideTouchMonitor()
    }

    override fun requestCommitLogicalHeight(session: AxFlexibleWindowSession, newLogicalHeight: Int) {
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing || session.exitingToFullscreenOrSplit) return
        val wct = WindowContainerTransaction()
        wct.setBounds(rootInfo.token, session.logicalBounds)
        for (i in 0 until session.childTasks.size()) {
            val child = session.childTasks.valueAt(i)
            if (child?.token != null) {
                wct.setBounds(child.token, session.logicalBounds)
            }
        }
        taskOrganizer.applyTransaction(wct)
    }

    fun syncSessionTaskFocusable(session: AxFlexibleWindowSession, focusable: Boolean) {
        if (Looper.myLooper() != shellMainHandler.looper) {
            mainExecutor.execute { syncSessionTaskFocusable(session, focusable) }
            return
        }
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing || session.exitingToFullscreenOrSplit) return
        if (!focusable) {
            session.updateFocused(false)
        }
        if (session.taskFocusable == focusable) return
        session.taskFocusable = focusable
        val wct = WindowContainerTransaction()
        wct.setFocusable(rootInfo.token, focusable)
        taskOrganizer.applyTransaction(wct)
    }

    override fun requestFocus(session: AxFlexibleWindowSession) {
        requestFocus(session, forceReorder = false)
    }

    private fun requestFocus(session: AxFlexibleWindowSession, forceReorder: Boolean) {
        if (Looper.myLooper() != shellMainHandler.looper) {
            mainExecutor.execute { requestFocus(session, forceReorder) }
            return
        }
        session.lastInteractionUptimeMs = SystemClock.uptimeMillis()
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing) return

        val shouldHoldInputFocus = session.state == AxFlexibleWindowSession.STATE_NORMAL
        val hadFocus = session.hasFocus && session.taskFocusable
        for (other in sessions) {
            if (other !== session) {
                other.decorManager.dismissMenuIfNeeded()
                other.updateFocused(false)
                if (other.state != AxFlexibleWindowSession.STATE_NORMAL && other.taskFocusable) {
                    syncSessionTaskFocusable(other, false)
                }
            }
        }
        session.updateFocused(shouldHoldInputFocus)

        val leaf = session.topLeafTaskInfo
        val wasTop = sessions.lastOrNull() === session
        if (!wasTop) {
            sessions.remove(session)
            sessions.add(session)
        }
        val now = SystemClock.uptimeMillis()
        if ((forceReorder || (!wasTop && sessions.size > 1)) &&
            (forceReorder || (now - lastRaiseUptimeMs) > 60L)
        ) {
            lastRaiseUptimeMs = now
            val wct = WindowContainerTransaction()
            if (shouldHoldInputFocus && !session.taskFocusable) {
                session.taskFocusable = true
                wct.setFocusable(rootInfo.token, true)
            }
            wct.setAlwaysOnTop(rootInfo.token, true)
            wct.reorder(rootInfo.token, true, true)
            val token = transitions.startTransition(
                WindowManager.TRANSIT_TO_FRONT,
                wct,
                transitionController,
            )
            transitionController.trackRaise(token, session)
            if (shouldHoldInputFocus && leaf != null) {
                try {
                    ActivityTaskManager.getService().setFocusedTask(leaf.taskId)
                } catch (_: Throwable) {
                }
            }
        } else if (shouldHoldInputFocus) {
            if (!session.taskFocusable) {
                syncSessionTaskFocusable(session, true)
            }
            if (leaf != null && !hadFocus) {
                try {
                    ActivityTaskManager.getService().setFocusedTask(leaf.taskId)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun requestSendBack(session: AxFlexibleWindowSession) {
        if (session.closing) return
        val rootInfo = session.rootTaskInfo
        if (!session.hasFocus && rootInfo != null) {
            requestFocus(session)
            mainExecutor.executeDelayed(this::injectBackKeyOnDefaultDisplay, 24L)
        } else {
            injectBackKeyOnDefaultDisplay()
        }
    }

    private fun injectBackKeyOnDefaultDisplay() {
        val im = context.getSystemService(InputManager::class.java) ?: return
        val now = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_FROM_SYSTEM or KeyEvent.FLAG_VIRTUAL_HARD_KEY
        val down = KeyEvent(
            now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK,
            0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD,
        ).apply { displayId = DEFAULT_DISPLAY }
        val up = KeyEvent(
            now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK,
            0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD,
        ).apply { displayId = DEFAULT_DISPLAY }
        im.injectInputEvent(down, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
        im.injectInputEvent(up, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
    }

    override fun requestSplitScreen(session: AxFlexibleWindowSession) {
        requestSplitScreen(session, true)
    }

    private fun requestSplitScreen(session: AxFlexibleWindowSession, topOrLeft: Boolean) {
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing || session.exitingToFullscreenOrSplit) return
        val topLeaf = session.topLeafTaskInfo ?: return
        val leafToken = topLeaf.token ?: return
        val splitCtrl = splitScreenController.orElse(null) ?: return

        if (pendingSplitPrimaryTaskId > 0 &&
            pendingSplitPrimaryTaskId != topLeaf.taskId &&
            isPendingSplitSelectionWaiting()
        ) {
            pairSecondSessionIntoSplitScreen(session)
            return
        }

        val splitPos = if (topOrLeft) SPLIT_POSITION_TOP_OR_LEFT else SPLIT_POSITION_BOTTOM_OR_RIGHT
        val fromRect = Rect(session.visualBounds)
        session.exitingToFullscreenOrSplit = true
        session.decorManager.dismissMenuIfNeeded()
        session.syncChromeGeometryOnMain(
            session.visualWidth,
            session.visualHeight,
            session.visualCornerRadiusPx,
        )
        clearVisualStateInService(session)

        val homeAlreadyTop = isHomeTopVisibleBehindFlexible()
        val wct = WindowContainerTransaction()
        wct.setAlwaysOnTop(rootInfo.token, false)
        wct.setFocusable(rootInfo.token, true)
        for (child in session.orderedChildTasks()) {
            if (child.token != null) {
                managedTaskIds.remove(child.taskId)
                wct.setFocusable(child.token, true)
                wct.reparent(child.token, null, !homeAlreadyTop)
                wct.setWindowingMode(child.token, WINDOWING_MODE_FULLSCREEN)
                wct.setBounds(child.token, Rect())
            }
        }

        topLeaf.configuration.windowConfiguration.windowingMode = WINDOWING_MODE_FULLSCREEN
        pendingSplitPrimaryTaskId = topLeaf.taskId
        pendingSplitPrimaryPos = splitPos
        pendingSplitEnteredUptimeMs = SystemClock.uptimeMillis()

        if (homeAlreadyTop) {
            taskOrganizer.applyTransaction(wct)
            cleanupAndDeleteSession(session)
            splitCtrl.requestEnterSplitSelect(topLeaf, splitPos, fromRect, false, null)
        } else {
            splitCtrl.requestEnterSplitSelect(topLeaf, splitPos, fromRect, true, wct)
            cleanupAndDeleteSession(session)
        }
    }

    private fun isPendingSplitSelectionWaiting(): Boolean {
        val primaryId = pendingSplitPrimaryTaskId
        if (primaryId <= 0) return false
        val splitCtrl = splitScreenController.orElse(null)
        if (splitCtrl != null && splitCtrl.isSplitScreenVisible) {
            pendingSplitPrimaryTaskId = -1
            return false
        }
        val justEntered = (SystemClock.uptimeMillis() - pendingSplitEnteredUptimeMs) < 900L
        if (!justEntered && !isHomeTopVisibleBehindFlexible(primaryId)) {
            pendingSplitPrimaryTaskId = -1
            return false
        }
        if (findRunningTaskOnDefaultDisplayById(primaryId) == null) {
            pendingSplitPrimaryTaskId = -1
            return false
        }
        return true
    }

    private fun hideSidebarIfExpanded() {
        try {
            val intent = Intent(AxFreeformManager.ACTION_HIDE_SIDEBAR).apply {
                setPackage(AxFreeformManager.FREEFORM_PACKAGE)
            }
            context.startServiceAsUser(intent, UserHandle.CURRENT)
        } catch (_: Throwable) {
        }
    }

    private fun pairAppIntoPendingSplitScreen(
        pkg: String,
        activityName: String?,
        resolvedUser: Int,
        explicitTaskId: Int,
        pendingIntent: PendingIntent?,
        fillInIntent: Intent?,
    ): Boolean {
        val primaryTaskId = pendingSplitPrimaryTaskId
        val primaryPos = pendingSplitPrimaryPos
        val splitCtrl = splitScreenController.orElse(null) ?: return false
        if (primaryTaskId <= 0) return false

        val existingSession = findSessionByPackage(pkg, resolvedUser)
        if (existingSession != null && !existingSession.closing) {
            val leaf = existingSession.topLeafTaskInfo
            if (leaf != null && leaf.taskId != primaryTaskId) {
                hideSidebarIfExpanded()
                pairSecondSessionIntoSplitScreen(existingSession)
                return true
            }
        }

        val runningTask = when {
            explicitTaskId > 0 -> findRunningTaskOnDefaultDisplayById(explicitTaskId)
            pendingIntent == null -> findRunningStandardTaskByPackage(pkg, resolvedUser)
            else -> null
        }
        if (runningTask != null && runningTask.taskId == primaryTaskId) {
            return false
        }

        pendingSplitPrimaryTaskId = -1
        hideSidebarIfExpanded()

        if (runningTask != null && runningTask.taskId > 0) {
            splitCtrl.startTasks(
                primaryTaskId,
                null,
                runningTask.taskId,
                null,
                primaryPos,
                SNAP_TO_2_50_50,
                null,
                splitInstanceIdSeq.newInstanceId(),
            )
            return true
        }

        val secondPos = if (primaryPos == SPLIT_POSITION_TOP_OR_LEFT) {
            SPLIT_POSITION_BOTTOM_OR_RIGHT
        } else {
            SPLIT_POSITION_TOP_OR_LEFT
        }
        val pi = pendingIntent ?: run {
            val launchIntent = buildLaunchIntent(pkg, activityName, resolvedUser)?.apply {
                if (fillInIntent != null) fillIn(fillInIntent, 0)
            } ?: return false
            PendingIntent.getActivityAsUser(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                null,
                UserHandle.of(resolvedUser),
            )
        }
        splitCtrl.startIntentAndTask(
            pi,
            resolvedUser,
            null,
            primaryTaskId,
            null,
            secondPos,
            SNAP_TO_2_50_50,
            null,
            splitInstanceIdSeq.newInstanceId(),
        )
        return true
    }

    private fun pairSecondSessionIntoSplitScreen(secondSession: AxFlexibleWindowSession) {
        val primaryTaskId = pendingSplitPrimaryTaskId
        val primaryPos = pendingSplitPrimaryPos
        pendingSplitPrimaryTaskId = -1

        val secondLeaf = secondSession.topLeafTaskInfo ?: return
        val splitCtrl = splitScreenController.orElse(null) ?: return
        val rootInfo = secondSession.rootTaskInfo ?: return
        if (primaryTaskId <= 0 || secondLeaf.token == null) return

        secondSession.exitingToFullscreenOrSplit = true
        secondSession.decorManager.dismissMenuIfNeeded()
        secondSession.syncChromeGeometryOnMain(
            secondSession.visualWidth,
            secondSession.visualHeight,
            secondSession.visualCornerRadiusPx,
        )
        clearVisualStateInService(secondSession)

        val wct = WindowContainerTransaction()
        wct.setAlwaysOnTop(rootInfo.token, false)
        wct.setFocusable(rootInfo.token, true)
        for (child in secondSession.orderedChildTasks()) {
            if (child.token != null) {
                managedTaskIds.remove(child.taskId)
                wct.setFocusable(child.token, true)
                wct.reparent(child.token, null, false)
                wct.setWindowingMode(child.token, WINDOWING_MODE_UNDEFINED)
                wct.setBounds(child.token, Rect())
            }
        }
        taskOrganizer.applyTransaction(wct)
        cleanupAndDeleteSession(secondSession)

        safeNotifyTaskOperate(AxFreeformManager.OPERATE_EXIT_FREEFORM, secondLeaf, false)

        splitCtrl.startTasks(
            primaryTaskId,
            null,
            secondLeaf.taskId,
            null,
            primaryPos,
            SNAP_TO_2_50_50,
            null,
            splitInstanceIdSeq.newInstanceId(),
        )
    }

    private fun isHomeTopVisibleBehindFlexible(ignoredTaskId: Int = -1): Boolean {
        return try {
            val tasks = ActivityTaskManager.getService().getTasks(20, false, false, DEFAULT_DISPLAY)
                ?: return false
            for (t in tasks) {
                if (isManagedTask(t) || (ignoredTaskId > 0 && t.taskId == ignoredTaskId)) continue
                return (t.activityType == ACTIVITY_TYPE_HOME ||
                    t.activityType == ACTIVITY_TYPE_RECENTS) && t.isVisible
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    override fun requestMaximize(session: AxFlexibleWindowSession) {
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing || session.exitingToFullscreenOrSplit) return
        val topLeaf = session.topLeafTaskInfo
        if (topLeaf?.token == null) {
            cleanupAndDeleteSession(session)
            return
        }
        session.exitingToFullscreenOrSplit = true
        session.decorManager.dismissMenuIfNeeded()
        session.syncChromeGeometryOnMain(
            session.visualWidth,
            session.visualHeight,
            session.visualCornerRadiusPx,
        )
        clearVisualStateInService(session)

        val fromRect = Rect(session.visualBounds)
        val fromCorner = session.visualCornerRadiusPx

        val wct = WindowContainerTransaction()
        wct.setAlwaysOnTop(rootInfo.token, false)
        wct.setFocusable(rootInfo.token, true)
        for (child in session.orderedChildTasks()) {
            if (child.token != null) {
                managedTaskIds.remove(child.taskId)
                wct.setFocusable(child.token, true)
                wct.reparent(child.token, null, true)
                wct.setWindowingMode(child.token, WINDOWING_MODE_FULLSCREEN)
                wct.setBounds(child.token, Rect())
                wct.reorder(child.token, true)
            }
        }
        val token = transitions.startTransition(Transitions.TRANSIT_MAXIMIZE, wct, transitionController)
        transitionController.trackMaximize(
            token,
            AxFlexibleTransitionController.MaximizeSpec(topLeaf.taskId, fromRect, fromCorner, session),
        )
        scheduleSessionExitCleanupWatchdog(session)
        safeNotifyTaskOperate(AxFreeformManager.OPERATE_MAXIMIZE_TO_FULLSCREEN, topLeaf, false)
    }

    override fun requestMinimizeToBubble(session: AxFlexibleWindowSession) {
        if (session.closing ||
            session.state == AxFlexibleWindowSession.STATE_BUBBLED ||
            session.rootTaskInfo == null
        ) {
            return
        }
        val leaf = session.topLeafTaskInfo
        if (session.state == AxFlexibleWindowSession.STATE_NORMAL) {
            session.savedNormalBounds.set(session.visualBounds)
            session.savedNormalScale = session.currentScale
            session.savedNormalCropLogicalH = session.currentCropLogicalH
        }
        session.decorManager.dismissMenuIfNeeded()
        syncSessionTaskFocusable(session, false)
        clearVisualStateInService(session)

        val screenW = gestureCoordinator.screenW
        val toRight = session.visualBounds.centerX() >= screenW / 2
        val targetX = if (toRight) screenW - 72f else 16f
        val targetY = session.visualBounds.centerY().toFloat()

        session.readyForShadow = false
        session.physics.animateTo(
            session.currentX, session.currentY, session.currentScale,
            session.currentCropLogicalH, 1.0f,
            true,
            targetX, targetY, 0.16f, session.currentCropLogicalH, 0.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.TRANSIT_CLOSE_STIFFNESS,
            AxFlexiblePhysicsEngine.TRANSIT_CLOSE_DAMPING,
            null,
            Runnable {
                mainExecutor.execute {
                    session.state = AxFlexibleWindowSession.STATE_BUBBLED
                    session.readyForShadow = true
                    session.syncChromeGeometryOnMain(
                        session.visualWidth,
                        session.visualHeight,
                        session.visualCornerRadiusPx,
                    )
                    session.rootTaskInfo?.let { rootInfo ->
                        val wct = WindowContainerTransaction()
                        wct.setAlwaysOnTop(rootInfo.token, false)
                        wct.reorder(rootInfo.token, false)
                        taskOrganizer.applyTransaction(wct)
                    }
                    if (leaf != null) {
                        safeNotifyTaskOperate(AxFreeformManager.OPERATE_MINIMIZE_TO_BUBBLE, leaf, true)
                    }
                    syncOutsideTouchMonitor()
                }
            },
        )
    }

    override fun restoreSessionFromBubble(session: AxFlexibleWindowSession, bubbleBounds: Rect?) {
        val rootInfo = session.rootTaskInfo ?: return
        if (session.closing) return
        ensureNormalCapacity()

        session.state = AxFlexibleWindowSession.STATE_NORMAL
        session.hasPlayedOpenAnimation = true
        session.stashedSide = 0
        syncOutsideTouchMonitor()

        if (sessions.lastOrNull() !== session) {
            sessions.remove(session)
            sessions.add(session)
        }

        for (other in sessions) {
            if (other !== session) {
                other.decorManager.dismissMenuIfNeeded()
                other.updateFocused(false)
                if (other.state != AxFlexibleWindowSession.STATE_NORMAL && other.taskFocusable) {
                    syncSessionTaskFocusable(other, false)
                }
            }
        }
        session.taskFocusable = true
        session.updateFocused(true)

        val wct = WindowContainerTransaction()
        wct.setAlwaysOnTop(rootInfo.token, true)
        wct.setFocusable(rootInfo.token, true)
        wct.reorder(rootInfo.token, true, true)
        taskOrganizer.applyTransaction(wct)
        session.topLeafTaskInfo?.let { leaf ->
            try {
                ActivityTaskManager.getService().setFocusedTask(leaf.taskId)
            } catch (_: Throwable) {
            }
        }

        val targetScale = if (session.savedNormalScale > 0.34f) {
            session.savedNormalScale
        } else {
            gestureCoordinator.computeInitialNormalScale(session.logicalBounds, session.landscapeApp)
        }
        val targetCropH = if (session.savedNormalCropLogicalH > 180f) {
            session.savedNormalCropLogicalH
        } else {
            session.defaultLogicalH
        }
        val targetRect = if (!session.savedNormalBounds.isEmpty) {
            session.savedNormalBounds
        } else {
            AxFreeformWindowingHelper.computeScaledVisualBounds(
                gestureCoordinator.screenW,
                gestureCoordinator.screenH,
                gestureCoordinator.densityDpi,
                session.logicalBounds,
                targetScale,
                0,
            )
        }

        val startX = if (bubbleBounds != null && !bubbleBounds.isEmpty) {
            bubbleBounds.left.toFloat()
        } else {
            targetRect.centerX().toFloat()
        }
        val startY = if (bubbleBounds != null && !bubbleBounds.isEmpty) {
            bubbleBounds.top.toFloat()
        } else {
            targetRect.centerY().toFloat()
        }

        session.readyForShadow = false
        session.physics.animateTo(
            startX, startY, 0.16f, targetCropH, 0.15f,
            false,
            targetRect.left.toFloat(), targetRect.top.toFloat(), targetScale, targetCropH, 1.0f,
            0f, 0f,
            AxFlexiblePhysicsEngine.TRANSIT_OPEN_STIFFNESS,
            AxFlexiblePhysicsEngine.TRANSIT_OPEN_DAMPING,
            Runnable {
                session.syncChromeGeometryOnMain(
                    targetRect.width(),
                    targetRect.height(),
                    session.visualCornerRadiusPx,
                )
            },
            Runnable {
                session.readyForShadow = true
                session.physics.setImmediateState(
                    targetRect.left.toFloat(),
                    targetRect.top.toFloat(),
                    targetScale,
                    targetCropH,
                    1.0f,
                )
                onSessionVisualBoundsSettled(session)
            },
        )

        session.topLeafTaskInfo?.let { leaf ->
            safeNotifyTaskOperate(AxFreeformManager.OPERATE_RESTORE_FROM_BUBBLE, leaf, true)
        }
    }

    override fun requestClose(session: AxFlexibleWindowSession) {
        if (session.closing) return
        session.closing = true
        session.decorManager.dismissMenuIfNeeded()
        clearVisualStateInService(session)

        val leaf = session.topLeafTaskInfo
        val wct = WindowContainerTransaction()
        var hasChildTokens = false
        for (i in 0 until session.childTasks.size()) {
            val child = session.childTasks.valueAt(i)
            if (child?.token != null) {
                wct.removeTask(child.token)
                hasChildTokens = true
            }
        }
        if (leaf != null) {
            safeNotifyTaskOperate(AxFreeformManager.OPERATE_CLOSE_FREEFORM, leaf, false)
        }
        if (session.state == AxFlexibleWindowSession.STATE_BUBBLED) {
            if (hasChildTokens) {
                taskOrganizer.applyTransaction(wct)
            }
            cleanupAndDeleteSession(session)
            return
        }
        scheduleSessionExitCleanupWatchdog(session)
        if (hasChildTokens) {
            val token = transitions.startTransition(WindowManager.TRANSIT_CLOSE, wct, transitionController)
            transitionController.trackClose(token, session)
        } else {
            transitionController.runStandaloneCloseShrink(session, null)
        }
    }

    private fun scheduleSessionExitCleanupWatchdog(
        session: AxFlexibleWindowSession,
        delayMs: Long = 900L,
    ) {
        shellMainHandler.postDelayed(
            {
                if (sessions.contains(session) &&
                    (session.closing || session.exitingToFullscreenOrSplit)
                ) {
                    cleanupAndDeleteSession(session)
                }
            },
            delayMs,
        )
    }

    override fun cleanupAndDeleteSession(session: AxFlexibleWindowSession) {
        clearVisualStateInService(session)
        sessions.remove(session)
        pendingChildLaunches.remove(session)?.let { pending ->
            if (pending.existingTaskId > 0) {
                managedTaskIds.remove(pending.existingTaskId)
                pendingAdoptedTasks.remove(pending.existingTaskId)
            }
        }
        for (i in 0 until session.childTasks.size()) {
            val cid = session.childTasks.keyAt(i)
            managedTaskIds.remove(cid)
            pendingAdoptedTasks.remove(cid)
        }
        session.rootTaskInfo?.let { rootInfo ->
            managedTaskIds.remove(rootInfo.taskId)
            try {
                taskOrganizer.deleteRootTask(rootInfo.token)
            } catch (_: Exception) {
            }
        }
        session.release()
        syncOutsideTouchMonitor()
    }

    override fun onSessionDragStart(session: AxFlexibleWindowSession, rawX: Float, rawY: Float) =
        gestureCoordinator.onDragStart(session, rawX, rawY)

    override fun onSessionDragMove(
        session: AxFlexibleWindowSession,
        rawX: Float,
        rawY: Float,
        dx: Float,
        dy: Float,
    ) = gestureCoordinator.onDragMove(session, rawX, rawY, dx, dy)

    override fun onSessionDragEnd(
        session: AxFlexibleWindowSession,
        rawX: Float,
        rawY: Float,
        vx: Float,
        vy: Float,
    ) = gestureCoordinator.onDragEnd(session, rawX, rawY, vx, vy)

    override fun onSessionResizeStart(
        session: AxFlexibleWindowSession,
        resizeEdge: Int,
        rawX: Float,
        rawY: Float,
    ) = gestureCoordinator.onResizeStart(session, resizeEdge, rawX, rawY)

    override fun onSessionResizeMove(
        session: AxFlexibleWindowSession,
        resizeEdge: Int,
        rawX: Float,
        rawY: Float,
        totalDx: Float,
        totalDy: Float,
    ) = gestureCoordinator.onResizeMove(session, resizeEdge, rawX, rawY, totalDx, totalDy)

    override fun onSessionResizeEnd(session: AxFlexibleWindowSession, resizeEdge: Int) =
        gestureCoordinator.onResizeEnd(session, resizeEdge)

    override fun onSessionEnterMini(session: AxFlexibleWindowSession, cornerIndex: Int) {
        ensureMiniCapacity(session)
        gestureCoordinator.enterMiniWindow(session, cornerIndex.coerceIn(0, 3))
    }

    override fun onSessionRestoreFromMini(session: AxFlexibleWindowSession) {
        ensureNormalCapacity()
        gestureCoordinator.restoreFromMini(session)
    }

    override fun onSessionUnstash(session: AxFlexibleWindowSession) =
        gestureCoordinator.unstashSession(session)

    override fun onSessionStashedVerticalMove(session: AxFlexibleWindowSession, dy: Float) =
        gestureCoordinator.moveStashedVertically(session, dy)

    override fun reapplyAllOpenSessionsSurfaceState() {
        if (sessions.isEmpty()) return
        SurfaceControl.Transaction().use { tx ->
            var applied = false
            for (s in sessions) {
                if (!s.closing && !s.exitingToFullscreenOrSplit && s.hasPlayedOpenAnimation) {
                    s.reapplyLiveSurfaceStateOnMain(tx)
                    applied = true
                }
            }
            if (applied) {
                tx.apply()
            }
        }
    }

    override fun onSessionVisualBoundsSettled(session: AxFlexibleWindowSession) {
        if (!session.closing && !session.exitingToFullscreenOrSplit) {
            freeformManager?.updateFlexibleTaskVisualState(
                session.rootTaskId,
                session.topLeafTaskId,
                session.visualBounds,
                session.currentScale,
            )
        }
    }

    private fun safeNotifyTaskOperate(type: Int, taskInfo: RunningTaskInfo, isFromMinimize: Boolean) {
        try {
            freeformManager?.notifyFlexibleTaskOperate(type, taskInfo, isFromMinimize)
        } catch (e: Exception) {
            Slog.w(TAG, "notifyFlexibleTaskOperate failed for task=${taskInfo.taskId}", e)
        }
    }

    private fun clearVisualStateInService(session: AxFlexibleWindowSession) {
        val mgr = freeformManager ?: return
        mgr.clearFlexibleTaskVisualState(session.rootTaskId, session.topLeafTaskId)
        for (i in 0 until session.childTasks.size()) {
            mgr.clearFlexibleTaskVisualState(-1, session.childTasks.keyAt(i))
        }
    }

    private fun syncOutsideTouchMonitor() {
        val needMonitor = sessions.any {
            !it.closing && !it.exitingToFullscreenOrSplit &&
                it.state != AxFlexibleWindowSession.STATE_BUBBLED
        }
        if (needMonitor) {
            if (outsideInputReceiver != null) return
            try {
                val im = context.getSystemService(InputManager::class.java) ?: return
                val shellLooper = shellMainHandler.looper ?: return
                val monitor = im.monitorGestureInput("ax-flexible-outside", DEFAULT_DISPLAY)
                val channel = monitor.inputChannel
                outsideInputMonitor = monitor
                outsideInputChannel = channel
                outsideInputReceiver = object : InputEventReceiver(channel, shellLooper) {
                    override fun onInputEvent(event: InputEvent) {
                        if (event is MotionEvent) {
                            when (event.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    handleGlobalPointerDown(
                                        event.rawX.roundToInt(),
                                        event.rawY.roundToInt(),
                                    )
                                }
                                MotionEvent.ACTION_MOVE -> {
                                    handleGlobalPointerMove(
                                        event.rawX.roundToInt(),
                                        event.rawY.roundToInt(),
                                    )
                                }
                                MotionEvent.ACTION_UP -> {
                                    handleGlobalPointerUp(
                                        event.rawX.roundToInt(),
                                        event.rawY.roundToInt(),
                                    )
                                }
                                MotionEvent.ACTION_CANCEL -> {
                                    outsideTouchStartedOutside = false
                                    navBarSwipeTracking = false
                                }
                            }
                        }
                        finishInputEvent(event, false)
                    }
                }
            } catch (t: Throwable) {
                Slog.w(TAG, "Failed registering outside touch monitor", t)
            }
        } else {
            outsideInputReceiver?.dispose()
            outsideInputReceiver = null
            outsideInputChannel = null
            outsideInputMonitor?.dispose()
            outsideInputMonitor = null
        }
    }

    private fun handleGlobalPointerDown(rawX: Int, rawY: Int) {
        if (sessions.isEmpty() || keyguardVisible) return
        val density = context.resources.displayMetrics.density
        val anyImeActive = imeVisible || sessions.any { it.imeShifted }
        val navStripHeight = if (anyImeActive) (18f * density).roundToInt() else (44f * density).roundToInt()
        val navStripTop = gestureCoordinator.screenH - navStripHeight
        navBarSwipeTracking = rawY >= navStripTop
        if (navBarSwipeTracking) {
            outsideDownX = rawX
            outsideDownY = rawY
        }
        var topVisibleIdx = -1
        var hitIdx = -1
        var hitChrome = false
        for (i in sessions.size - 1 downTo 0) {
            val s = sessions[i]
            if (s.closing || s.exitingToFullscreenOrSplit || s.hiddenForKeyguard ||
                s.state == AxFlexibleWindowSession.STATE_BUBBLED
            ) {
                continue
            }
            if (topVisibleIdx < 0) topVisibleIdx = i
            val insideChrome = s.decorManager.containsScreenTouch(rawX, rawY, s.currentX, s.currentY)
            val insideBody = s.state != AxFlexibleWindowSession.STATE_STASHED &&
                s.visualBounds.contains(rawX, rawY)
            if (insideBody || insideChrome) {
                hitIdx = i
                hitChrome = insideChrome
                break
            }
        }

        if (hitIdx >= 0) {
            outsideTouchStartedOutside = false
            val hitSession = sessions[hitIdx]
            if (!hitChrome && pendingSplitPrimaryTaskId > 0 && isPendingSplitSelectionWaiting()) {
                val leaf = hitSession.topLeafTaskInfo
                if (leaf != null && leaf.taskId != pendingSplitPrimaryTaskId) {
                    try {
                        outsideInputMonitor?.pilferPointers()
                    } catch (_: Throwable) {
                    }
                    pairSecondSessionIntoSplitScreen(hitSession)
                    return
                }
            }
            if (hitIdx < topVisibleIdx || !hitSession.hasFocus) {
                requestFocus(hitSession)
            }
            return
        }

        if (anyImeActive) {
            val fallbackImeTop = (gestureCoordinator.screenH * 0.50f).roundToInt()
            val effectiveImeTop = if (imeShownTop in 1 until gestureCoordinator.screenH) {
                imeShownTop
            } else {
                fallbackImeTop
            }
            val imeTouchTop = effectiveImeTop - (36f * density).roundToInt()
            if (imeIsFloating || rawY >= imeTouchTop) {
                outsideTouchStartedOutside = false
                for (s in sessions) {
                    s.decorManager.dismissMenuIfNeeded()
                }
                return
            }
        }

        outsideTouchStartedOutside = true
        outsideDownX = rawX
        outsideDownY = rawY
        val now = SystemClock.uptimeMillis()
        for (s in ArrayList(sessions)) {
            s.decorManager.dismissMenuIfNeeded()
            s.updateFocused(false)
            if (s.imeShifted) {
                gestureCoordinator.onImeVisibilityChanged(s, false, gestureCoordinator.screenH)
            }
            if (s.state != AxFlexibleWindowSession.STATE_NORMAL && s.taskFocusable) {
                syncSessionTaskFocusable(s, false)
            }
            if (autoMiniOutside &&
                s.state == AxFlexibleWindowSession.STATE_NORMAL &&
                !s.closing && !s.exitingToFullscreenOrSplit &&
                (now - s.lastInteractionUptimeMs) > 350L
            ) {
                onSessionEnterMini(s, s.miniCornerIndex)
            }
        }
    }

    private fun handleGlobalPointerMove(rawX: Int, rawY: Int) {
        if (!navBarSwipeTracking) return
        val density = context.resources.displayMetrics.density
        val dy = rawY - outsideDownY
        val dx = rawX - outsideDownX
        val upwardThresholdPx = (18f * density).roundToInt()
        if (dy <= -upwardThresholdPx && abs(dy) > abs(dx)) {
            navBarSwipeTracking = false
            tuckNormalWindowsForHomeOrRecents(fromNavGesture = true)
        } else if (abs(dx) > (32f * density).roundToInt() && abs(dx) > abs(dy) * 2) {
            navBarSwipeTracking = false
        }
    }

    override fun onFocusTaskChanged(taskInfo: RunningTaskInfo?) {
        if (taskInfo == null || !taskInfo.isFocused) return
        val focusedNonFlexible = !isManagedTask(taskInfo)
        for (s in ArrayList(sessions)) {
            if (s.ownsTaskInfo(taskInfo)) {
                s.updateFocused(true)
            } else {
                val wasFocused = s.hasFocus
                s.decorManager.dismissMenuIfNeeded()
                s.updateFocused(false)
                if (s.imeShifted) {
                    gestureCoordinator.onImeVisibilityChanged(s, false, gestureCoordinator.screenH)
                }
                if (focusedNonFlexible &&
                    s.state != AxFlexibleWindowSession.STATE_NORMAL &&
                    s.taskFocusable
                ) {
                    syncSessionTaskFocusable(s, false)
                }
                if (wasFocused && focusedNonFlexible && autoMiniOutside &&
                    s.state == AxFlexibleWindowSession.STATE_NORMAL &&
                    !s.closing && !s.exitingToFullscreenOrSplit &&
                    (SystemClock.uptimeMillis() - s.lastInteractionUptimeMs) > 350L
                ) {
                    onSessionEnterMini(s, s.miniCornerIndex)
                }
            }
        }
        if (focusedNonFlexible &&
            taskInfo.taskId != pendingSplitPrimaryTaskId &&
            taskInfo.activityType != ACTIVITY_TYPE_HOME &&
            taskInfo.activityType != ACTIVITY_TYPE_RECENTS
        ) {
            pendingSplitPrimaryTaskId = -1
        }
    }

    private fun handleGlobalPointerUp(rawX: Int, rawY: Int) {
        navBarSwipeTracking = false
        if (!outsideTouchStartedOutside) return
        outsideTouchStartedOutside = false
        if (pendingSplitPrimaryTaskId <= 0) return
        if ((SystemClock.uptimeMillis() - pendingSplitEnteredUptimeMs) < 450L) return
        val sidebarExpanded = try {
            Settings.Secure.getIntForUser(
                context.contentResolver,
                AxFreeformManager.SETTING_SIDEBAR_EXPANDED,
                0,
                UserHandle.USER_CURRENT,
            ) == 1
        } catch (_: Throwable) {
            false
        }
        if (sidebarExpanded) return
        val density = context.resources.displayMetrics.density
        val slopPx = (24f * density).roundToInt()
        val inTopStagedIconZone = rawY <= (210f * density).roundToInt()
        val inBottomCancelZone = rawY >= gestureCoordinator.screenH - (165f * density).roundToInt()
        if (abs(rawX - outsideDownX) <= slopPx &&
            abs(rawY - outsideDownY) <= slopPx &&
            (inTopStagedIconZone || inBottomCancelZone)
        ) {
            pendingSplitPrimaryTaskId = -1
        }
    }

    override fun onDisplayConfigurationChanged(displayId: Int, newConfig: Configuration) {
        if (displayId != DEFAULT_DISPLAY) return
        val oldW = gestureCoordinator.screenW
        val oldH = gestureCoordinator.screenH
        refreshDisplayMetrics()
        val newW = gestureCoordinator.screenW
        val newH = gestureCoordinator.screenH

        for (s in sessions) {
            s.updateChromeSettingsOnMain(conciseCaption, gestureHaptics, s.cachedAppIcon, newConfig)
        }
        if (oldW == newW && oldH == newH) return

        val density = context.resources.displayMetrics.density
        for (s in sessions) {
            if (s.closing) continue
            if (s.imeShifted && s.cropLogicalHBeforeIme > 100f) {
                s.currentCropLogicalH = s.cropLogicalHBeforeIme
            }
            s.imeShifted = false
            s.cropLogicalHBeforeIme = 0f

            val margin = (12f * density).roundToInt()
            val minTop = (36f * density).roundToInt() + s.headerTopExtraPx
            val bottomSafe = (22f * density).roundToInt()
            val orientScale = gestureCoordinator.computeInitialNormalScale(
                s.logicalBounds,
                s.landscapeApp,
            )
            val maxAvailVisH = max((200f * density).roundToInt(), newH - minTop - bottomSafe)

            if (s.state == AxFlexibleWindowSession.STATE_BUBBLED) {
                val baseH = if (s.savedNormalCropLogicalH > 180f) {
                    s.savedNormalCropLogicalH
                } else {
                    s.defaultLogicalH
                }
                s.savedNormalScale = orientScale
                s.savedNormalCropLogicalH = min(baseH, maxAvailVisH / max(0.10f, orientScale))
                s.savedNormalBounds.setEmpty()
                continue
            }

            when (s.state) {
                AxFlexibleWindowSession.STATE_MINI -> {
                    val baseH = if (s.savedNormalCropLogicalH > 180f) {
                        min(s.savedNormalCropLogicalH, s.defaultLogicalH)
                    } else {
                        s.defaultLogicalH
                    }
                    val clampedSavedH = min(baseH, maxAvailVisH / max(0.10f, orientScale))
                    val sVisW = (s.baseLogicalWidth * orientScale).roundToInt()
                    val sVisH = (clampedSavedH * orientScale).roundToInt()
                    val alignRight = s.miniCornerIndex == 1 || s.miniCornerIndex == 3
                    val sx = if (alignRight) {
                        max(margin, newW - sVisW - margin * 2)
                    } else {
                        margin * 2
                    }
                    val sy = minTop + ((max(0, maxAvailVisH - sVisH)) / 2)
                    s.savedNormalScale = orientScale
                    s.savedNormalCropLogicalH = clampedSavedH
                    s.savedNormalBounds.set(sx, sy, sx + sVisW, sy + sVisH)

                    val mini = gestureCoordinator.computeMiniCornerBounds(s, s.miniCornerIndex)
                    val miniScale = AxFreeformWindowingHelper.getMiniScale(newW, newH)
                    s.physics.setImmediateState(
                        mini.left.toFloat(),
                        mini.top.toFloat(),
                        miniScale,
                        s.currentCropLogicalH,
                        1.0f,
                    )
                }
                AxFlexibleWindowSession.STATE_STASHED -> {
                    val baseH = if (s.savedNormalCropLogicalH > 180f) {
                        min(s.savedNormalCropLogicalH, s.defaultLogicalH)
                    } else {
                        s.defaultLogicalH
                    }
                    s.savedNormalScale = orientScale
                    s.savedNormalCropLogicalH = min(baseH, maxAvailVisH / max(0.10f, orientScale))
                    s.savedNormalBounds.setEmpty()
                    gestureCoordinator.stashSession(s, s.stashedSide, 0f, 0f)
                }
                else -> {
                    val margin = (12f * density).roundToInt()
                    val minTop = (36f * density).roundToInt() + s.headerTopExtraPx
                    val newScale = gestureCoordinator.computeInitialNormalScale(
                        s.logicalBounds,
                        s.landscapeApp,
                    )
                    val maxAvailVisH = max((200f * density).roundToInt(), newH - minTop - margin * 2)
                    val clampedCropH = min(s.currentCropLogicalH, maxAvailVisH / max(0.10f, newScale))
                    val visW = (s.baseLogicalWidth * newScale).roundToInt()
                    val visH = (clampedCropH * newScale).roundToInt()
                    val relX = if (oldW > visW) s.currentX / max(1f, (oldW - visW).toFloat()) else 0.5f
                    val relY = if (oldH > visH) s.currentY / max(1f, (oldH - visH).toFloat()) else 0.5f
                    var nx = max(
                        margin.toFloat(),
                        min(max(margin, newW - visW - margin).toFloat(), relX * (newW - visW)),
                    )
                    val ny = max(
                        minTop.toFloat(),
                        min(max(minTop, newH - visH - margin * 2).toFloat(), relY * (newH - visH)),
                    )
                    val cascadeStep = (44f * density)
                    val overlapThresh = (32f * density)
                    for (other in sessions) {
                        if (other === s || other.closing ||
                            other.state != AxFlexibleWindowSession.STATE_NORMAL
                        ) {
                            continue
                        }
                        if (kotlin.math.abs(nx - other.currentX) < overlapThresh &&
                            kotlin.math.abs(ny - other.currentY) < overlapThresh
                        ) {
                            val maxRight = max(margin, newW - visW - margin).toFloat()
                            nx = if (nx + cascadeStep <= maxRight) {
                                nx + cascadeStep
                            } else {
                                max(margin.toFloat(), nx - cascadeStep)
                            }
                        }
                    }
                    s.savedNormalScale = newScale
                    s.savedNormalCropLogicalH = clampedCropH
                    s.savedNormalBounds.set(
                        nx.roundToInt(),
                        ny.roundToInt(),
                        nx.roundToInt() + visW,
                        ny.roundToInt() + visH,
                    )
                    s.physics.setImmediateState(nx, ny, newScale, clampedCropH, 1.0f)
                }
            }
            onSessionVisualBoundsSettled(s)
        }
    }

    override fun onImeStartPositioning(
        displayId: Int,
        hiddenTop: Int,
        shownTop: Int,
        showing: Boolean,
        isFloating: Boolean,
        t: SurfaceControl.Transaction?,
    ): Int {
        if (displayId != DEFAULT_DISPLAY) return 0
        imeVisible = showing
        imeIsFloating = showing && isFloating
        if (showing && shownTop > 0) {
            imeShownTop = shownTop
        } else if (!showing) {
            imeShownTop = 0
        }
        for (s in sessions) {
            if (!showing) {
                gestureCoordinator.onImeVisibilityChanged(s, false, hiddenTop)
            } else if (s.hasFocus && !isFloating) {
                gestureCoordinator.onImeVisibilityChanged(s, true, shownTop)
            }
        }
        return 0
    }

    override fun onImeVisibilityChanged(displayId: Int, isShowing: Boolean) {
        if (displayId != DEFAULT_DISPLAY) return
        imeVisible = isShowing
        if (!isShowing) {
            imeIsFloating = false
            imeShownTop = 0
            for (s in sessions) {
                if (s.imeShifted) {
                    gestureCoordinator.onImeVisibilityChanged(s, false, gestureCoordinator.screenH)
                }
            }
        }
    }

    override fun onKeyguardVisibilityChanged(
        visible: Boolean,
        occluded: Boolean,
        animatingDismiss: Boolean,
    ) {
        val hide = visible && !occluded
        if (keyguardVisible == hide) return
        keyguardVisible = hide
        if (hide) overlayManager.hidePreview()
        for (s in sessions) {
            s.updateHiddenForKeyguard(hide)
        }
    }

    private fun registerCallStateCallback() {
        try {
            val tm = context.getSystemService(TelephonyManager::class.java) ?: return
            tm.registerTelephonyCallback(
                mainExecutor,
                object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        if (state != TelephonyManager.CALL_STATE_OFFHOOK &&
                            state != TelephonyManager.CALL_STATE_RINGING
                        ) {
                            return
                        }
                        if (sessions.isEmpty()) return
                        val defaultDialer = try {
                            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
                        } catch (_: Throwable) {
                            null
                        }
                        for (s in ArrayList(sessions)) {
                            if (s.closing || s.exitingToFullscreenOrSplit) continue
                            val pkg = s.packageName
                            val isDialer = pkg == "com.google.android.dialer" ||
                                pkg == "com.android.dialer" ||
                                (defaultDialer != null && pkg == defaultDialer)
                            if (isDialer) {
                                val leaf = s.topLeafTaskInfo
                                if (leaf != null && isInCallComponent(leaf.topActivity)) {
                                    requestMaximize(s)
                                } else {
                                    requestClose(s)
                                }
                            } else if (state == TelephonyManager.CALL_STATE_RINGING &&
                                s.state == AxFlexibleWindowSession.STATE_NORMAL
                            ) {
                                onSessionEnterMini(s, s.miniCornerIndex)
                            }
                        }
                    }
                },
            )
        } catch (t: Throwable) {
            Slog.w(TAG, "Failed registering call state callback", t)
        }
    }

    private fun reloadUserSettings() {
        try {
            val cr = context.contentResolver
            conciseCaption = Settings.Secure.getIntForUser(
                cr, AxFreeformManager.SETTING_CONCISE_CAPTION, 1, UserHandle.USER_CURRENT,
            ) == 1
            autoMiniOutside = Settings.Secure.getIntForUser(
                cr, "ax_freeform_auto_mini_outside", 0, UserHandle.USER_CURRENT,
            ) == 1
            gestureHaptics = Settings.Secure.getIntForUser(
                cr, AxFreeformManager.SETTING_GESTURE_VIBRATION, 1, UserHandle.USER_CURRENT,
            ) == 1
        } catch (_: Throwable) {
        }
    }

    private fun registerSettingsObserver() {
        val observer = object : ContentObserver(uiHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                mainExecutor.execute {
                    reloadUserSettings()
                    val cfg = context.resources.configuration
                    for (s in sessions) {
                        s.updateChromeSettingsOnMain(
                            conciseCaption,
                            gestureHaptics,
                            s.cachedAppIcon,
                            cfg,
                        )
                    }
                }
            }
        }
        try {
            val cr = context.contentResolver
            cr.registerContentObserver(
                Settings.Secure.getUriFor(AxFreeformManager.SETTING_CONCISE_CAPTION),
                false, observer, UserHandle.USER_ALL,
            )
            cr.registerContentObserver(
                Settings.Secure.getUriFor("ax_freeform_auto_mini_outside"),
                false, observer, UserHandle.USER_ALL,
            )
            cr.registerContentObserver(
                Settings.Secure.getUriFor(AxFreeformManager.SETTING_GESTURE_VIBRATION),
                false, observer, UserHandle.USER_ALL,
            )
        } catch (_: Throwable) {
        }
    }

    private fun refreshDisplayMetrics() {
        val display = displayController.getDisplay(DEFAULT_DISPLAY) ?: return
        val dl = displayController.getDisplayLayout(DEFAULT_DISPLAY)
        val wm = context.getSystemService(WindowManager::class.java)
        val dm = context.resources.displayMetrics
        val w = dl?.width() ?: dm.widthPixels
        val h = dl?.height() ?: dm.heightPixels
        val dpi = dl?.densityDpi() ?: dm.densityDpi
        var topInset = 0
        var bottomInset = 0
        if (wm != null) {
            val sysBars = wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            topInset = sysBars.top
            bottomInset = sysBars.bottom
        } else if (dl != null) {
            val stable = Rect()
            dl.getStableBounds(stable)
            topInset = stable.top
            bottomInset = max(0, h - stable.bottom)
        }
        gestureCoordinator.updateDisplayMetrics(display, w, h, dpi, topInset, bottomInset)
    }

    private fun computeNonOverlappingStashY(
        target: AxFlexibleWindowSession,
        side: Int,
        desiredY: Float,
        minTop: Int,
        maxTop: Int,
    ): Float {
        val minGap = 84f * context.resources.displayMetrics.density
        var candidateY = desiredY
        val visH = target.visualHeight
        repeat(4) {
            val candidateTabCenter = candidateY + visH * 0.5f
            var conflict = false
            for (other in sessions) {
                if (other === target || other.closing ||
                    other.state != AxFlexibleWindowSession.STATE_STASHED ||
                    other.stashedSide != side
                ) {
                    continue
                }
                val otherTabCenter = other.currentY + other.visualHeight * 0.5f
                if (abs(candidateTabCenter - otherTabCenter) < minGap) {
                    conflict = true
                    val downY = otherTabCenter + minGap - visH * 0.5f
                    val upY = otherTabCenter - minGap - visH * 0.5f
                    candidateY = if (downY <= maxTop) downY else max(minTop.toFloat(), upY)
                    break
                }
            }
            if (!conflict) return max(minTop.toFloat(), min(maxTop.toFloat(), candidateY))
        }
        return max(minTop.toFloat(), min(maxTop.toFloat(), candidateY))
    }

    private fun ensureNormalCapacity() {
        val normals = sessions.filter { !it.closing && it.state == AxFlexibleWindowSession.STATE_NORMAL }
            .toMutableList()
        while (normals.size >= maxNormalWindows) {
            requestMinimizeToBubble(normals.removeAt(0))
        }
    }

    private fun ensureMiniCapacity(entering: AxFlexibleWindowSession) {
        val minis = sessions.filter {
            it !== entering && !it.closing && it.state == AxFlexibleWindowSession.STATE_MINI
        }.toMutableList()
        while (minis.size >= maxMiniWindows) {
            requestMinimizeToBubble(minis.removeAt(0))
        }
    }

    private fun countSessionsInState(state: Int): Int =
        sessions.count { !it.closing && it.state == state }

    private fun findSessionByAnyTaskId(taskId: Int): AxFlexibleWindowSession? {
        if (taskId <= 0) return null
        return sessions.lastOrNull {
            !it.closing && !it.exitingToFullscreenOrSplit && it.ownsTask(taskId)
        }
    }

    override fun findSessionByTaskInfo(taskInfo: RunningTaskInfo?): AxFlexibleWindowSession? {
        if (taskInfo == null) return null
        return sessions.lastOrNull { it.ownsTaskInfo(taskInfo) }
    }

    private fun findSessionByPackage(pkg: String, userId: Int): AxFlexibleWindowSession? =
        sessions.lastOrNull {
            !it.closing && !it.exitingToFullscreenOrSplit &&
                it.userId == userId && it.containsPackage(pkg)
        }

    private fun findRunningTaskOnDefaultDisplayById(taskId: Int): RunningTaskInfo? {
        return try {
            ActivityTaskManager.getService().getTasks(50, false, false, DEFAULT_DISPLAY)
                ?.firstOrNull { it.taskId == taskId }
                ?: taskOrganizer.getRunningTasks(DEFAULT_DISPLAY).firstOrNull { it.taskId == taskId }
        } catch (_: Exception) {
            null
        }
    }

    private fun findRecentTaskById(taskId: Int): ActivityManager.RecentTaskInfo? {
        return try {
            ActivityTaskManager.getService()
                .getRecentTasks(64, 0, ActivityManager.getCurrentUser())
                ?.list
                ?.firstOrNull { it.taskId == taskId }
        } catch (_: Exception) {
            null
        }
    }

    private fun findRunningStandardTaskByPackage(pkg: String, userId: Int): RunningTaskInfo? {
        return try {
            val tasks = ActivityTaskManager.getService().getTasks(50, false, false, DEFAULT_DISPLAY)
                ?: return null
            tasks.firstOrNull { t ->
                if (t.userId != userId || t.activityType != ACTIVITY_TYPE_STANDARD) return@firstOrNull false
                if (isManagedTask(t)) return@firstOrNull false
                val comp = t.topActivity ?: t.baseActivity
                val tPkg = comp?.packageName ?: t.baseIntent?.component?.packageName
                tPkg == pkg
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun loadAppIcon(pkg: String, userId: Int): Drawable? {
        return try {
            val la = context.getSystemService(LauncherApps::class.java)
            val list = la?.getActivityList(pkg, UserHandle.of(userId))
            if (!list.isNullOrEmpty()) {
                list[0].getBadgedIcon(0)
            } else {
                context.packageManager.getApplicationIcon(pkg)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun resolveIsLandscapeApp(
        pkg: String,
        act: String?,
        userId: Int,
        running: RunningTaskInfo?,
    ): Boolean {
        running?.topActivityInfo?.let {
            return ActivityInfo.isFixedOrientationLandscape(it.screenOrientation)
        }
        return try {
            val comp = buildLaunchIntent(pkg, act, userId)?.component ?: return false
            val ai = context.packageManager.getActivityInfo(comp, 0)
            ActivityInfo.isFixedOrientationLandscape(ai.screenOrientation)
        } catch (_: Exception) {
            false
        }
    }

    private fun buildLaunchIntent(pkg: String, act: String?, userId: Int): Intent? {
        if (!act.isNullOrEmpty()) {
            val explicitComp = ComponentName(pkg, act)
            val canStartExplicit = try {
                val ai = context.packageManager.getActivityInfo(explicitComp, 0)
                ai.exported && ai.permission.isNullOrEmpty()
            } catch (_: Exception) {
                false
            }
            if (canStartExplicit) {
                return Intent(Intent.ACTION_MAIN).apply {
                    component = explicitComp
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        }
        try {
            val la = context.getSystemService(LauncherApps::class.java)
            val list = la?.getActivityList(pkg, UserHandle.of(userId))
            if (!list.isNullOrEmpty()) {
                return Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                    component = list[0].componentName
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
        } catch (_: Exception) {
        }
        return context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    companion object {
        private const val TAG = "AxFlexibleWindowCtrl"

        private fun isInCallComponent(comp: ComponentName?): Boolean {
            val cls = comp?.className ?: return false
            return cls.contains("InCallActivity") ||
                cls.contains(".incallui.") ||
                cls.contains("VoipActivity") ||
                cls.contains("VoipCallActivity") ||
                cls.contains("WebRtcCallActivity") ||
                cls.endsWith(".CallActivity") ||
                cls.contains("AnswerActivity") ||
                cls.contains("ZmConfPipActivity")
        }
    }
}
