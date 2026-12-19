/*
 * Copyright (C) 2025-2026 AxionOS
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
package com.axion.essentials.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.android.axion.compose.preferences.AppListPreference
import com.android.axion.compose.preferences.LocalPreferencePosition
import com.android.axion.compose.preferences.PreferenceGroup
import com.android.axion.compose.preferences.PreferencePosition
import com.axion.essentials.EssentialKeys

@Composable
fun EssentialNotificationsGroup(
    onNavigateToAppPicker: (selectedApps: Set<String>) -> Unit,
) {
    PreferenceGroup(title = stringResource(R.string.essential_notifications)) {
        item { EssentialAppsPreference(onNavigateToAppPicker = onNavigateToAppPicker) }
    }
}

@Composable
fun EssentialAppsPreference(
    modifier: Modifier = Modifier,
    onNavigateToAppPicker: (selectedApps: Set<String>) -> Unit,
    position: PreferencePosition = LocalPreferencePosition.current,
) {
    AppListPreference(
        settingKey = EssentialKeys.KEY_ESSENTIAL_PACKAGES,
        title = stringResource(R.string.essential_apps),
        description = stringResource(R.string.selected_apps_description),
        emptyText = stringResource(R.string.no_apps_selected),
        addButtonText = stringResource(R.string.add_apps),
        onAddClicked = onNavigateToAppPicker,
        position = position,
        modifier = modifier,
    )
}
