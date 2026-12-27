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

/** @hide */
oneway interface IAxFreeformStateListener {
    void onTaskOperate(int type, in ActivityManager.RunningTaskInfo taskInfo);
    void onTaskOperateExt(int type, in ActivityManager.RunningTaskInfo taskInfo, boolean isFromMinimize);
    void onTaskWindowingModeChanged(int prevMode, int currentMode, in ActivityManager.RunningTaskInfo taskInfo);
    void onTaskRemoved(int taskId, String packageName, int uid);
    void onSidebarExpandChanged(boolean expanded);
}
