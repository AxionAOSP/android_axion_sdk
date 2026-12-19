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

import android.Manifest
import android.content.ContentResolver
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.android.axion.compose.preferences.ExpressiveShapes
import com.android.axion.compose.scaffold.AxionScaffold
import com.axion.essentials.EssentialContact
import com.axion.essentials.EssentialContactCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class DeviceContact(
    val lookupKey: String,
    val displayName: String,
    val subtitle: String,
    val phones: List<String>,
    val phoneDigits: List<String>,
    val emails: List<String>,
    val photoThumbUri: String?,
) {
    fun toEssentialContact(): EssentialContact =
        EssentialContact(
            lookupKey = lookupKey,
            displayName = displayName,
            phones = phones,
            emails = emails,
        )
}

@Composable
fun EssentialContactPickerScreen(onBackClick: () -> Unit) {
    val context = LocalContext.current
    val initialContacts = remember { EssentialContactCodec.getContacts(context.contentResolver) }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasPermission = granted
        }

    var searchQuery by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(true) }
    var contacts by remember { mutableStateOf<List<DeviceContact>>(emptyList()) }
    var selectedKeys by remember {
        mutableStateOf(
            initialContacts.map { contactSelectionKey(it.lookupKey, it.displayName) }.toSet()
        )
    }

    LaunchedEffect(hasPermission) {
        if (!hasPermission) {
            isLoading = false
            permissionLauncher.launch(Manifest.permission.READ_CONTACTS)
            return@LaunchedEffect
        }
        isLoading = true
        contacts =
            withContext(Dispatchers.IO) {
                loadDeviceContacts(context.contentResolver, initialContacts)
            }
        isLoading = false
    }

    val filteredContacts =
        remember(contacts, searchQuery) {
            val query = searchQuery.trim()
            if (query.isEmpty()) {
                contacts
            } else {
                val queryDigits = EssentialContactCodec.digitsOnly(query)
                contacts.filter { contact ->
                    contact.displayName.contains(query, ignoreCase = true) ||
                        contact.phones.any { it.contains(query, ignoreCase = true) } ||
                        (queryDigits.length >= 2 &&
                            contact.phoneDigits.any { it.contains(queryDigits) }) ||
                        contact.emails.any { it.contains(query, ignoreCase = true) }
                }
            }
        }

    AxionScaffold(
        title = stringResource(R.string.select_essential_contacts),
        onBackClick = onBackClick,
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when {
                !hasPermission -> {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = stringResource(R.string.contacts_permission_required),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            onClick = {
                                permissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                            }
                        ) {
                            Text(stringResource(R.string.grant_permission))
                        }
                    }
                }
                isLoading -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator()
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.loading_contacts),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                else -> {
                    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text(stringResource(R.string.search_contacts)) },
                            leadingIcon = {
                                Icon(imageVector = Icons.Default.Search, contentDescription = null)
                            },
                            shape = ExpressiveShapes.large,
                            colors =
                                OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                                    unfocusedBorderColor =
                                        MaterialTheme.colorScheme.outline.copy(alpha = 0.5f),
                                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                                ),
                            singleLine = true,
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            text = stringResource(R.string.essential_selected_count, selectedKeys.size),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
                        )

                        if (filteredContacts.isEmpty()) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = stringResource(R.string.no_contacts_found),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                items(
                                    items = filteredContacts,
                                    key = { contactSelectionKey(it.lookupKey, it.displayName) },
                                ) { contact ->
                                    val key =
                                        contactSelectionKey(contact.lookupKey, contact.displayName)
                                    val isSelected = key in selectedKeys
                                    ContactListItem(
                                        contact = contact,
                                        isSelected = isSelected,
                                        onClick = {
                                            selectedKeys =
                                                if (isSelected) selectedKeys - key
                                                else selectedKeys + key
                                        },
                                    )
                                }

                                item { Spacer(modifier = Modifier.height(80.dp)) }
                            }
                        }
                    }

                    FloatingActionButton(
                        onClick = {
                            val selected =
                                contacts
                                    .filter {
                                        contactSelectionKey(it.lookupKey, it.displayName) in
                                            selectedKeys
                                    }
                                    .map { it.toEssentialContact() }
                            EssentialContactCodec.saveContacts(context.contentResolver, selected)
                            onBackClick()
                        },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        shape = ExpressiveShapes.large,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = stringResource(R.string.essential_save),
                        )
                    }
                }
            }
        }
    }
}

private fun contactSelectionKey(lookupKey: String, displayName: String): String =
    lookupKey.ifEmpty { "name:${displayName.lowercase()}" }

private fun loadDeviceContacts(
    resolver: ContentResolver,
    previouslySelected: List<EssentialContact>,
): List<DeviceContact> {
    val displayPhonesById = mutableMapOf<Long, MutableList<String>>()
    val allPhonesById = mutableMapOf<Long, LinkedHashSet<String>>()
    val emailsById = mutableMapOf<Long, LinkedHashSet<String>>()

    try {
        resolver
            .query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
                ),
                null,
                null,
                null,
            )
            ?.use { cursor ->
                val cidIdx =
                    cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val normIdx =
                    cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER)
                while (cursor.moveToNext()) {
                    val cid = if (cidIdx >= 0) cursor.getLong(cidIdx) else continue
                    val num =
                        if (numIdx >= 0) EssentialContactCodec.sanitizeText(cursor.getString(numIdx))
                        else ""
                    val norm =
                        if (normIdx >= 0) {
                            EssentialContactCodec.sanitizeText(cursor.getString(normIdx))
                        } else ""
                    if (num.isNotEmpty()) {
                        displayPhonesById.getOrPut(cid) { mutableListOf() }.add(num)
                        allPhonesById.getOrPut(cid) { LinkedHashSet() }.add(num)
                    }
                    if (norm.isNotEmpty()) {
                        allPhonesById.getOrPut(cid) { LinkedHashSet() }.add(norm)
                    }
                }
            }
    } catch (_: Exception) {}

    try {
        resolver
            .query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                    ContactsContract.CommonDataKinds.Email.ADDRESS,
                ),
                null,
                null,
                null,
            )
            ?.use { cursor ->
                val cidIdx =
                    cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.CONTACT_ID)
                val addrIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (cursor.moveToNext()) {
                    val cid = if (cidIdx >= 0) cursor.getLong(cidIdx) else continue
                    val addr =
                        if (addrIdx >= 0) {
                            EssentialContactCodec.sanitizeText(cursor.getString(addrIdx))
                        } else ""
                    if (addr.isNotEmpty()) {
                        emailsById.getOrPut(cid) { LinkedHashSet() }.add(addr)
                    }
                }
            }
    } catch (_: Exception) {}

    val seenKeys = mutableSetOf<String>()
    val result = mutableListOf<DeviceContact>()

    try {
        resolver
            .query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(
                    ContactsContract.Contacts._ID,
                    ContactsContract.Contacts.LOOKUP_KEY,
                    ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                    ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                ),
                null,
                null,
                "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
            )
            ?.use { cursor ->
                val idIdx = cursor.getColumnIndex(ContactsContract.Contacts._ID)
                val keyIdx = cursor.getColumnIndex(ContactsContract.Contacts.LOOKUP_KEY)
                val nameIdx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                val photoIdx = cursor.getColumnIndex(ContactsContract.Contacts.PHOTO_THUMBNAIL_URI)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val lookupKey =
                        if (keyIdx >= 0) cursor.getString(keyIdx)?.trim().orEmpty() else ""
                    val rawName =
                        if (nameIdx >= 0) {
                            EssentialContactCodec.sanitizeText(cursor.getString(nameIdx))
                        } else ""
                    val photoUri = if (photoIdx >= 0) cursor.getString(photoIdx) else null
                    val phones = allPhonesById[id]?.toList().orEmpty()
                    val emails = emailsById[id]?.toList().orEmpty()
                    val displayName =
                        rawName.ifEmpty {
                            displayPhonesById[id]?.firstOrNull()
                                ?: emails.firstOrNull()
                                ?: continue
                        }
                    val selKey = contactSelectionKey(lookupKey, displayName)
                    if (!seenKeys.add(selKey)) continue
                    val subtitle =
                        displayPhonesById[id]?.firstOrNull() ?: emails.firstOrNull() ?: ""
                    result.add(
                        DeviceContact(
                            lookupKey = lookupKey,
                            displayName = displayName,
                            subtitle = subtitle,
                            phones = phones,
                            phoneDigits =
                                phones
                                    .map(EssentialContactCodec::digitsOnly)
                                    .filter { it.isNotEmpty() }
                                    .distinct(),
                            emails = emails,
                            photoThumbUri = photoUri,
                        )
                    )
                }
            }
    } catch (_: Exception) {}

    val initialSelectedKeys =
        previouslySelected.map { contactSelectionKey(it.lookupKey, it.displayName) }.toSet()

    previouslySelected.forEach { saved ->
        val selKey = contactSelectionKey(saved.lookupKey, saved.displayName)
        if (seenKeys.add(selKey)) {
            result.add(
                DeviceContact(
                    lookupKey = saved.lookupKey,
                    displayName =
                        saved.displayName.ifEmpty {
                            saved.phones.firstOrNull()
                                ?: saved.emails.firstOrNull()
                                ?: saved.lookupKey
                        },
                    subtitle = saved.phones.firstOrNull() ?: saved.emails.firstOrNull() ?: "",
                    phones = saved.phones,
                    phoneDigits =
                        saved.phones
                            .map(EssentialContactCodec::digitsOnly)
                            .filter { it.isNotEmpty() }
                            .distinct(),
                    emails = saved.emails,
                    photoThumbUri = null,
                )
            )
        }
    }

    return result.sortedWith(
        compareByDescending<DeviceContact> {
                contactSelectionKey(it.lookupKey, it.displayName) in initialSelectedKeys
            }
            .thenBy { it.displayName.lowercase() }
    )
}

@Composable
private fun ContactListItem(
    contact: DeviceContact,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (isPressed) 0.98f else 1f,
            animationSpec =
                spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            label = "scale",
        )

    val backgroundColor by
        animateColorAsState(
            targetValue =
                if (isSelected) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surface
                },
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "bgColor",
        )

    var photo by remember(contact.photoThumbUri) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(contact.photoThumbUri) {
        val uri = contact.photoThumbUri
        photo =
            if (uri != null) {
                withContext(Dispatchers.IO) { decodeContactPhoto(context.contentResolver, uri) }
            } else {
                null
            }
    }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .scale(scale)
                .clip(ExpressiveShapes.large)
                .background(backgroundColor)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (photo != null) {
            Image(
                bitmap = photo!!,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.size(44.dp).clip(CircleShape),
            )
        } else {
            Box(
                modifier =
                    Modifier.size(44.dp)
                        .clip(CircleShape)
                        .background(
                            if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                            else MaterialTheme.colorScheme.secondaryContainer
                        ),
                contentAlignment = Alignment.Center,
            ) {
                val initial = contact.displayName.firstOrNull()?.uppercaseChar()
                if (initial != null && initial.isLetterOrDigit()) {
                    Text(
                        text = initial.toString(),
                        style = MaterialTheme.typography.titleMedium,
                        color =
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Person,
                        contentDescription = null,
                        tint =
                            if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(16.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.displayName,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color =
                    if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurface,
            )
            if (contact.subtitle.isNotEmpty() && contact.subtitle != contact.displayName) {
                Text(
                    text = contact.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color =
                        if (isSelected) {
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                        } else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (isSelected) {
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier =
                    Modifier.size(28.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
