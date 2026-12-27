/*
 * Copyright (C) 2025-2026 AxionOS
 * Copyright (C) 2026 SaiKrishna1504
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

package android.app.axfreeform;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;

/** @hide */
public class AxFreeformManager {
    private static final String TAG = "AxFreeformManager";

    public static final String SERVICE_NAME = "ax_freeform";
    public static final String FREEFORM_PACKAGE = "com.android.axion.freeform";
    public static final String FREEFORM_SERVICE_CLASS =
            "com.android.axion.freeform.service.FreeformMonitorService";
    public static final String SETTINGS_ACTIVITY_CLASS =
            "com.android.axion.freeform.activity.V3SettingsActivity";
    public static final String QUICK_PANEL_SETTINGS_CLASS =
            "com.android.axion.freeform.activity.V3QuickPanelSettings";

    public static final String ACTION_LAUNCH_FREEFORM =
            "com.android.axion.freeform.ACTION_LAUNCH_FREEFORM";
    public static final String ACTION_LAUNCH_DESKTOP_FREEFORM =
            "com.android.axion.freeform.ACTION_LAUNCH_DESKTOP_FREEFORM";
    public static final String ACTION_BRING_ALL_TO_BACK =
            "com.android.axion.freeform.ACTION_BRING_ALL_TO_BACK";
    public static final String ACTION_SHOW_SIDEBAR =
            "com.android.axion.freeform.ACTION_SHOW_SIDEBAR";
    public static final String ACTION_HIDE_SIDEBAR =
            "com.android.axion.freeform.ACTION_HIDE_SIDEBAR";
    public static final String ACTION_TOGGLE_SIDEBAR =
            "com.android.axion.freeform.ACTION_TOGGLE_SIDEBAR";
    public static final String ACTION_MINIMIZE_FREEFORM =
            "com.android.axion.freeform.ACTION_MINIMIZE_FREEFORM";
    public static final String ACTION_RESTORE_FREEFORM =
            "com.android.axion.freeform.ACTION_RESTORE_FREEFORM";
    public static final String ACTION_CLOSE_ALL_FREEFORM =
            "com.android.axion.freeform.ACTION_CLOSE_ALL_FREEFORM";

    public static final String EXTRA_PACKAGE_NAME = "package_name";
    public static final String EXTRA_ACTIVITY_NAME = "activity_name";
    public static final String EXTRA_TASK_ID = "task_id";
    public static final String EXTRA_UID = "uid";
    public static final String EXTRA_USER_ID = "user_id";
    public static final String EXTRA_TARGET_DISPLAY_ID = "target_display_id";

    public static final int OPERATE_ENTER_FREEFORM = 1;
    public static final int OPERATE_EXIT_FREEFORM = 2;
    public static final int OPERATE_MINIMIZE_TO_BUBBLE = 3;
    public static final int OPERATE_RESTORE_FROM_BUBBLE = 4;
    public static final int OPERATE_MAXIMIZE_TO_FULLSCREEN = 5;
    public static final int OPERATE_CLOSE_FREEFORM = 6;

    public static final String SETTING_FREEFORM_ENABLED = "ax_freeform_enabled";
    public static final String SETTING_SIDEBAR_FEATURE_ENABLED = "sidebar_feature_enabled";
    public static final String SETTING_HIDE_IN_GAMING_MODE = "sidebar_hide_in_gaming_mode";
    public static final String SETTING_GAMING_MODE_ACTIVE = "ax_gaming_mode_active";
    public static final String SETTING_SIDEBAR_EXPANDED = "shortcuts_panel_status_expanded";
    public static final String SETTING_PILL_IS_MOVING = "pill_is_moving";
    public static final String SETTING_PILL_X_POSITION = "edgepill_x_position";
    public static final String SETTING_PILL_Y_POSITION = "edgepill_y_position";
    public static final String SETTING_OPEN_IN_FULLSCREEN = "open_in_fullscreen_enable";
    public static final String SETTING_HUN_FREEFORM_ENABLED = "freeform_hun_enable";
    public static final String SETTING_GESTURE_VIBRATION = "gesture_vibration_enable";
    public static final String SETTING_POWER_DOUBLE_TAP = "power_double_tap_sidebar_enable";
    public static final String SETTING_RECENT_APPS_ENABLED = "recent_app_on_freeform_enable";
    public static final String SETTING_CONCISE_CAPTION = "ax_freeform_concise_caption";
    public static final String SETTING_PINNED_ITEMS = "ax_freeform_sidebar_items";

    private final Context mContext;
    private static volatile IAxFreeformService sService;

    public AxFreeformManager(Context context) {
        mContext = context;
    }

    @Nullable
    public static AxFreeformManager from(@NonNull Context context) {
        try {
            Object svc = context.getSystemService(SERVICE_NAME);
            if (svc instanceof AxFreeformManager) {
                return (AxFreeformManager) svc;
            }
        } catch (Throwable ignored) {
        }
        return new AxFreeformManager(context);
    }

    @Nullable
    public static IAxFreeformService getService() {
        if (sService != null && sService.asBinder().isBinderAlive()) {
            return sService;
        }
        IBinder b = ServiceManager.getService(SERVICE_NAME);
        if (b != null) {
            sService = IAxFreeformService.Stub.asInterface(b);
        }
        return sService;
    }

    public static void launch(@NonNull String packageName) {
        launch(packageName, null, UserHandle.myUserId(), null);
    }

    public static void launch(@NonNull String packageName, @Nullable String activityName) {
        launch(packageName, activityName, UserHandle.myUserId(), null);
    }

    public static void launch(
            @NonNull String packageName,
            @Nullable String activityName,
            int userId,
            @Nullable Rect bounds) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.launchInFreeform(packageName, activityName, userId, bounds);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to launch in freeform: " + packageName, e);
        }
    }

    public static void launchTask(int taskId, @Nullable Rect startBounds) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.launchTaskInFreeform(taskId, startBounds);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to launch task in freeform: " + taskId, e);
        }
    }

    public static void launchPendingIntent(
            @NonNull PendingIntent pendingIntent,
            @Nullable Intent fillInIntent,
            @Nullable String packageName,
            int userId,
            @Nullable Rect startBounds) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.launchPendingIntentInFreeform(
                        pendingIntent, fillInIntent, packageName, userId, startBounds);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to launch pendingIntent in freeform: " + packageName, e);
        }
    }

    public static void launchDesktop(
            @NonNull String packageName,
            @Nullable String activityName,
            int targetDisplayId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.launchDesktopFreeform(packageName, activityName, targetDisplayId);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to launch desktop freeform: " + packageName, e);
        }
    }

    public void launchInFreeform(
            @NonNull String packageName,
            @Nullable String activityName,
            int userId,
            @Nullable Rect bounds) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.launchInFreeform(packageName, activityName, userId, bounds);
                return;
            }
            if (mContext != null) {
                Intent intent = new Intent(ACTION_LAUNCH_FREEFORM);
                intent.setClassName(FREEFORM_PACKAGE, FREEFORM_SERVICE_CLASS);
                intent.putExtra(EXTRA_PACKAGE_NAME, packageName);
                if (activityName != null) {
                    intent.putExtra(EXTRA_ACTIVITY_NAME, activityName);
                }
                intent.putExtra(EXTRA_USER_ID, userId);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch in freeform: " + packageName, e);
        }
    }

    public void launchDesktopFreeform(
            @NonNull String packageName,
            @Nullable String activityName,
            int targetDisplayId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.launchDesktopFreeform(packageName, activityName, targetDisplayId);
                return;
            }
            if (mContext != null) {
                Intent intent = new Intent(ACTION_LAUNCH_DESKTOP_FREEFORM);
                intent.setClassName(FREEFORM_PACKAGE, FREEFORM_SERVICE_CLASS);
                intent.putExtra(EXTRA_PACKAGE_NAME, packageName);
                if (activityName != null) {
                    intent.putExtra(EXTRA_ACTIVITY_NAME, activityName);
                }
                intent.putExtra(EXTRA_TARGET_DISPLAY_ID, targetDisplayId);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch desktop freeform: " + packageName, e);
        }
    }

    public void bringAllWindowsToBack() {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.bringAllWindowsToBack();
                return;
            }
            if (mContext != null) {
                Intent intent = new Intent(ACTION_BRING_ALL_TO_BACK);
                intent.setClassName(FREEFORM_PACKAGE, FREEFORM_SERVICE_CLASS);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to bring all windows to back", e);
        }
    }

    public void minimizeFreeformTask(int taskId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.minimizeFreeformTask(taskId);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to minimize freeform task: " + taskId, e);
        }
    }

    public void restoreFreeformTask(int taskId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.restoreFreeformTask(taskId);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to restore freeform task: " + taskId, e);
        }
    }

    public void registerFlexibleShellController(@NonNull IAxFlexibleShellController controller) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.registerFlexibleShellController(controller);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to register flexible shell controller", e);
        }
    }

    public void notifyFlexibleTaskOperate(
            int operateType,
            @NonNull ActivityManager.RunningTaskInfo taskInfo,
            boolean isFromMinimize) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.notifyFlexibleTaskOperate(operateType, taskInfo, isFromMinimize);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to notify flexible task operate: " + operateType, e);
        }
    }

    public void updateFlexibleTaskVisualState(
            int rootTaskId, int leafTaskId, @NonNull Rect visualScreenBounds, float scale) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.updateFlexibleTaskVisualState(
                        rootTaskId, leafTaskId, visualScreenBounds, scale);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to update flexible task visual state", e);
        }
    }

    public void clearFlexibleTaskVisualState(int rootTaskId, int leafTaskId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.clearFlexibleTaskVisualState(rootTaskId, leafTaskId);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to clear flexible task visual state", e);
        }
    }

    public void maximizeFreeformTask(int taskId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.maximizeFreeformTask(taskId);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to maximize freeform task: " + taskId, e);
        }
    }

    public void closeFreeformTask(int taskId) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.closeFreeformTask(taskId);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to close freeform task: " + taskId, e);
        }
    }

    public void closeAllFreeformTasks() {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.closeAllFreeformTasks();
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to close all freeform tasks", e);
        }
    }

    public void moveFreeformToSplitScreen(int taskId, boolean topOrLeft) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.moveFreeformToSplitScreen(taskId, topOrLeft);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to move freeform to split screen: " + taskId, e);
        }
    }

    public void showSidebar() {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.showSidebar();
                return;
            }
            if (mContext != null) {
                Intent intent = new Intent(ACTION_SHOW_SIDEBAR);
                intent.setClassName(FREEFORM_PACKAGE, FREEFORM_SERVICE_CLASS);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to show sidebar", e);
        }
    }

    public void hideSidebar() {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.hideSidebar();
                return;
            }
            if (mContext != null) {
                Intent intent = new Intent(ACTION_HIDE_SIDEBAR);
                intent.setClassName(FREEFORM_PACKAGE, FREEFORM_SERVICE_CLASS);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to hide sidebar", e);
        }
    }

    public void toggleSidebar() {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.toggleSidebar();
                return;
            }
            if (mContext != null) {
                Intent intent = new Intent(ACTION_TOGGLE_SIDEBAR);
                intent.setClassName(FREEFORM_PACKAGE, FREEFORM_SERVICE_CLASS);
                mContext.startServiceAsUser(intent, UserHandle.CURRENT);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to toggle sidebar", e);
        }
    }

    public void registerListener(@NonNull IAxFreeformStateListener listener) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.registerListener(listener);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to register listener", e);
        }
    }

    public void unregisterListener(@NonNull IAxFreeformStateListener listener) {
        try {
            IAxFreeformService service = getService();
            if (service != null) {
                service.unregisterListener(listener);
            }
        } catch (RemoteException e) {
            Log.e(TAG, "Failed to unregister listener", e);
        }
    }

    public boolean isSidebarEnabled() {
        if (mContext == null) return false;
        return Settings.Secure.getIntForUser(
                mContext.getContentResolver(),
                SETTING_SIDEBAR_FEATURE_ENABLED,
                0,
                UserHandle.USER_CURRENT) == 1;
    }

    public void setSidebarEnabled(boolean enabled) {
        if (mContext == null) return;
        int val = enabled ? 1 : 0;
        Settings.Secure.putIntForUser(
                mContext.getContentResolver(),
                SETTING_SIDEBAR_FEATURE_ENABLED,
                val,
                UserHandle.USER_CURRENT);
        Settings.Secure.putIntForUser(
                mContext.getContentResolver(),
                SETTING_FREEFORM_ENABLED,
                1,
                UserHandle.USER_CURRENT);
    }
}
