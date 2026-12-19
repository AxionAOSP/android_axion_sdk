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
package com.axion.essentials

import android.content.ContentResolver
import android.provider.Settings

object EssentialKeys {
    const val KEY_ESSENTIAL_PACKAGES = "essential_app_list"
}

object EssentialContactCodec {
    fun getApps(contentResolver: ContentResolver): Set<String> {
        val saved = Settings.Secure.getString(contentResolver, EssentialKeys.KEY_ESSENTIAL_PACKAGES) ?: ""
        return if (saved.isEmpty()) emptySet()
        else saved.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    fun saveApps(contentResolver: ContentResolver, packages: Set<String>) {
        Settings.Secure.putString(
            contentResolver,
            EssentialKeys.KEY_ESSENTIAL_PACKAGES,
            packages.joinToString(","),
        )
    }
}
