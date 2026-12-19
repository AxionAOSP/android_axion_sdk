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
package com.axion.systemui.essentials

import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.statusbar.notification.collection.GroupEntry
import com.android.systemui.statusbar.notification.collection.ListEntry
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import javax.inject.Inject

@SysUISingleton
class EssentialProvider
@Inject
constructor(
    private val essentialNotificationManager: EssentialNotificationManager,
) {
    fun isNotificationEntryWithAtLeastOneEssentialChild(entry: ListEntry?): Boolean {
        if (entry == null) return false
        val representativeEntry = entry.representativeEntry ?: return false

        if (entry is GroupEntry) {
            for (child in entry.children) {
                if (isEssentialNotification(child)) return true
            }
        }
        return isEssentialNotification(representativeEntry)
    }

    fun isEssentialNotification(entry: NotificationEntry?): Boolean {
        val sbn = entry?.sbn ?: return false
        val ranking = entry.ranking
        val key = EssentialNotification.getKeyFromSbn(sbn)
        essentialNotificationManager.getCachedEvaluation(key, sbn, ranking)?.let { return it }

        val essentialNotification = EssentialNotification(sbn, ranking, true)
        essentialNotificationManager.inheritEssentialNotificationIfNeeded(essentialNotification)
        val isEssential =
            essentialNotificationManager.shouldAddEssentialNotification(essentialNotification)
        if (essentialNotificationManager.isNeedInheritEssentialNotification(
                essentialNotification
            )
        ) {
            if (isEssential && !essentialNotification.isInheritEssential) {
                essentialNotificationManager.addEssentialNotificationKey(essentialNotification)
            } else if (!isEssential && essentialNotification.hasExplicitSenderMetadata()) {
                essentialNotificationManager.removeEssentialNotificationKey(essentialNotification)
            }
        }
        essentialNotificationManager.putCachedEvaluation(key, sbn, ranking, isEssential)
        return isEssential
    }

    fun invalidateEntryCache(entry: NotificationEntry?) {
        val key = EssentialNotification.getKeyFromSbn(entry?.sbn)
        if (key.isNotEmpty()) {
            essentialNotificationManager.invalidateCachedEvaluation(key)
        }
    }

    fun isEssentialPackage(packageName: String?): Boolean {
        return essentialNotificationManager.isEssentialPackage(packageName)
    }

    fun addOnEssentialChangedListener(
        listener: EssentialNotificationManager.OnEssentialPackagesChangedListener
    ) {
        essentialNotificationManager.addOnEssentialPackagesChangedListener(listener)
    }

    fun removeOnEssentialChangedListener(
        listener: EssentialNotificationManager.OnEssentialPackagesChangedListener
    ) {
        essentialNotificationManager.removeOnEssentialPackagesChangedListener(listener)
    }

    fun removeEssentialNotification(entry: NotificationEntry?) {
        val key = EssentialNotification.getKeyFromSbn(entry?.sbn)
        if (key.isNotEmpty()) {
            essentialNotificationManager.removeEssentialNotificationByKey(key)
        }
    }
}
