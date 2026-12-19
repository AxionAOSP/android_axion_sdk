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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Person
import android.net.Uri
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import com.axion.essentials.EssentialContactCodec

class EssentialNotification {

    companion object {
        private val NEED_CREATE_CONVERSATION_CHANNEL_PACKAGES =
            setOf(
                "com.snapchat.android",
                "com.whatsapp",
                "com.whatsapp.w4b",
                "com.skype.raider",
                "jp.naver.line.android",
                "com.kakao.talk",
            )

        private const val EXTRA_TITLE = "android.title"
        private const val EXTRA_TEXT = "android.text"
        private const val EXTRA_SUB_TEXT = "android.subText"
        private const val EXTRA_BIG_TEXT = "android.bigText"
        private const val EXTRA_CONVERSATION_TITLE = "android.conversationTitle"
        private const val EXTRA_MESSAGES = "android.messages"
        private const val EXTRA_TEXT_LINES = "android.textLines"
        private val CALL_DETAIL_DELIMITERS = charArrayOf('·', '•', '\n')
        private val TRAILING_COUNT_REGEX = Regex("""\s*\(\d+\)\s*$""")

        @JvmStatic
        fun sanitizeText(input: CharSequence?): String = EssentialContactCodec.sanitizeText(input)

        @JvmStatic
        fun getKeyFromSbn(sbn: StatusBarNotification?): String {
            if (sbn == null) return ""
            return sbn.key?.takeIf { it.isNotEmpty() }
                ?: "${sbn.packageName}_${sbn.uid}_${sbn.id}_${sbn.tag ?: ""}"
        }

        @JvmStatic
        fun isNeedCreateConversationChannel(packageName: String): Boolean {
            return packageName in NEED_CREATE_CONVERSATION_CHANNEL_PACKAGES
        }
    }

    var sbn: StatusBarNotification? = null
        private set
    var notificationChannel: NotificationChannel? = null
        private set
    var ranking: NotificationListenerService.Ranking? = null
        private set
    var key: String? = null
        private set
    var packageName: String? = null
        private set
    var channelId: String? = null
        private set
    var ringtone: String? = null
        private set
    var userId: Int = 0
        private set
    var isGroupSummaryNotification: Boolean = false
        private set
    var isGroupConversation: Boolean = false
        private set
    var isInheritEssential: Boolean = false
    val contents: MutableList<String> = mutableListOf()
    val senderInfos: MutableList<String> = mutableListOf()
    val personUris: MutableSet<String> = mutableSetOf()
    val latestSenderNames: MutableSet<String> = mutableSetOf()
    val latestSenderUris: MutableSet<String> = mutableSetOf()

    constructor(sbn: StatusBarNotification?, channel: NotificationChannel?, fillContents: Boolean) {
        this.sbn = sbn
        updateNotificationChannel(channel)
        sbn?.let {
            userId = it.user.identifier
            packageName = it.packageName
            key = getKeyFromSbn(it)
            it.notification?.let { notif ->
                isGroupSummaryNotification = notif.isGroupSummary
                if (fillContents) {
                    fillContentsAndSender(notif)
                }
            }
        }
    }

    constructor(
        sbn: StatusBarNotification?,
        ranking: NotificationListenerService.Ranking?,
        fillContents: Boolean,
    ) {
        this.sbn = sbn
        this.ranking = ranking
        updateNotificationChannel(ranking?.channel)
        sbn?.let {
            userId = it.user.identifier
            packageName = it.packageName
            key = getKeyFromSbn(it)
            it.notification?.let { notif ->
                isGroupSummaryNotification = notif.isGroupSummary
                if (fillContents) {
                    fillContentsAndSender(notif)
                }
            }
        }
        if (fillContents) {
            fillShortcutInfo(ranking)
        }
    }

    constructor(key: String?) {
        this.key = key
    }

    private fun fillShortcutInfo(ranking: NotificationListenerService.Ranking?) {
        val shortcut = ranking?.conversationShortcutInfo ?: return
        fillSender(shortcut.label)
        shortcut.persons?.forEach { person -> fillPerson(person) }
    }

    private fun fillPerson(person: Person?) {
        if (person == null) return
        fillSender(person.name)
        sanitizeText(person.uri).takeIf { it.isNotEmpty() }?.let { personUris.add(it) }
    }

    private fun isCallRelatedNotification(notification: Notification, bundle: Bundle): Boolean {
        val category = notification.category
        if (category == Notification.CATEGORY_CALL ||
            category == Notification.CATEGORY_MISSED_CALL ||
            category == Notification.CATEGORY_VOICEMAIL
        ) {
            return true
        }
        if (notification.isStyle(Notification.CallStyle::class.java) ||
            bundle.containsKey(Notification.EXTRA_CALL_PERSON) ||
            bundle.containsKey(Notification.EXTRA_CALL_TYPE)
        ) {
            return true
        }
        val ch = (channelId ?: notification.channelId)?.lowercase()
        if (!ch.isNullOrEmpty() &&
            (ch.contains("call") || ch.contains("voicemail") || ch.contains("incall"))
        ) {
            return true
        }
        val pkg = packageName?.lowercase()
        if (!pkg.isNullOrEmpty() &&
            (pkg.contains("dialer") || pkg.contains("telecom") || pkg.contains("incallui"))
        ) {
            return true
        }
        return false
    }

    private fun fillCallSenderCandidates(raw: CharSequence?) {
        if (raw == null) return
        val rawStr = raw.toString()
        fillSender(rawStr)
        if (rawStr.indexOfAny(CALL_DETAIL_DELIMITERS) >= 0) {
            rawStr.split(*CALL_DETAIL_DELIMITERS).forEach { part ->
                val cleaned = sanitizeText(part).replace(TRAILING_COUNT_REGEX, "")
                if (cleaned.isNotEmpty()) {
                    senderInfos.add(cleaned)
                }
            }
        } else {
            val stripped = sanitizeText(rawStr).replace(TRAILING_COUNT_REGEX, "")
            if (stripped.isNotEmpty()) {
                senderInfos.add(stripped)
            }
        }
    }

    private fun fillContentsAndSender(notification: Notification) {
        val bundle = notification.extras ?: return
        val rawTitle = bundle.getCharSequence(EXTRA_TITLE, null)
        val rawText = bundle.getCharSequence(EXTRA_TEXT, null)
        val rawSubText = bundle.getCharSequence(EXTRA_SUB_TEXT, null)
        val rawBigText = bundle.getCharSequence(EXTRA_BIG_TEXT, null)
        val convTitle =
            sanitizeText(bundle.getCharSequence(EXTRA_CONVERSATION_TITLE, null)).takeIf {
                it.isNotEmpty()
            }

        val title = sanitizeText(rawTitle).takeIf { it.isNotEmpty() }
        fillContentAndSender(title)
        fillContent(rawText)
        fillContent(rawSubText)
        fillContent(rawBigText)

        if (isCallRelatedNotification(notification, bundle)) {
            fillCallSenderCandidates(title)
            fillCallSenderCandidates(rawText)
            fillCallSenderCandidates(rawSubText)
            fillCallSenderCandidates(rawBigText)
        }

        bundle.getParcelable(Notification.EXTRA_CALL_PERSON, Person::class.java)?.let {
            fillPerson(it)
        }

        bundle.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)?.forEach {
            person ->
            fillPerson(person)
        }

        @Suppress("DEPRECATION")
        bundle.getStringArray(Notification.EXTRA_PEOPLE)?.forEach { uri ->
            sanitizeText(uri).takeIf { it.isNotEmpty() }?.let { personUris.add(it) }
        }

        @Suppress("DEPRECATION")
        (bundle.get(EXTRA_MESSAGES) as? Array<*>)?.forEach { msg ->
            (msg as? Bundle)?.let { msgBundle ->
                val senderName = sanitizeText(msgBundle.getCharSequence("sender"))
                val senderPerson = msgBundle.getParcelable("sender_person", Person::class.java)
                val personName = sanitizeText(senderPerson?.name)
                val personUri = sanitizeText(senderPerson?.uri)

                fillSender(senderName)
                fillPerson(senderPerson)
                fillContent(msgBundle.getCharSequence("text"))

                val resolvedName = personName.ifEmpty { senderName }
                if (resolvedName.isNotEmpty()) {
                    latestSenderNames.add(resolvedName)
                }
                if (personUri.isNotEmpty()) {
                    latestSenderUris.add(personUri)
                }
            }
        }

        isGroupConversation =
            if (bundle.containsKey(Notification.EXTRA_IS_GROUP_CONVERSATION)) {
                bundle.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)
            } else {
                !convTitle.isNullOrEmpty() &&
                    latestSenderNames.isNotEmpty() &&
                    latestSenderNames.any { !convTitle.equals(it, ignoreCase = true) }
            }

        if (!isGroupConversation) {
            fillSender(convTitle)
        }
    }

    fun hasExplicitSenderMetadata(): Boolean {
        return personUris.isNotEmpty() ||
            latestSenderUris.isNotEmpty() ||
            latestSenderNames.isNotEmpty() ||
            senderInfos.isNotEmpty()
    }

    private fun fillSender(charSequence: CharSequence?) {
        sanitizeText(charSequence).takeIf { it.isNotEmpty() }?.let { senderInfos.add(it) }
    }

    private fun fillContent(charSequence: CharSequence?) {
        sanitizeText(charSequence).takeIf { it.isNotEmpty() }?.let { contents.add(it) }
    }

    private fun fillContentAndSender(charSequence: CharSequence?) {
        sanitizeText(charSequence).takeIf { it.isNotEmpty() }?.let {
            contents.add(it)
            senderInfos.add(it)
        }
    }

    private fun updateNotificationChannel(channel: NotificationChannel?) {
        notificationChannel = channel
        channel?.let {
            channelId = it.id
            ringtone =
                when {
                    it.sound != null && it.sound != Uri.EMPTY -> it.sound.toString()
                    it.sound == null -> "null"
                    else -> null
                }
        } ?: run { channelId = null }
    }

    fun canBeEssentialNotification(): Boolean {
        if (isInheritEssential) return true
        return isImportantNotification() && ringtone != null && hasNotificationContent()
    }

    fun hasNotificationContent(): Boolean {
        if (!isGroupSummaryNotification) return true
        return sbn?.notification?.extras?.containsKey(EXTRA_TEXT_LINES) == true
    }

    fun isBubbleNotification(): Boolean {
        return sbn?.notification?.let { (it.flags and Notification.FLAG_BUBBLE) != 0 } ?: false
    }

    fun isImportantNotification(): Boolean {
        return notificationChannel?.importance?.let { it >= NotificationManager.IMPORTANCE_DEFAULT }
            ?: false
    }

    fun getName(): CharSequence {
        ranking?.conversationShortcutInfo?.label?.let { return it }
        sbn?.notification?.extras?.let { extras ->
            var name = extras.getCharSequence(EXTRA_CONVERSATION_TITLE)
            if (TextUtils.isEmpty(name)) {
                name = extras.getCharSequence(EXTRA_TITLE)
            }
            if (!TextUtils.isEmpty(name)) return name!!
        }
        return "fallback"
    }
}
