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

import android.os.Handler
import android.os.Looper
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.statusbar.notification.collection.BundleEntry
import com.android.systemui.statusbar.notification.collection.BundleSpec
import com.android.systemui.statusbar.notification.collection.GroupEntry
import com.android.systemui.statusbar.notification.collection.ListEntry
import com.android.systemui.statusbar.notification.collection.NotifPipeline
import com.android.systemui.statusbar.notification.collection.NotificationEntry
import com.android.systemui.statusbar.notification.collection.PipelineEntry
import com.android.systemui.statusbar.notification.collection.coordinator.Coordinator
import com.android.systemui.statusbar.notification.collection.listbuilder.pluggable.NotifSectioner
import com.android.systemui.statusbar.notification.collection.notifcollection.NotifCollectionListener
import com.android.systemui.statusbar.notification.headsup.HeadsUpManager
import com.android.systemui.statusbar.notification.headsup.OnHeadsUpChangedListener
import com.android.systemui.statusbar.notification.shared.NotificationBundleUi
import com.android.systemui.statusbar.notification.stack.BUCKET_ESSENTIAL
import dagger.Lazy
import javax.inject.Inject

@SysUISingleton
class AxEssentialCoordinator
@Inject
constructor(
    private val essentialProvider: EssentialProvider,
    private val headsUpManagerLazy: Lazy<HeadsUpManager>,
) : Coordinator {

    private val headsUpManager: HeadsUpManager
        get() = headsUpManagerLazy.get()

    private var attached = false

    val sectioner: NotifSectioner =
        object : NotifSectioner("Essential", BUCKET_ESSENTIAL) {
            override fun isInSection(entry: PipelineEntry): Boolean {
                return entry is BundleEntry && entry.key == BundleSpec.ESSENTIAL.key
            }
        }

    override fun attach(pipeline: NotifPipeline) {
        if (!NotificationBundleUi.isEnabled || attached) return
        attached = true
        val mainHandler = Handler(Looper.getMainLooper())
        essentialProvider.addOnEssentialChangedListener(
            object : EssentialNotificationManager.OnEssentialPackagesChangedListener {
                override fun onEssentialPackagesChanged() {
                    sectioner.invalidateList("essential packages changed")
                }
            }
        )
        headsUpManager.addListener(
            object : OnHeadsUpChangedListener {
                override fun onHeadsUpStateChanged(entry: NotificationEntry, isHeadsUp: Boolean) {
                    if (!isHeadsUp && essentialProvider.isEssentialNotification(entry)) {
                        mainHandler.post {
                            sectioner.invalidateList("essential headsUp ended: ${entry.key}")
                        }
                    }
                }
            }
        )
        pipeline.addCollectionListener(
            object : NotifCollectionListener {
                override fun onEntryRemoved(entry: NotificationEntry, reason: Int) {
                    essentialProvider.removeEssentialNotification(entry)
                }
            }
        )
    }

    fun isEssentialEntry(entry: ListEntry): Boolean {
        if (entry is GroupEntry) {
            if (entry.children.isEmpty()) return false
            return entry.children.all { child -> essentialProvider.isEssentialNotification(child) }
        }
        return essentialProvider.isEssentialNotification(entry as? NotificationEntry)
    }

    fun getEssentialBundleId(entry: ListEntry): String? {
        if (isHeadsUpEntry(entry)) return null
        return BundleSpec.ESSENTIAL.key
    }

    private fun isHeadsUpEntry(entry: ListEntry): Boolean {
        if (entry is GroupEntry) {
            return entry.children.any { child -> headsUpManager.isHeadsUpEntry(child.key) }
        }
        return headsUpManager.isHeadsUpEntry(entry.key)
    }

    fun isStabilityBypassAllowed(entry: NotificationEntry): Boolean {
        return essentialProvider.isEssentialNotification(entry)
    }

    fun isStabilityBypassAllowed(entry: GroupEntry): Boolean {
        return essentialProvider.isNotificationEntryWithAtLeastOneEssentialChild(entry)
    }

    fun getSnoozePackageName(entry: NotificationEntry): String = entry.sbn.packageName

    fun shouldKeepHeadsUpPinned(entry: NotificationEntry?, reorderingAllowed: Boolean): Boolean {
        if (entry == null || reorderingAllowed) return false
        return essentialProvider.isEssentialNotification(entry)
    }
}
