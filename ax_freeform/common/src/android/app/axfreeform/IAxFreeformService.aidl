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

import android.app.ActivityManager;
import android.app.PendingIntent;
import android.app.axfreeform.IAxFlexibleShellController;
import android.app.axfreeform.IAxFreeformStateListener;
import android.content.Intent;
import android.graphics.Rect;

/** @hide */
interface IAxFreeformService {
    void registerFlexibleShellController(IAxFlexibleShellController controller);
    void launchInFreeform(String packageName, String activityName, int userId, in Rect bounds);
    void launchTaskInFreeform(int taskId, in Rect startBounds);
    void launchPendingIntentInFreeform(in PendingIntent pendingIntent, in Intent fillInIntent,
            String packageName, int userId, in Rect startBounds);
    void launchDesktopFreeform(String packageName, String activityName, int targetDisplayId);
    void minimizeFreeformTask(int taskId);
    void restoreFreeformTask(int taskId);
    void maximizeFreeformTask(int taskId);
    void closeFreeformTask(int taskId);
    void closeAllFreeformTasks();
    void bringAllWindowsToBack();
    void moveFreeformToSplitScreen(int taskId, boolean topOrLeft);
    void showSidebar();
    void hideSidebar();
    void toggleSidebar();
    void registerListener(IAxFreeformStateListener listener);
    void unregisterListener(IAxFreeformStateListener listener);
    void notifyFlexibleTaskOperate(int operateType, in ActivityManager.RunningTaskInfo taskInfo,
            boolean isFromMinimize);
    void updateFlexibleTaskVisualState(int rootTaskId, int leafTaskId, in Rect visualScreenBounds,
            float scale);
    void clearFlexibleTaskVisualState(int rootTaskId, int leafTaskId);
}
