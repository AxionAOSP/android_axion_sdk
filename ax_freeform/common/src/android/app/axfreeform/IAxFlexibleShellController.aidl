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

package android.app.axfreeform;

import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.Rect;

/** @hide */
oneway interface IAxFlexibleShellController {
    void launchFlexibleApp(String packageName, String activityName, int userId,
            in Rect startBounds, in PendingIntent pendingIntent, in Intent fillInIntent);
    void launchFlexibleTask(int taskId, in Rect startBounds);
    void minimizeFlexibleTask(int taskId);
    void restoreFlexibleTask(int taskId, in Rect startBounds);
    void maximizeFlexibleTask(int taskId);
    void closeFlexibleTask(int taskId);
    void closeAllFlexibleTasks();
    void bringAllWindowsToBack();
    void moveFlexibleTaskToSplitScreen(int taskId, boolean topOrLeft);
}
