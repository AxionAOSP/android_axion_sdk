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
import org.json.JSONArray
import org.json.JSONObject

object EssentialKeys {
    const val KEY_ESSENTIAL_PACKAGES = "essential_app_list"
    const val KEY_ESSENTIAL_CONTACTS = "essential_contact_list"
    const val KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS = "essential_contacts_include_groups"
}

data class EssentialContact(
    val lookupKey: String,
    val displayName: String,
    val phones: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
)

object EssentialContactCodec {

    @JvmStatic
    fun sanitizeText(input: CharSequence?): String {
        if (input == null) return ""
        val raw = input.toString()
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            val type = Character.getType(cp)
            if (type == Character.FORMAT.toInt() ||
                (type == Character.CONTROL.toInt() && cp != '\n'.code)
            ) {
                continue
            }
            if (Character.isWhitespace(cp) || cp == 0x00A0 || cp == 0x202F) {
                if (!lastWasSpace) {
                    sb.append(' ')
                    lastWasSpace = true
                }
            } else {
                sb.appendCodePoint(cp)
                lastWasSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    @JvmStatic
    fun digitsOnly(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            if (ch.isDigit()) sb.append(ch)
        }
        return sb.toString()
    }

    @JvmStatic
    fun parseContacts(rawJson: String?): List<EssentialContact> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val result = mutableListOf<EssentialContact>()
        try {
            val array = JSONArray(rawJson)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val lookupKey = sanitizeText(obj.optString("k", ""))
                val name = sanitizeText(obj.optString("n", ""))
                val phones = mutableListOf<String>()
                obj.optJSONArray("p")?.let { arr ->
                    for (j in 0 until arr.length()) {
                        sanitizeText(arr.optString(j, ""))
                            .takeIf { it.isNotEmpty() }
                            ?.let { phones.add(it) }
                    }
                }
                val emails = mutableListOf<String>()
                obj.optJSONArray("e")?.let { arr ->
                    for (j in 0 until arr.length()) {
                        sanitizeText(arr.optString(j, ""))
                            .takeIf { it.isNotEmpty() }
                            ?.let { emails.add(it) }
                    }
                }
                if (lookupKey.isNotEmpty() ||
                    name.isNotEmpty() ||
                    phones.isNotEmpty() ||
                    emails.isNotEmpty()
                ) {
                    result.add(EssentialContact(lookupKey, name, phones, emails))
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    @JvmStatic
    fun serializeContacts(contacts: List<EssentialContact>): String {
        if (contacts.isEmpty()) return ""
        val array = JSONArray()
        contacts.forEach { contact ->
            val obj = JSONObject()
            if (contact.lookupKey.isNotEmpty()) obj.put("k", contact.lookupKey)
            if (contact.displayName.isNotEmpty()) obj.put("n", contact.displayName)
            if (contact.phones.isNotEmpty()) {
                val phonesArr = JSONArray()
                contact.phones.distinct().forEach { phonesArr.put(it) }
                obj.put("p", phonesArr)
            }
            if (contact.emails.isNotEmpty()) {
                val emailsArr = JSONArray()
                contact.emails.distinct().forEach { emailsArr.put(it) }
                obj.put("e", emailsArr)
            }
            array.put(obj)
        }
        return array.toString()
    }

    @JvmStatic
    fun getContacts(contentResolver: ContentResolver): List<EssentialContact> {
        val saved = Settings.Secure.getString(contentResolver, EssentialKeys.KEY_ESSENTIAL_CONTACTS)
        return parseContacts(saved)
    }

    @JvmStatic
    fun saveContacts(contentResolver: ContentResolver, contacts: List<EssentialContact>) {
        Settings.Secure.putString(
            contentResolver,
            EssentialKeys.KEY_ESSENTIAL_CONTACTS,
            serializeContacts(contacts),
        )
    }

    @JvmStatic
    fun getApps(contentResolver: ContentResolver): Set<String> {
        val saved =
            Settings.Secure.getString(contentResolver, EssentialKeys.KEY_ESSENTIAL_PACKAGES) ?: ""
        return if (saved.isEmpty()) emptySet()
        else saved.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    @JvmStatic
    fun saveApps(contentResolver: ContentResolver, packages: Set<String>) {
        Settings.Secure.putString(
            contentResolver,
            EssentialKeys.KEY_ESSENTIAL_PACKAGES,
            packages.joinToString(","),
        )
    }
}
