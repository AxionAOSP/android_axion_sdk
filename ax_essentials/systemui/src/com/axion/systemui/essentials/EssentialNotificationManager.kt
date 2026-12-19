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

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.ContactsContract
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telephony.PhoneNumberUtils
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.statusbar.NotificationLockscreenUserManager
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.axion.essentials.EssentialContactCodec
import com.axion.essentials.EssentialKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executor
import javax.inject.Inject

@SysUISingleton
class EssentialNotificationManager
@Inject
constructor(
    @Application private val context: Context,
    private val lockscreenUserManager: NotificationLockscreenUserManager,
    private val keyguardStateController: KeyguardStateController,
    @Background private val backgroundExecutor: Executor,
) {
    companion object {
        private const val TAG = "EssentialNotificationManager"
        const val KEY_ESSENTIAL_PACKAGES = EssentialKeys.KEY_ESSENTIAL_PACKAGES
        const val KEY_ESSENTIAL_CONTACTS = EssentialKeys.KEY_ESSENTIAL_CONTACTS
        const val KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS =
            EssentialKeys.KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS
        private const val MAIN_USER_ID = 0
        private const val CONTACTS_REFRESH_DEBOUNCE_MS = 500L
        private const val MIN_PHONE_DIGITS = 6
        private const val SQL_IN_BATCH_SIZE = 500
        private val EMBEDDED_PHONE_REGEX = Regex("""\+?\d[\d ()\-./]{4,}\d""")
        private val ANGLE_EMAIL_REGEX = Regex("""^(.+?)\s*<([^<>@\s]+@[^<>@\s]+)>\s*$""")
        private val TRAILING_COUNT_REGEX = Regex("""\s*\(\d+\)\s*$""")

        @VisibleForTesting
        fun parseContactListJson(rawJson: String?): List<EssentialContactRecord> {
            return EssentialContactCodec.parseContacts(rawJson).map {
                EssentialContactRecord(
                    lookupKey = it.lookupKey,
                    displayName = it.displayName,
                    phones = it.phones,
                    emails = it.emails,
                )
            }
        }

        @VisibleForTesting
        fun extractLookupKeyFromUri(uriString: String): String? {
            val uri =
                try {
                    Uri.parse(uriString)
                } catch (_: Exception) {
                    return null
                }
            if (uri.scheme != "content") return null
            if (uri.authority != ContactsContract.AUTHORITY && uri.authority != "contacts") {
                return null
            }
            val segments = uri.pathSegments ?: return null
            val lookupIdx = segments.indexOf("lookup")
            if (lookupIdx >= 0 && lookupIdx + 1 < segments.size) {
                return EssentialNotification.sanitizeText(Uri.decode(segments[lookupIdx + 1]))
                    .takeIf { it.isNotEmpty() }
            }
            return null
        }

        @VisibleForTesting
        fun extractPhoneLookupFromUri(uriString: String): String? {
            val uri =
                try {
                    Uri.parse(uriString)
                } catch (_: Exception) {
                    return null
                }
            if (uri.scheme != "content") return null
            if (uri.authority != ContactsContract.AUTHORITY && uri.authority != "contacts") {
                return null
            }
            val segments = uri.pathSegments ?: return null
            val idx = segments.indexOf("phone_lookup")
            if (idx >= 0 && idx + 1 < segments.size) {
                return EssentialNotification.sanitizeText(Uri.decode(segments[idx + 1])).takeIf {
                    it.isNotEmpty()
                }
            }
            return null
        }

        @VisibleForTesting
        fun extractContactIdFromUri(uriString: String): Long? {
            val uri =
                try {
                    Uri.parse(uriString)
                } catch (_: Exception) {
                    return null
                }
            if (uri.scheme != "content") return null
            if (uri.authority != ContactsContract.AUTHORITY && uri.authority != "contacts") {
                return null
            }
            val segments = uri.pathSegments ?: return null
            if (segments.isEmpty()) return null
            val contactsIdx = segments.indexOf("contacts")
            if (contactsIdx < 0) return null
            val lastSegment = segments.lastOrNull() ?: return null
            return lastSegment.toLongOrNull()
        }

        @VisibleForTesting
        fun looksLikePhoneNumber(value: String): Boolean {
            var digits = 0
            for (ch in value) {
                if (ch.isLetter()) return false
                if (ch.isDigit()) digits++
            }
            return digits >= MIN_PHONE_DIGITS
        }

        @VisibleForTesting
        fun digitsOnly(value: String): String = EssentialContactCodec.digitsOnly(value)

        private fun stripLeadingTrunkZero(digits: String): String {
            var idx = 0
            while (idx < digits.length && digits[idx] == '0') idx++
            return digits.substring(idx)
        }

        @VisibleForTesting
        fun phoneNumbersMatch(a: String, b: String): Boolean {
            val cleanA = EssentialNotification.sanitizeText(a)
            val cleanB = EssentialNotification.sanitizeText(b)
            if (cleanA.isEmpty() || cleanB.isEmpty()) return false
            if (PhoneNumberUtils.compare(cleanA, cleanB)) return true
            val digitsA = digitsOnly(cleanA)
            val digitsB = digitsOnly(cleanB)
            if (digitsA.length < MIN_PHONE_DIGITS || digitsB.length < MIN_PHONE_DIGITS) {
                return false
            }
            if (digitsA == digitsB) return true
            if (digitsA.length >= 10 &&
                digitsB.length >= 10 &&
                digitsA.takeLast(10) == digitsB.takeLast(10)
            ) {
                return true
            }
            val strippedA = stripLeadingTrunkZero(digitsA)
            val strippedB = stripLeadingTrunkZero(digitsB)
            if (strippedA.length >= 7 && strippedB.length >= 7) {
                if (strippedA == strippedB) return true
                val minLen = minOf(strippedA.length, strippedB.length)
                if (minLen in 8..10 &&
                    (digitsA.startsWith("0") ||
                        digitsB.startsWith("0") ||
                        cleanA.startsWith("+") ||
                        cleanB.startsWith("+")) &&
                    strippedA.takeLast(minLen) == strippedB.takeLast(minLen)
                ) {
                    return true
                }
            }
            return false
        }
    }

    data class EssentialContactRecord(
        val lookupKey: String,
        val displayName: String,
        val phones: List<String>,
        val emails: List<String>,
        val contactId: Long? = null,
        val resolvedLookupKey: String? = null,
        val altDisplayName: String? = null,
    )

    data class ContactMatchIndex(
        val lookupKeys: Set<String>,
        val contactIds: Set<Long>,
        val displayNames: Set<String>,
        val emails: Set<String>,
        val rawPhones: List<String>,
    ) {
        val isEmpty: Boolean
            get() =
                lookupKeys.isEmpty() &&
                    contactIds.isEmpty() &&
                    displayNames.isEmpty() &&
                    emails.isEmpty() &&
                    rawPhones.isEmpty()

        fun matchesUri(uriString: String): Boolean {
            val trimmed = EssentialNotification.sanitizeText(uriString)
            if (trimmed.isEmpty()) return false

            extractLookupKeyFromUri(trimmed)?.let { lookupKey ->
                if (lookupKey in lookupKeys) return true
                if ('.' in lookupKey && lookupKey.split('.').any { it in lookupKeys }) {
                    return true
                }
            }

            if (rawPhones.isNotEmpty()) {
                extractPhoneLookupFromUri(trimmed)?.let { phone ->
                    if (matchesPhone(phone)) return true
                }
            }

            if (contactIds.isNotEmpty()) {
                extractContactIdFromUri(trimmed)?.let { contactId ->
                    if (contactId in contactIds) return true
                }
            }

            val lower = trimmed.lowercase()
            if (lower.startsWith("tel:")) {
                val phone = EssentialNotification.sanitizeText(Uri.decode(trimmed.substring(4)))
                if (phone.isNotEmpty() && matchesPhone(phone)) return true
            } else if (lower.startsWith("mailto:")) {
                val email =
                    EssentialNotification.sanitizeText(Uri.decode(trimmed.substring(7))).lowercase()
                if (email.isNotEmpty() && email in emails) return true
            }
            return false
        }

        fun matchesSenderText(sender: String): Boolean {
            val cleaned = EssentialNotification.sanitizeText(sender)
            if (cleaned.isEmpty()) return false
            val lower = cleaned.lowercase()
            if (lower in displayNames) return true
            if (lower in emails) return true

            if (')' == cleaned.last()) {
                val withoutCount = cleaned.replace(TRAILING_COUNT_REGEX, "").lowercase()
                if (withoutCount.isNotEmpty() && withoutCount in displayNames) return true
            }

            if ('<' in cleaned && '>' in cleaned) {
                ANGLE_EMAIL_REGEX.matchEntire(cleaned)?.let { m ->
                    val namePart = EssentialNotification.sanitizeText(m.groupValues[1]).lowercase()
                    val emailPart = EssentialNotification.sanitizeText(m.groupValues[2]).lowercase()
                    if (namePart.isNotEmpty() && namePart in displayNames) return true
                    if (emailPart.isNotEmpty() && emailPart in emails) return true
                }
            }

            if (rawPhones.isNotEmpty()) {
                if (looksLikePhoneNumber(cleaned) && matchesPhone(cleaned)) {
                    return true
                }
                for (match in EMBEDDED_PHONE_REGEX.findAll(cleaned)) {
                    val candidate = match.value
                    if (digitsOnly(candidate).length >= MIN_PHONE_DIGITS &&
                        matchesPhone(candidate)
                    ) {
                        return true
                    }
                }
            }
            return false
        }

        private fun matchesPhone(candidate: String): Boolean {
            return rawPhones.any { stored -> phoneNumbersMatch(stored, candidate) }
        }

        companion object {
            val EMPTY =
                ContactMatchIndex(emptySet(), emptySet(), emptySet(), emptySet(), emptyList())

            private fun addLookupKeyAndSegments(target: MutableSet<String>, key: String?) {
                val cleaned = EssentialNotification.sanitizeText(key)
                if (cleaned.isEmpty()) return
                target.add(cleaned)
                if ('.' in cleaned) {
                    cleaned.split('.').forEach { part ->
                        if (part.isNotEmpty()) target.add(part)
                    }
                }
            }

            fun fromRecords(records: List<EssentialContactRecord>): ContactMatchIndex {
                if (records.isEmpty()) return EMPTY
                val lookupKeys = mutableSetOf<String>()
                val contactIds = mutableSetOf<Long>()
                val displayNames = mutableSetOf<String>()
                val emails = mutableSetOf<String>()
                val phones = mutableListOf<String>()
                for (record in records) {
                    addLookupKeyAndSegments(lookupKeys, record.lookupKey)
                    addLookupKeyAndSegments(lookupKeys, record.resolvedLookupKey)
                    record.contactId?.let { contactIds.add(it) }
                    EssentialNotification.sanitizeText(record.displayName)
                        .takeIf { it.isNotEmpty() }
                        ?.let { displayNames.add(it.lowercase()) }
                    EssentialNotification.sanitizeText(record.altDisplayName)
                        .takeIf { it.isNotEmpty() }
                        ?.let { displayNames.add(it.lowercase()) }
                    record.emails.forEach { email ->
                        EssentialNotification.sanitizeText(email)
                            .takeIf { it.isNotEmpty() }
                            ?.let { emails.add(it.lowercase()) }
                    }
                    record.phones.forEach { phone ->
                        EssentialNotification.sanitizeText(phone)
                            .takeIf { it.isNotEmpty() }
                            ?.let { phones.add(it) }
                    }
                }
                return ContactMatchIndex(lookupKeys, contactIds, displayNames, emails, phones)
            }
        }
    }

    interface OnEssentialPackagesChangedListener {
        fun onEssentialPackagesChanged()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val settingsObserver = SettingsObserver()
    private val contactsObserver = ContactsObserver()
    private val contactsRefreshRunnable = Runnable { refreshContactsFromProviderAsync() }
    private val userNotificationMaps =
        ConcurrentHashMap<Int, ConcurrentHashMap<String, EssentialNotification>>()
    private val inheritPackages =
        setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.google.android.apps.messaging",
            "org.telegram.messenger",
            "com.facebook.orca",
        )

    @Volatile private var essentialPackages: Set<String> = emptySet()

    @Volatile private var savedContactRecords: List<EssentialContactRecord> = emptyList()

    @Volatile private var contactMatchIndex: ContactMatchIndex = ContactMatchIndex.EMPTY

    @Volatile private var includeGroupConversations: Boolean = false

    private data class CachedEval(
        val sbnIdentity: Int,
        val rankingIdentity: Int,
        val postTime: Long,
        val isEssential: Boolean,
    )

    private val isEssentialCache = ConcurrentHashMap<String, Boolean>()
    private val sbnEvalCache = ConcurrentHashMap<String, CachedEval>()
    private val listeners = CopyOnWriteArraySet<OnEssentialPackagesChangedListener>()

    @Volatile private var currentUserId = 0

    @Volatile
    var isEnabled = true
        private set

    init {
        currentUserId = lockscreenUserManager.currentUserId
        lockscreenUserManager.addUserChangedListener(
            object : NotificationLockscreenUserManager.UserChangedListener {
                override fun onUserChanged(userId: Int) {
                    setCurrentUserId(userId)
                }
            }
        )
        keyguardStateController.addCallback(
            object : KeyguardStateController.Callback {
                override fun onKeyguardShowingChanged() {
                    if (!keyguardStateController.isShowing &&
                        savedContactRecords.any { it.lookupKey.isNotEmpty() && it.contactId == null }
                    ) {
                        scheduleContactsRefresh()
                    }
                }
            }
        )
        val resolver = context.contentResolver
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(KEY_ESSENTIAL_PACKAGES),
            false,
            settingsObserver,
            UserHandle.USER_ALL,
        )
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(KEY_ESSENTIAL_CONTACTS),
            false,
            settingsObserver,
            UserHandle.USER_ALL,
        )
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS),
            false,
            settingsObserver,
            UserHandle.USER_ALL,
        )
        try {
            resolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                contactsObserver,
                UserHandle.USER_ALL,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Unable to observe ContactsContract", e)
        }
        loadSettings()
        Log.d(TAG, "Initialized with userId: $currentUserId")
    }

    private fun loadSettings() {
        loadEssentialPackages(notify = false)
        loadEssentialContacts(notify = false)
        loadIncludeGroupConversations(notify = false)
        clearCache()
        notifyListeners()
    }

    private fun loadEssentialPackages(notify: Boolean = true) {
        val loaded = mutableSetOf<String>()
        try {
            Settings.Secure.getStringForUser(
                    context.contentResolver,
                    KEY_ESSENTIAL_PACKAGES,
                    currentUserId,
                )
                ?.split(",")
                ?.forEach { pkg -> pkg.trim().takeIf { it.isNotEmpty() }?.let { loaded.add(it) } }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading essential packages from settings", e)
        }
        essentialPackages = loaded
        if (notify) {
            clearCache()
            notifyListeners()
        }
    }

    private fun loadEssentialContacts(notify: Boolean = true) {
        val rawJson =
            try {
                Settings.Secure.getStringForUser(
                    context.contentResolver,
                    KEY_ESSENTIAL_CONTACTS,
                    currentUserId,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error loading essential contacts from settings", e)
                null
            }
        val records = parseContactListJson(rawJson)
        savedContactRecords = records
        contactMatchIndex = ContactMatchIndex.fromRecords(records)
        if (records.any { it.lookupKey.isNotEmpty() }) {
            scheduleContactsRefresh()
        }
        if (notify) {
            clearCache()
            notifyListeners()
        }
    }

    private fun loadIncludeGroupConversations(notify: Boolean = true) {
        includeGroupConversations =
            try {
                Settings.Secure.getIntForUser(
                    context.contentResolver,
                    KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS,
                    0,
                    currentUserId,
                ) == 1
            } catch (e: Exception) {
                Log.e(TAG, "Error loading essential contacts group flag", e)
                false
            }
        if (notify) {
            clearCache()
            notifyListeners()
        }
    }

    private fun scheduleContactsRefresh() {
        mainHandler.removeCallbacks(contactsRefreshRunnable)
        mainHandler.postDelayed(contactsRefreshRunnable, CONTACTS_REFRESH_DEBOUNCE_MS)
    }

    private fun refreshContactsFromProviderAsync() {
        val snapshot = savedContactRecords
        val userId = currentUserId
        if (snapshot.none { it.lookupKey.isNotEmpty() }) return

        backgroundExecutor.execute {
            val merged = refreshContactRecordsForUser(snapshot, userId)
            if (savedContactRecords !== snapshot || currentUserId != userId) return@execute
            val newIndex = ContactMatchIndex.fromRecords(merged)
            if (newIndex != contactMatchIndex) {
                contactMatchIndex = newIndex
                clearCache()
                notifyListeners()
            }
        }
    }

    private fun refreshContactRecordsForUser(
        records: List<EssentialContactRecord>,
        userId: Int,
    ): List<EssentialContactRecord> {
        val userResolver =
            try {
                context
                    .createContextAsUser(
                        UserHandle.of(if (userId < 0) MAIN_USER_ID else userId),
                        0,
                    )
                    .contentResolver
            } catch (_: Exception) {
                context.contentResolver
            }

        val lookupKeys =
            records.mapNotNull { it.lookupKey.takeIf { key -> key.isNotEmpty() } }.toSet()
        if (lookupKeys.isEmpty()) return records

        val idToSavedKey = mutableMapOf<Long, String>()
        val savedKeyToContactId = mutableMapOf<String, Long>()
        val resolvedLookupKeys = mutableMapOf<String, String>()
        val liveNames = mutableMapOf<String, String>()
        val liveAltNames = mutableMapOf<String, String>()
        val livePhones = mutableMapOf<String, MutableSet<String>>()
        val liveEmails = mutableMapOf<String, MutableSet<String>>()
        val matchedKeys = mutableSetOf<String>()

        try {
            val contactProjection =
                arrayOf(
                    ContactsContract.Contacts._ID,
                    ContactsContract.Contacts.LOOKUP_KEY,
                    ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                    ContactsContract.Contacts.DISPLAY_NAME_ALTERNATIVE,
                )

            lookupKeys.toList().chunked(SQL_IN_BATCH_SIZE).forEach { batch ->
                val placeholders = batch.joinToString(",") { "?" }
                userResolver
                    .query(
                        ContactsContract.Contacts.CONTENT_URI,
                        contactProjection,
                        "${ContactsContract.Contacts.LOOKUP_KEY} IN ($placeholders)",
                        batch.toTypedArray(),
                        null,
                    )
                    ?.use { cursor ->
                        val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                        val keyIdx = cursor.getColumnIndex(ContactsContract.Contacts.LOOKUP_KEY)
                        val nameIdx =
                            cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                        val altIdx =
                            cursor.getColumnIndex(
                                ContactsContract.Contacts.DISPLAY_NAME_ALTERNATIVE
                            )
                        while (cursor.moveToNext()) {
                            val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                            val key = if (keyIdx >= 0) cursor.getString(keyIdx) else continue
                            if (key.isNullOrEmpty()) continue
                            matchedKeys.add(key)
                            idToSavedKey[id] = key
                            savedKeyToContactId[key] = id
                            resolvedLookupKeys[key] = key
                            val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
                            if (!name.isNullOrEmpty()) {
                                liveNames[key] = name
                            }
                            val altName =
                                if (altIdx >= 0) cursor.getString(altIdx)?.trim() else null
                            if (!altName.isNullOrEmpty()) {
                                liveAltNames[key] = altName
                            }
                        }
                    }
            }

            val unresolvedKeys = lookupKeys - matchedKeys
            for (savedKey in unresolvedKeys) {
                val lookupUri =
                    ContactsContract.Contacts.CONTENT_LOOKUP_URI.buildUpon()
                        .appendPath(savedKey)
                        .build()
                userResolver.query(lookupUri, contactProjection, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                        val keyIdx = cursor.getColumnIndex(ContactsContract.Contacts.LOOKUP_KEY)
                        val nameIdx =
                            cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                        val altIdx =
                            cursor.getColumnIndex(
                                ContactsContract.Contacts.DISPLAY_NAME_ALTERNATIVE
                            )
                        val id = if (idIdx >= 0) cursor.getLong(idIdx) else return@use
                        val currentKey = if (keyIdx >= 0) cursor.getString(keyIdx)?.trim() else null
                        idToSavedKey[id] = savedKey
                        savedKeyToContactId[savedKey] = id
                        if (!currentKey.isNullOrEmpty()) {
                            resolvedLookupKeys[savedKey] = currentKey
                        }
                        val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
                        if (!name.isNullOrEmpty()) {
                            liveNames[savedKey] = name
                        }
                        val altName = if (altIdx >= 0) cursor.getString(altIdx)?.trim() else null
                        if (!altName.isNullOrEmpty()) {
                            liveAltNames[savedKey] = altName
                        }
                    }
                }
            }

            if (idToSavedKey.isNotEmpty()) {
                idToSavedKey.keys.toList().chunked(SQL_IN_BATCH_SIZE).forEach { idBatch ->
                    val idPlaceholders = idBatch.joinToString(",") { "?" }
                    val idArgs = idBatch.map { it.toString() }.toTypedArray()

                    userResolver
                        .query(
                            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                            arrayOf(
                                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                                ContactsContract.CommonDataKinds.Phone.NUMBER,
                                ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
                            ),
                            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} IN ($idPlaceholders)",
                            idArgs,
                            null,
                        )
                        ?.use { cursor ->
                            val cidIdx =
                                cursor.getColumnIndex(
                                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID
                                )
                            val numIdx =
                                cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                            val normIdx =
                                cursor.getColumnIndex(
                                    ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
                                )
                            while (cursor.moveToNext()) {
                                val cid = if (cidIdx >= 0) cursor.getLong(cidIdx) else continue
                                val key = idToSavedKey[cid] ?: continue
                                val set = livePhones.getOrPut(key) { mutableSetOf() }
                                if (numIdx >= 0) {
                                    cursor.getString(numIdx)?.trim()?.takeIf { it.isNotEmpty() }
                                        ?.let { set.add(it) }
                                }
                                if (normIdx >= 0) {
                                    cursor.getString(normIdx)?.trim()?.takeIf { it.isNotEmpty() }
                                        ?.let { set.add(it) }
                                }
                            }
                        }

                    userResolver
                        .query(
                            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                            arrayOf(
                                ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                                ContactsContract.CommonDataKinds.Email.ADDRESS,
                            ),
                            "${ContactsContract.CommonDataKinds.Email.CONTACT_ID} IN ($idPlaceholders)",
                            idArgs,
                            null,
                        )
                        ?.use { cursor ->
                            val cidIdx =
                                cursor.getColumnIndex(
                                    ContactsContract.CommonDataKinds.Email.CONTACT_ID
                                )
                            val addrIdx =
                                cursor.getColumnIndex(
                                    ContactsContract.CommonDataKinds.Email.ADDRESS
                                )
                            while (cursor.moveToNext()) {
                                val cid = if (cidIdx >= 0) cursor.getLong(cidIdx) else continue
                                val key = idToSavedKey[cid] ?: continue
                                if (addrIdx >= 0) {
                                    cursor.getString(addrIdx)?.trim()?.takeIf { it.isNotEmpty() }
                                        ?.let {
                                            liveEmails.getOrPut(key) { mutableSetOf() }.add(it)
                                        }
                                }
                            }
                        }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error refreshing essential contacts from ContactsContract", e)
            return records
        }

        return records.map { record ->
            val key = record.lookupKey
            val resolvedId = savedKeyToContactId[key]
            if (key.isEmpty() || resolvedId == null) {
                record
            } else {
                EssentialContactRecord(
                    lookupKey = key,
                    displayName = liveNames[key] ?: record.displayName,
                    phones = livePhones[key]?.takeIf { it.isNotEmpty() }?.toList() ?: record.phones,
                    emails = liveEmails[key]?.takeIf { it.isNotEmpty() }?.toList() ?: record.emails,
                    contactId = resolvedId,
                    resolvedLookupKey = resolvedLookupKeys[key],
                    altDisplayName = liveAltNames[key] ?: record.altDisplayName,
                )
            }
        }
    }

    private fun notifyListeners() {
        mainHandler.post { listeners.forEach { it.onEssentialPackagesChanged() } }
    }

    fun addOnEssentialPackagesChangedListener(listener: OnEssentialPackagesChangedListener) {
        listeners.add(listener)
    }

    fun removeOnEssentialPackagesChangedListener(listener: OnEssentialPackagesChangedListener) {
        listeners.remove(listener)
    }

    fun getCachedEvaluation(
        key: String,
        sbn: StatusBarNotification,
        ranking: NotificationListenerService.Ranking?,
    ): Boolean? {
        if (key.isEmpty()) return null
        val cached = sbnEvalCache[key] ?: return null
        if (cached.sbnIdentity == System.identityHashCode(sbn) &&
            cached.rankingIdentity == System.identityHashCode(ranking) &&
            cached.postTime == sbn.postTime
        ) {
            return cached.isEssential
        }
        return null
    }

    fun putCachedEvaluation(
        key: String,
        sbn: StatusBarNotification,
        ranking: NotificationListenerService.Ranking?,
        isEssential: Boolean,
    ) {
        if (key.isEmpty()) return
        sbnEvalCache[key] =
            CachedEval(
                sbnIdentity = System.identityHashCode(sbn),
                rankingIdentity = System.identityHashCode(ranking),
                postTime = sbn.postTime,
                isEssential = isEssential,
            )
    }

    fun invalidateCachedEvaluation(key: String?) {
        key?.let {
            sbnEvalCache.remove(it)
            isEssentialCache.remove(it)
        }
    }

    fun inheritEssentialNotificationIfNeeded(notification: EssentialNotification) {
        if (!isNeedInheritEssentialNotification(notification)) return
        if (notification.hasExplicitSenderMetadata()) return
        val key = notification.key ?: return
        val userMap = getUserMap(currentUserId)
        userMap[key]?.let { existing ->
            notification.isInheritEssential = isEssentialNotification(existing)
        }
    }

    fun isNeedInheritEssentialNotification(notification: EssentialNotification): Boolean {
        return notification.packageName in inheritPackages
    }

    fun shouldAddEssentialNotification(notification: EssentialNotification): Boolean {
        return isEssentialNotification(notification) && !notification.isBubbleNotification()
    }

    fun isEssentialNotification(notification: EssentialNotification): Boolean {
        if (!isEnabled) return false
        val isEssential = calculateIsEssential(notification)
        notification.key?.let { isEssentialCache[it] = isEssential }
        return isEssential
    }

    private fun calculateIsEssential(notification: EssentialNotification): Boolean {
        if (notification.isInheritEssential) {
            return notification.hasNotificationContent()
        }
        notification.packageName?.let { pkg ->
            if (pkg in essentialPackages) {
                return notification.hasNotificationContent()
            }
        }
        if (matchesEssentialContact(notification)) {
            return notification.hasNotificationContent()
        }
        return false
    }

    @VisibleForTesting
    fun matchesEssentialContact(
        notification: EssentialNotification,
        index: ContactMatchIndex = contactMatchIndex,
        allowGroupConversations: Boolean = includeGroupConversations,
    ): Boolean {
        if (index.isEmpty) return false
        if (notification.isGroupSummaryNotification) return false
        if (notification.isGroupConversation) {
            if (!allowGroupConversations) return false
            val uris =
                if (notification.latestSenderUris.isNotEmpty() ||
                    notification.latestSenderNames.isNotEmpty()
                ) {
                    notification.latestSenderUris
                } else {
                    notification.personUris
                }
            val names =
                if (notification.latestSenderUris.isNotEmpty() ||
                    notification.latestSenderNames.isNotEmpty()
                ) {
                    notification.latestSenderNames
                } else {
                    notification.senderInfos
                }
            if (uris.any { index.matchesUri(it) }) return true
            if (names.any { index.matchesSenderText(it) }) return true
            return false
        }

        if (notification.personUris.any { index.matchesUri(it) }) return true
        if (notification.senderInfos.any { index.matchesSenderText(it) }) return true
        return false
    }

    fun addEssentialNotificationKey(notification: EssentialNotification) {
        notification.key?.let { key -> getUserMap(currentUserId)[key] = notification }
    }

    fun removeEssentialNotificationKey(notification: EssentialNotification) {
        notification.key?.let { key ->
            getUserMap(currentUserId).remove(key)
            isEssentialCache.remove(key)
            sbnEvalCache.remove(key)
        }
    }

    fun removeEssentialNotificationByKey(key: String?) {
        key?.let {
            getUserMap(currentUserId).remove(it)
            isEssentialCache.remove(it)
            sbnEvalCache.remove(it)
        }
    }

    private fun getUserMap(userId: Int): ConcurrentHashMap<String, EssentialNotification> {
        val resolvedUserId = if (userId < 0) MAIN_USER_ID else userId
        return userNotificationMaps.getOrPut(resolvedUserId) { ConcurrentHashMap() }
    }

    fun clearCache() {
        isEssentialCache.clear()
        sbnEvalCache.clear()
        userNotificationMaps.clear()
    }

    fun setCurrentUserId(userId: Int) {
        if (currentUserId != userId) {
            currentUserId = userId
            loadSettings()
        }
    }

    fun getCurrentUserId(): Int = currentUserId

    fun setEnabled(enabled: Boolean) {
        isEnabled = enabled
        if (!enabled) clearCache()
    }

    fun isEssentialPackage(packageName: String?): Boolean {
        if (!isEnabled || packageName.isNullOrEmpty()) return false
        return packageName in essentialPackages
    }

    fun getEssentialPackages(): Set<String> = essentialPackages

    fun getEssentialContacts(): List<EssentialContactRecord> = savedContactRecords

    private inner class SettingsObserver : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            when (uri) {
                Settings.Secure.getUriFor(KEY_ESSENTIAL_PACKAGES) -> loadEssentialPackages()
                Settings.Secure.getUriFor(KEY_ESSENTIAL_CONTACTS) -> loadEssentialContacts()
                Settings.Secure.getUriFor(KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS) ->
                    loadIncludeGroupConversations()
                else -> loadSettings()
            }
        }
    }

    private inner class ContactsObserver : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            if (savedContactRecords.any { it.lookupKey.isNotEmpty() }) {
                scheduleContactsRefresh()
            }
        }
    }
}
