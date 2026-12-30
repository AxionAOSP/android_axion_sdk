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

package android.view;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager.RunningTaskInfo;
import android.graphics.Rect;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** @hide */
public final class AxFreeformWindowingHelper {

    public static final float GLOBAL_FREEFORM_SCALE_BASE_PORT = 0.667f;
    public static final float MINI_SCALE = 0.31f;
    public static final float PORTRAIT_ASPECT_RATIO = 0.60f;
    public static final float LANDSCAPE_ASPECT_RATIO = 1.6667f;
    public static final float CORNER_RADIUS_DP = 22.0f;

    private static final Set<Integer> MANAGED_FLEXIBLE_TASK_IDS = ConcurrentHashMap.newKeySet();

    public static void addManagedFlexibleTask(int taskId) {
        if (taskId > 0) {
            MANAGED_FLEXIBLE_TASK_IDS.add(taskId);
        }
    }

    public static void removeManagedFlexibleTask(int taskId) {
        if (taskId > 0) {
            MANAGED_FLEXIBLE_TASK_IDS.remove(taskId);
        }
    }

    public static boolean isManagedFlexibleTask(@Nullable RunningTaskInfo taskInfo) {
        if (taskInfo == null) return false;
        if (MANAGED_FLEXIBLE_TASK_IDS.contains(taskInfo.taskId)) return true;
        return taskInfo.hasParentTask()
                && MANAGED_FLEXIBLE_TASK_IDS.contains(taskInfo.parentTaskId);
    }

    private static final Set<String> UNSUPPORTED_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.systemui",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.android.axion.freeform",
            "com.android.axion.axpcmode",
            "com.android.axion.gamespace",
            "com.android.stk",
            "com.google.android.apps.googleassistant",
            "com.google.android.googlequicksearchbox"
    ));

    private AxFreeformWindowingHelper() {
    }

    public static boolean isPackageBlacklisted(@Nullable String packageName) {
        return TextUtils.isEmpty(packageName) || UNSUPPORTED_PACKAGES.contains(packageName);
    }

    public static float getMiniScale(int width, int height) {
        return MINI_SCALE;
    }

    @NonNull
    public static Rect getLogicalTaskBounds(
            int displayWidth, int displayHeight, boolean landscapeApp) {
        int minScreen = Math.max(1, Math.min(displayWidth, displayHeight));
        if (landscapeApp) {
            int w = Math.round(minScreen * LANDSCAPE_ASPECT_RATIO);
            return new Rect(0, 0, w, minScreen);
        }
        int h = Math.round(minScreen / PORTRAIT_ASPECT_RATIO);
        return new Rect(0, 0, minScreen, h);
    }

    public static float getDefaultNormalScale(
            int displayWidth, int displayHeight, boolean landscapeApp) {
        boolean displayLandscape = displayWidth > displayHeight;
        if (landscapeApp) {
            return displayLandscape ? 0.62f : 0.56f;
        }
        return displayLandscape ? 0.52f : GLOBAL_FREEFORM_SCALE_BASE_PORT;
    }

    @NonNull
    public static Rect computeScaledVisualBounds(
            int displayWidth,
            int displayHeight,
            int densityDpi,
            @NonNull Rect logicalBounds,
            float scale,
            int staggerIndex) {
        float density = densityDpi / (float) DisplayMetrics.DENSITY_DEFAULT;
        boolean displayLandscape = displayWidth > displayHeight;
        int scaledW = Math.round(logicalBounds.width() * scale);
        int scaledH = Math.round(logicalBounds.height() * scale);
        int marginPx = Math.round(14f * density);
        int topSafePx = Math.round((displayLandscape ? 16f : 52f) * density);
        int bottomSafePx = Math.round((displayLandscape ? 16f : 36f) * density);
        int offsetStep = Math.round((displayLandscape ? 14f : 22f) * density) * (staggerIndex % 3);

        int left = Math.max(marginPx, ((displayWidth - scaledW) / 2) + offsetStep);
        left = Math.min(left, Math.max(marginPx, displayWidth - scaledW - marginPx));

        int top = Math.max(topSafePx, ((displayHeight - scaledH) / 2) + offsetStep);
        top = Math.min(top, Math.max(topSafePx, displayHeight - scaledH - bottomSafePx));
        return new Rect(left, top, left + scaledW, top + scaledH);
    }
}
