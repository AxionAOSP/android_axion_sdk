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

package com.android.server.axfreeform;

import static android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD;
import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;

import android.Manifest;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.IActivityTaskManager;
import android.app.PendingIntent;
import android.app.TaskStackListener;
import android.app.axfreeform.AxFreeformManager;
import android.app.axfreeform.IAxFlexibleShellController;
import android.app.axfreeform.IAxFreeformService;
import android.app.axfreeform.IAxFreeformStateListener;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;
import android.util.SparseArray;
import android.util.SparseIntArray;
import android.view.AxFreeformWindowingHelper;
import android.view.Display;
import android.window.WindowContainerToken;
import android.window.WindowContainerTransaction;

import com.android.server.SystemService;
import com.android.server.UiThread;
import com.android.server.wm.WindowManagerService;

import java.util.ArrayList;
import java.util.List;

public class AxFreeformService extends SystemService {
    private static final String TAG = "AxFreeformService";
    private static volatile AxFreeformService sInstance;

    private static final class VisualState {
        final Rect screenBounds = new Rect();
        float scale = 1.0f;
    }

    private static final class PendingLaunch {
        final String packageName;
        final String activityName;
        final int userId;
        final int taskId;
        final Rect startBounds;
        final PendingIntent pendingIntent;
        final Intent fillInIntent;

        PendingLaunch(
                @Nullable String packageName,
                @Nullable String activityName,
                int userId,
                int taskId,
                @Nullable Rect startBounds,
                @Nullable PendingIntent pendingIntent,
                @Nullable Intent fillInIntent) {
            this.packageName = packageName;
            this.activityName = activityName;
            this.userId = userId;
            this.taskId = taskId;
            this.startBounds = startBounds != null ? new Rect(startBounds) : null;
            this.pendingIntent = pendingIntent;
            this.fillInIntent = fillInIntent != null ? new Intent(fillInIntent) : null;
        }
    }

    private final Context mContext;
    private final Handler mHandler;
    private final BinderService mBinderService = new BinderService();
    private final RemoteCallbackList<IAxFreeformStateListener> mListeners =
            new RemoteCallbackList<>();

    private final Object mLock = new Object();
    private final SparseIntArray mTaskWindowingModes = new SparseIntArray();
    private final SparseArray<ActivityManager.RunningTaskInfo> mMinimizedFreeformTasks =
            new SparseArray<>();
    private final SparseArray<VisualState> mVisualStateByTask = new SparseArray<>();
    private final ArrayList<PendingLaunch> mPendingLaunches = new ArrayList<>();

    @Nullable private IAxFlexibleShellController mShellController;
    @Nullable private IBinder.DeathRecipient mShellDeathRecipient;
    @Nullable private IActivityTaskManager mAtm;

    public AxFreeformService(Context context) {
        super(context);
        mContext = context;
        mHandler = new Handler(UiThread.get().getLooper());
        sInstance = this;
    }

    public static void onFlexibleTaskActivated(int leafTaskId) {
        AxFreeformService svc = sInstance;
        if (svc == null || leafTaskId <= 0) return;
        svc.mHandler.post(() -> {
            IAxFlexibleShellController shell;
            synchronized (svc.mLock) {
                shell = svc.mShellController;
            }
            if (shell != null) {
                try {
                    shell.launchFlexibleTask(leafTaskId, null);
                } catch (RemoteException e) {
                    Slog.w(TAG, "Failed activating existing flexible task " + leafTaskId, e);
                }
            }
        });
    }

    public static int computeAdjustedImeTopForTask(
            int rootTaskId, int leafTaskId, @Nullable Rect logicalBounds, int imeScreenTop) {
        AxFreeformService svc = sInstance;
        if (svc == null || logicalBounds == null || logicalBounds.isEmpty()) return -1;
        float density = svc.mContext.getResources().getDisplayMetrics().density;
        int conservativeMinTop = Math.round(64f * density);
        int gapApprox = Math.round(10f * density);
        synchronized (svc.mLock) {
            VisualState vs = svc.mVisualStateByTask.get(leafTaskId);
            if (vs == null && rootTaskId > 0) {
                vs = svc.mVisualStateByTask.get(rootTaskId);
            }
            if (vs == null || vs.screenBounds.isEmpty() || vs.scale <= 0.05f) return -1;
            int topScreen = vs.screenBounds.top;
            int bottomScreen = vs.screenBounds.bottom;
            int cardH = vs.screenBounds.height();
            int naturalShiftedTop = (imeScreenTop - gapApprox) - cardH;
            if (bottomScreen > imeScreenTop && naturalShiftedTop >= conservativeMinTop) {
                topScreen = Math.min(topScreen, naturalShiftedTop);
                bottomScreen = topScreen + cardH;
            }
            int visibleBottomScreen = Math.min(bottomScreen, imeScreenTop);
            int visibleHeightScreen = Math.max(0, visibleBottomScreen - topScreen);
            int visibleHeightLogical = Math.round(visibleHeightScreen / vs.scale);
            int hiddenLogicalPx = logicalBounds.height() - visibleHeightLogical;
            if (hiddenLogicalPx <= 4) return -1;
            return Math.max(
                    logicalBounds.top,
                    Math.min(logicalBounds.bottom, logicalBounds.top + visibleHeightLogical));
        }
    }

    @Override
    public void onStart() {
        try {
            publishBinderService(AxFreeformManager.SERVICE_NAME, mBinderService);
            Slog.i(TAG, "AxFreeformService published");
        } catch (SecurityException e) {
            Slog.w(TAG, "SELinux policy not yet updated for ax_freeform binder service", e);
        }
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_ACTIVITY_MANAGER_READY) {
            mAtm = ActivityTaskManager.getService();
            ensureFreeformSupportEnabled();
            registerTaskStackObserver();
        } else if (phase == PHASE_BOOT_COMPLETED) {
            startMonitorServiceIfNeeded();
        }
    }

    private void enforcePrivilegedCaller(String method) {
        int callingAppId = UserHandle.getAppId(Binder.getCallingUid());
        if (callingAppId == Process.SYSTEM_UID || callingAppId == Process.ROOT_UID) return;
        if (mContext.checkCallingOrSelfPermission(Manifest.permission.MANAGE_ACTIVITY_TASKS)
                == PackageManager.PERMISSION_GRANTED) return;
        if (mContext.checkCallingOrSelfPermission(Manifest.permission.START_TASKS_FROM_RECENTS)
                == PackageManager.PERMISSION_GRANTED) return;
        if (mContext.checkCallingOrSelfPermission(Manifest.permission.INTERNAL_SYSTEM_WINDOW)
                == PackageManager.PERMISSION_GRANTED) return;
        throw new SecurityException(
                "Permission denied for " + method + " from uid=" + Binder.getCallingUid());
    }

    private void ensureFreeformSupportEnabled() {
        try {
            Settings.Global.putInt(
                    mContext.getContentResolver(),
                    Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT,
                    1);
            Settings.Secure.putIntForUser(
                    mContext.getContentResolver(),
                    AxFreeformManager.SETTING_FREEFORM_ENABLED,
                    1,
                    UserHandle.USER_CURRENT);
        } catch (Exception e) {
            Slog.w(TAG, "Failed to enable freeform support setting", e);
        }
    }

    private void startMonitorServiceIfNeeded() {
        mHandler.post(() -> {
            try {
                Intent intent = new Intent();
                intent.setClassName(
                        AxFreeformManager.FREEFORM_PACKAGE,
                        AxFreeformManager.FREEFORM_SERVICE_CLASS);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            } catch (Exception e) {
                Slog.w(TAG, "Could not start FreeformMonitorService on boot: " + e.getMessage());
            }
        });
    }

    private void registerTaskStackObserver() {
        try {
            if (mAtm != null) {
                mAtm.registerTaskStackListener(mTaskStackListener);
            }
        } catch (RemoteException e) {
            Slog.e(TAG, "Failed to register TaskStackListener", e);
        }
    }

    private final Runnable mSyncRunnable = this::syncTasksState;

    private final TaskStackListener mTaskStackListener = new TaskStackListener() {
        @Override
        public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
            if (taskInfo != null) {
                handleTaskStateUpdate(taskInfo, false);
            }
        }

        @Override
        public void onTaskStackChanged() {
            if (mListeners.getRegisteredCallbackCount() == 0
                    && mMinimizedFreeformTasks.size() == 0) {
                return;
            }
            mHandler.removeCallbacks(mSyncRunnable);
            mHandler.post(mSyncRunnable);
        }

        @Override
        public void onTaskRemoved(int taskId) {
            ActivityManager.RunningTaskInfo removedInfo;
            synchronized (mLock) {
                mTaskWindowingModes.delete(taskId);
                mVisualStateByTask.remove(taskId);
                removedInfo = mMinimizedFreeformTasks.removeReturnOld(taskId);
            }
            String pkg = removedInfo != null ? getTaskPackageName(removedInfo) : "";
            int uid = removedInfo != null ? removedInfo.effectiveUid : -1;
            dispatchTaskRemoved(taskId, pkg, uid);
        }
    };

    private void syncTasksState() {
        try {
            if (mAtm == null) return;
            List<ActivityManager.RunningTaskInfo> tasks =
                    mAtm.getTasks(50, false, false, Display.DEFAULT_DISPLAY);
            if (tasks == null) return;
            for (ActivityManager.RunningTaskInfo info : tasks) {
                handleTaskStateUpdate(info, false);
            }
        } catch (Exception e) {
            Slog.w(TAG, "Error syncing tasks state", e);
        }
    }

    private void handleTaskStateUpdate(
            @Nullable ActivityManager.RunningTaskInfo taskInfo, boolean isFromMinimize) {
        if (taskInfo == null || taskInfo.getActivityType() != ACTIVITY_TYPE_STANDARD) return;
        int taskId = taskInfo.taskId;
        int currentMode = taskInfo.getWindowingMode();
        int prevMode;
        boolean wasMinimized = false;

        synchronized (mLock) {
            prevMode = mTaskWindowingModes.get(taskId, -1);
            if (currentMode == WINDOWING_MODE_FREEFORM) {
                mTaskWindowingModes.put(taskId, currentMode);
                if (taskInfo.isVisible && mMinimizedFreeformTasks.contains(taskId)) {
                    mMinimizedFreeformTasks.remove(taskId);
                    wasMinimized = true;
                }
            } else {
                if (prevMode != -1) {
                    mTaskWindowingModes.delete(taskId);
                }
                if (currentMode == WINDOWING_MODE_FULLSCREEN && taskInfo.isVisible) {
                    mMinimizedFreeformTasks.remove(taskId);
                    mVisualStateByTask.remove(taskId);
                }
            }
        }

        if (prevMode != -1 && prevMode != currentMode) {
            dispatchTaskWindowingModeChanged(prevMode, currentMode, taskInfo);
            if (currentMode == WINDOWING_MODE_FREEFORM) {
                dispatchTaskOperate(
                        AxFreeformManager.OPERATE_ENTER_FREEFORM,
                        taskInfo,
                        wasMinimized || isFromMinimize);
            } else if (prevMode == WINDOWING_MODE_FREEFORM
                    && currentMode == WINDOWING_MODE_FULLSCREEN) {
                dispatchTaskOperate(
                        AxFreeformManager.OPERATE_MAXIMIZE_TO_FULLSCREEN, taskInfo, false);
            }
        } else if (wasMinimized) {
            dispatchTaskOperate(AxFreeformManager.OPERATE_RESTORE_FROM_BUBBLE, taskInfo, true);
        }
    }

    private void dispatchTaskOperate(
            int type, ActivityManager.RunningTaskInfo taskInfo, boolean isFromMinimize) {
        synchronized (mListeners) {
            int count = mListeners.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        IAxFreeformStateListener listener = mListeners.getBroadcastItem(i);
                        listener.onTaskOperate(type, taskInfo);
                        listener.onTaskOperateExt(type, taskInfo, isFromMinimize);
                    } catch (RemoteException ignored) {
                    }
                }
            } finally {
                mListeners.finishBroadcast();
            }
        }
    }

    private void dispatchTaskWindowingModeChanged(
            int prevMode, int currentMode, ActivityManager.RunningTaskInfo taskInfo) {
        synchronized (mListeners) {
            int count = mListeners.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        mListeners.getBroadcastItem(i)
                                .onTaskWindowingModeChanged(prevMode, currentMode, taskInfo);
                    } catch (RemoteException ignored) {
                    }
                }
            } finally {
                mListeners.finishBroadcast();
            }
        }
    }

    private void dispatchTaskRemoved(int taskId, String packageName, int uid) {
        synchronized (mListeners) {
            int count = mListeners.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        mListeners.getBroadcastItem(i).onTaskRemoved(taskId, packageName, uid);
                    } catch (RemoteException ignored) {
                    }
                }
            } finally {
                mListeners.finishBroadcast();
            }
        }
    }

    private void dispatchSidebarExpandChanged(boolean expanded) {
        synchronized (mListeners) {
            int count = mListeners.beginBroadcast();
            try {
                for (int i = 0; i < count; i++) {
                    try {
                        mListeners.getBroadcastItem(i).onSidebarExpandChanged(expanded);
                    } catch (RemoteException ignored) {
                    }
                }
            } finally {
                mListeners.finishBroadcast();
            }
        }
    }

    private void sendServiceIntent(
            String action,
            @Nullable String packageName,
            @Nullable String activityName,
            int taskId,
            int uid,
            int targetDisplayId) {
        long token = Binder.clearCallingIdentity();
        try {
            Intent intent = new Intent(action);
            intent.setClassName(
                    AxFreeformManager.FREEFORM_PACKAGE,
                    AxFreeformManager.FREEFORM_SERVICE_CLASS);
            if (packageName != null) {
                intent.putExtra(AxFreeformManager.EXTRA_PACKAGE_NAME, packageName);
            }
            if (activityName != null) {
                intent.putExtra(AxFreeformManager.EXTRA_ACTIVITY_NAME, activityName);
            }
            if (taskId >= 0) {
                intent.putExtra(AxFreeformManager.EXTRA_TASK_ID, taskId);
            }
            if (uid >= 0) {
                intent.putExtra(AxFreeformManager.EXTRA_UID, uid);
            }
            if (targetDisplayId != Display.DEFAULT_DISPLAY) {
                intent.putExtra(AxFreeformManager.EXTRA_TARGET_DISPLAY_ID, targetDisplayId);
            }
            mContext.startServiceAsUser(intent, UserHandle.CURRENT);
        } catch (Exception e) {
            Slog.w(TAG, "Failed to send intent to FreeformMonitorService: " + action, e);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private final class BinderService extends IAxFreeformService.Stub {
        @Override
        public void registerFlexibleShellController(
                @Nullable IAxFlexibleShellController controller) {
            enforcePrivilegedCaller("registerFlexibleShellController");
            List<PendingLaunch> pendingToFlush = null;
            synchronized (mLock) {
                if (mShellController != null && mShellDeathRecipient != null) {
                    try {
                        mShellController.asBinder().unlinkToDeath(mShellDeathRecipient, 0);
                    } catch (Exception ignored) {
                    }
                }
                mShellController = controller;
                mShellDeathRecipient = null;
                if (controller != null) {
                    IBinder binder = controller.asBinder();
                    IBinder.DeathRecipient death = () -> {
                        synchronized (mLock) {
                            if (mShellController != null
                                    && mShellController.asBinder() == binder) {
                                Slog.w(TAG, "Flexible shell controller died, clearing state");
                                mShellController = null;
                                mShellDeathRecipient = null;
                                mVisualStateByTask.clear();
                            }
                        }
                    };
                    try {
                        binder.linkToDeath(death, 0);
                        mShellDeathRecipient = death;
                    } catch (RemoteException e) {
                        mShellController = null;
                        return;
                    }
                    if (!mPendingLaunches.isEmpty()) {
                        pendingToFlush = new ArrayList<>(mPendingLaunches);
                        mPendingLaunches.clear();
                    }
                }
            }
            if (pendingToFlush != null && controller != null) {
                for (PendingLaunch pl : pendingToFlush) {
                    try {
                        if (pl.taskId > 0) {
                            controller.launchFlexibleTask(pl.taskId, pl.startBounds);
                        } else {
                            controller.launchFlexibleApp(
                                    pl.packageName,
                                    pl.activityName,
                                    pl.userId,
                                    pl.startBounds,
                                    pl.pendingIntent,
                                    pl.fillInIntent);
                        }
                    } catch (RemoteException e) {
                        Slog.w(TAG, "Failed flushing pending flexible launch", e);
                    }
                }
            }
        }

        @Override
        public void launchInFreeform(
                @Nullable String packageName,
                @Nullable String activityName,
                int userId,
                @Nullable Rect bounds) {
            enforcePrivilegedCaller("launchInFreeform");
            if (packageName == null || packageName.isEmpty()
                    || AxFreeformWindowingHelper.isPackageBlacklisted(packageName)) {
                return;
            }
            int resolvedUserId = userId >= 0 ? userId : UserHandle.USER_CURRENT;
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
                if (shell == null) {
                    if (mPendingLaunches.size() < 8) {
                        mPendingLaunches.add(new PendingLaunch(
                                packageName, activityName, resolvedUserId, -1, bounds, null, null));
                    }
                    return;
                }
            }
            try {
                shell.launchFlexibleApp(
                        packageName, activityName, resolvedUserId, bounds, null, null);
            } catch (RemoteException e) {
                Slog.w(TAG, "Failed to launch flexible app via shell: " + packageName, e);
            }
        }

        @Override
        public void launchTaskInFreeform(int taskId, @Nullable Rect startBounds) {
            enforcePrivilegedCaller("launchTaskInFreeform");
            if (taskId <= 0) return;
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
                if (shell == null) {
                    if (mPendingLaunches.size() < 8) {
                        mPendingLaunches.add(new PendingLaunch(
                                null, null, UserHandle.USER_CURRENT,
                                taskId, startBounds, null, null));
                    }
                    return;
                }
            }
            try {
                shell.launchFlexibleTask(taskId, startBounds);
            } catch (RemoteException e) {
                Slog.w(TAG, "Failed to launch task in flexible window: " + taskId, e);
            }
        }

        @Override
        public void launchPendingIntentInFreeform(
                @Nullable PendingIntent pendingIntent,
                @Nullable Intent fillInIntent,
                @Nullable String packageName,
                int userId,
                @Nullable Rect startBounds) {
            enforcePrivilegedCaller("launchPendingIntentInFreeform");
            if (pendingIntent == null) return;
            String pkg = packageName != null ? packageName : pendingIntent.getCreatorPackage();
            if (AxFreeformWindowingHelper.isPackageBlacklisted(pkg)) return;
            int resolvedUserId = userId >= 0 ? userId : UserHandle.USER_CURRENT;
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
                if (shell == null) {
                    if (mPendingLaunches.size() < 8) {
                        mPendingLaunches.add(new PendingLaunch(
                                pkg, null, resolvedUserId, -1,
                                startBounds, pendingIntent, fillInIntent));
                    }
                    return;
                }
            }
            try {
                shell.launchFlexibleApp(
                        pkg, null, resolvedUserId, startBounds, pendingIntent, fillInIntent);
            } catch (RemoteException e) {
                Slog.w(TAG, "Failed to launch pendingIntent in flexible window", e);
            }
        }

        @Override
        public void launchDesktopFreeform(
                @Nullable String packageName,
                @Nullable String activityName,
                int targetDisplayId) {
            enforcePrivilegedCaller("launchDesktopFreeform");
            if (packageName == null || packageName.isEmpty()) return;
            sendServiceIntent(
                    AxFreeformManager.ACTION_LAUNCH_DESKTOP_FREEFORM,
                    packageName, activityName, -1, -1, targetDisplayId);
        }

        @Override
        public void bringAllWindowsToBack() {
            enforcePrivilegedCaller("bringAllWindowsToBack");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.bringAllWindowsToBack();
                } catch (RemoteException ignored) {
                }
            }
            sendServiceIntent(
                    AxFreeformManager.ACTION_BRING_ALL_TO_BACK,
                    null, null, -1, -1, Display.DEFAULT_DISPLAY);
        }

        @Override
        public void minimizeFreeformTask(int taskId) {
            enforcePrivilegedCaller("minimizeFreeformTask");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.minimizeFlexibleTask(taskId);
                    return;
                } catch (RemoteException e) {
                    Slog.w(TAG, "Shell minimize failed for task " + taskId, e);
                }
            }
            long token = Binder.clearCallingIdentity();
            try {
                ActivityManager.RunningTaskInfo existingTask = findTaskById(taskId);
                if (existingTask == null) return;
                synchronized (mLock) {
                    mMinimizedFreeformTasks.put(taskId, existingTask);
                }
                dispatchTaskOperate(
                        AxFreeformManager.OPERATE_MINIMIZE_TO_BUBBLE, existingTask, true);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void restoreFreeformTask(int taskId) {
            enforcePrivilegedCaller("restoreFreeformTask");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.restoreFlexibleTask(taskId, null);
                } catch (RemoteException e) {
                    Slog.w(TAG, "Shell restore failed for task " + taskId, e);
                }
            }
        }

        @Override
        public void maximizeFreeformTask(int taskId) {
            enforcePrivilegedCaller("maximizeFreeformTask");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.maximizeFlexibleTask(taskId);
                    return;
                } catch (RemoteException e) {
                    Slog.w(TAG, "Shell maximize failed for task " + taskId, e);
                }
            }
            long token = Binder.clearCallingIdentity();
            try {
                ActivityManager.RunningTaskInfo existingTask = findTaskById(taskId);
                if (existingTask == null || existingTask.token == null) return;
                WindowContainerToken taskToken = existingTask.token;
                synchronized (mLock) {
                    mMinimizedFreeformTasks.remove(taskId);
                    mVisualStateByTask.remove(taskId);
                }
                WindowContainerTransaction wct = new WindowContainerTransaction();
                wct.setAlwaysOnTop(taskToken, false);
                wct.setWindowingMode(taskToken, WINDOWING_MODE_FULLSCREEN);
                wct.setBounds(taskToken, new Rect());
                wct.reorder(taskToken, true);
                ActivityTaskManager.getService()
                        .getWindowOrganizerController().applyTransaction(wct);
                dispatchTaskOperate(
                        AxFreeformManager.OPERATE_MAXIMIZE_TO_FULLSCREEN, existingTask, false);
            } catch (Exception e) {
                Slog.e(TAG, "Error maximizing freeform task " + taskId, e);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void closeFreeformTask(int taskId) {
            enforcePrivilegedCaller("closeFreeformTask");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.closeFlexibleTask(taskId);
                    return;
                } catch (RemoteException e) {
                    Slog.w(TAG, "Shell close failed for task " + taskId, e);
                }
            }
            long token = Binder.clearCallingIdentity();
            try {
                ActivityManager.RunningTaskInfo existingTask = findTaskById(taskId);
                String pkg = "";
                int uid = -1;
                synchronized (mLock) {
                    ActivityManager.RunningTaskInfo minInfo =
                            mMinimizedFreeformTasks.removeReturnOld(taskId);
                    mVisualStateByTask.remove(taskId);
                    if (existingTask != null) {
                        pkg = getTaskPackageName(existingTask);
                        uid = existingTask.effectiveUid;
                    } else if (minInfo != null) {
                        pkg = getTaskPackageName(minInfo);
                        uid = minInfo.effectiveUid;
                    }
                }
                if (taskId > 0 && mAtm != null) {
                    mAtm.removeTask(taskId);
                }
                if (existingTask != null) {
                    dispatchTaskOperate(
                            AxFreeformManager.OPERATE_CLOSE_FREEFORM, existingTask, false);
                }
                dispatchTaskRemoved(taskId, pkg, uid);
            } catch (Exception e) {
                Slog.e(TAG, "Error closing freeform task " + taskId, e);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void closeAllFreeformTasks() {
            enforcePrivilegedCaller("closeAllFreeformTasks");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.closeAllFlexibleTasks();
                } catch (RemoteException e) {
                    Slog.w(TAG, "Shell closeAll failed", e);
                }
            }
            long token = Binder.clearCallingIdentity();
            try {
                ArrayList<Integer> toClose = new ArrayList<>();
                synchronized (mLock) {
                    for (int i = 0; i < mMinimizedFreeformTasks.size(); i++) {
                        toClose.add(mMinimizedFreeformTasks.keyAt(i));
                    }
                    mMinimizedFreeformTasks.clear();
                    mVisualStateByTask.clear();
                }
                if (mAtm != null) {
                    for (int id : toClose) {
                        if (id > 0) mAtm.removeTask(id);
                    }
                }
                sendServiceIntent(
                        AxFreeformManager.ACTION_CLOSE_ALL_FREEFORM,
                        null, null, -1, -1, Display.DEFAULT_DISPLAY);
            } catch (Exception e) {
                Slog.e(TAG, "Error closing all freeform tasks", e);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }

        @Override
        public void moveFreeformToSplitScreen(int taskId, boolean topOrLeft) {
            enforcePrivilegedCaller("moveFreeformToSplitScreen");
            IAxFlexibleShellController shell;
            synchronized (mLock) {
                shell = mShellController;
            }
            if (shell != null) {
                try {
                    shell.moveFlexibleTaskToSplitScreen(taskId, topOrLeft);
                } catch (RemoteException e) {
                    Slog.w(TAG, "Error moving flexible task to split screen: " + taskId, e);
                }
            }
        }

        @Override
        public void showSidebar() {
            enforcePrivilegedCaller("showSidebar");
            sendServiceIntent(
                    AxFreeformManager.ACTION_SHOW_SIDEBAR,
                    null, null, -1, -1, Display.DEFAULT_DISPLAY);
            dispatchSidebarExpandChanged(true);
        }

        @Override
        public void hideSidebar() {
            enforcePrivilegedCaller("hideSidebar");
            sendServiceIntent(
                    AxFreeformManager.ACTION_HIDE_SIDEBAR,
                    null, null, -1, -1, Display.DEFAULT_DISPLAY);
            dispatchSidebarExpandChanged(false);
        }

        @Override
        public void toggleSidebar() {
            enforcePrivilegedCaller("toggleSidebar");
            sendServiceIntent(
                    AxFreeformManager.ACTION_TOGGLE_SIDEBAR,
                    null, null, -1, -1, Display.DEFAULT_DISPLAY);
        }

        @Override
        public void registerListener(@Nullable IAxFreeformStateListener listener) {
            if (listener != null) {
                mListeners.register(listener);
            }
        }

        @Override
        public void unregisterListener(@Nullable IAxFreeformStateListener listener) {
            if (listener != null) {
                mListeners.unregister(listener);
            }
        }

        @Override
        public void notifyFlexibleTaskOperate(
                int operateType,
                @Nullable ActivityManager.RunningTaskInfo taskInfo,
                boolean isFromMinimize) {
            enforcePrivilegedCaller("notifyFlexibleTaskOperate");
            if (taskInfo == null) return;
            boolean shouldDispatchRemoved = false;
            synchronized (mLock) {
                if (operateType == AxFreeformManager.OPERATE_MINIMIZE_TO_BUBBLE) {
                    mMinimizedFreeformTasks.put(taskInfo.taskId, taskInfo);
                } else if (operateType == AxFreeformManager.OPERATE_RESTORE_FROM_BUBBLE
                        || operateType == AxFreeformManager.OPERATE_MAXIMIZE_TO_FULLSCREEN
                        || operateType == AxFreeformManager.OPERATE_CLOSE_FREEFORM
                        || operateType == AxFreeformManager.OPERATE_EXIT_FREEFORM) {
                    mMinimizedFreeformTasks.remove(taskInfo.taskId);
                    shouldDispatchRemoved =
                            operateType == AxFreeformManager.OPERATE_CLOSE_FREEFORM
                                    || operateType == AxFreeformManager.OPERATE_EXIT_FREEFORM;
                }
            }
            dispatchTaskOperate(operateType, taskInfo, isFromMinimize);
            if (shouldDispatchRemoved) {
                dispatchTaskRemoved(
                        taskInfo.taskId, getTaskPackageName(taskInfo), taskInfo.effectiveUid);
            }
        }

        @Override
        public void updateFlexibleTaskVisualState(
                int rootTaskId, int leafTaskId,
                @Nullable Rect visualScreenBounds, float scale) {
            enforcePrivilegedCaller("updateFlexibleTaskVisualState");
            if (visualScreenBounds == null) return;
            boolean changed = false;
            synchronized (mLock) {
                if (rootTaskId > 0) {
                    VisualState vs = mVisualStateByTask.get(rootTaskId);
                    if (vs == null) {
                        vs = new VisualState();
                        mVisualStateByTask.put(rootTaskId, vs);
                    }
                    if (!vs.screenBounds.equals(visualScreenBounds)
                            || Math.abs(vs.scale - scale) > 0.001f) {
                        vs.screenBounds.set(visualScreenBounds);
                        vs.scale = scale;
                        changed = true;
                    }
                }
                if (leafTaskId > 0) {
                    VisualState vs = mVisualStateByTask.get(leafTaskId);
                    if (vs == null) {
                        vs = new VisualState();
                        mVisualStateByTask.put(leafTaskId, vs);
                    }
                    if (!vs.screenBounds.equals(visualScreenBounds)
                            || Math.abs(vs.scale - scale) > 0.001f) {
                        vs.screenBounds.set(visualScreenBounds);
                        vs.scale = scale;
                        changed = true;
                    }
                }
            }
            if (changed) {
                try {
                    Object wm = ServiceManager.getService(Context.WINDOW_SERVICE);
                    if (wm instanceof WindowManagerService wms) {
                        wms.notifyFlexibleTaskInsetsChanged(rootTaskId, leafTaskId);
                    }
                } catch (Throwable t) {
                    Slog.w(TAG, "Failed notifying flexible task insets changed", t);
                }
            }
        }

        @Override
        public void clearFlexibleTaskVisualState(int rootTaskId, int leafTaskId) {
            enforcePrivilegedCaller("clearFlexibleTaskVisualState");
            synchronized (mLock) {
                if (rootTaskId > 0) mVisualStateByTask.remove(rootTaskId);
                if (leafTaskId > 0) mVisualStateByTask.remove(leafTaskId);
            }
        }
    }

    @Nullable
    private ActivityManager.RunningTaskInfo findTaskById(int taskId) {
        try {
            if (mAtm == null) return null;
            List<ActivityManager.RunningTaskInfo> tasks =
                    mAtm.getTasks(50, false, false, Display.DEFAULT_DISPLAY);
            if (tasks == null) return null;
            for (ActivityManager.RunningTaskInfo info : tasks) {
                if (info.taskId == taskId) return info;
            }
        } catch (RemoteException ignored) {
        }
        return null;
    }

    private static String getTaskPackageName(@Nullable ActivityManager.RunningTaskInfo info) {
        if (info == null) return "";
        ComponentName comp = info.topActivity != null ? info.topActivity : info.baseActivity;
        if (comp != null) return comp.getPackageName();
        if (info.baseIntent != null && info.baseIntent.getComponent() != null) {
            return info.baseIntent.getComponent().getPackageName();
        }
        return "";
    }
}
