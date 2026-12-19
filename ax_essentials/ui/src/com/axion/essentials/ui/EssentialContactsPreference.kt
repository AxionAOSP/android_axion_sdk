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
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package com.axion.essentials.ui

import android.content.ContentResolver
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.android.axion.compose.preferences.AppListPreference
import com.android.axion.compose.preferences.ExpressiveShapes
import com.android.axion.compose.preferences.LocalPreferencePosition
import com.android.axion.compose.preferences.PreferenceGroup
import com.android.axion.compose.preferences.PreferencePosition
import com.android.axion.compose.preferences.PreferenceTokens
import com.android.axion.compose.preferences.SecureSettingSwitch
import com.android.axion.compose.preferences.SettingsType
import com.android.axion.compose.preferences.preferenceShape
import com.android.axion.compose.preferences.rememberSettingString
import com.android.axion.compose.preferences.rememberSettingsFlow
import com.axion.essentials.EssentialContactCodec
import com.axion.essentials.EssentialKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun EssentialNotificationsGroup(
    onNavigateToAppPicker: (selectedApps: Set<String>) -> Unit,
    onNavigateToContactPicker: () -> Unit,
) {
    val savedContactsRaw by
        rememberSettingString(EssentialKeys.KEY_ESSENTIAL_CONTACTS, SettingsType.SECURE)
    val hasEssentialContacts =
        remember(savedContactsRaw) {
            EssentialContactCodec.parseContacts(savedContactsRaw).isNotEmpty()
        }

    PreferenceGroup(title = stringResource(R.string.essential_notifications)) {
        item { EssentialAppsPreference(onNavigateToAppPicker = onNavigateToAppPicker) }
        item { EssentialContactsPreference(onNavigateToContactPicker = onNavigateToContactPicker) }
        item {
            SecureSettingSwitch(
                settingKey = EssentialKeys.KEY_ESSENTIAL_CONTACTS_INCLUDE_GROUPS,
                title = stringResource(R.string.essential_contacts_include_groups),
                summary = stringResource(R.string.essential_contacts_include_groups_summary),
                icon = Icons.Default.Groups,
                defaultValue = false,
                enabled = hasEssentialContacts,
            )
        }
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun EssentialContactsPreference(
    modifier: Modifier = Modifier,
    onNavigateToContactPicker: () -> Unit,
    position: PreferencePosition = LocalPreferencePosition.current,
) {
    val context = LocalContext.current
    val shape = preferenceShape(position)
    val flow = rememberSettingsFlow(SettingsType.SECURE)
    val savedString by
        rememberSettingString(EssentialKeys.KEY_ESSENTIAL_CONTACTS, SettingsType.SECURE)
    val selectedContacts =
        remember(savedString) {
            EssentialContactCodec.parseContacts(savedString).sortedBy { it.displayName.lowercase() }
        }
    var contactPhotos by remember { mutableStateOf<Map<String, ImageBitmap?>>(emptyMap()) }
    var liveContactNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    LaunchedEffect(selectedContacts) {
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val loadedPhotos = mutableMapOf<String, ImageBitmap?>()
            val loadedNames = mutableMapOf<String, String>()
            val keys = selectedContacts.mapNotNull { it.lookupKey.takeIf { k -> k.isNotEmpty() } }
            if (keys.isNotEmpty()) {
                try {
                    val projection =
                        arrayOf(
                            ContactsContract.Contacts.LOOKUP_KEY,
                            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                        )
                    keys.chunked(500).forEach { batch ->
                        val placeholders = batch.joinToString(",") { "?" }
                        resolver
                            .query(
                                ContactsContract.Contacts.CONTENT_URI,
                                projection,
                                "${ContactsContract.Contacts.LOOKUP_KEY} IN ($placeholders)",
                                batch.toTypedArray(),
                                null,
                            )
                            ?.use { cursor ->
                                val keyIdx =
                                    cursor.getColumnIndex(ContactsContract.Contacts.LOOKUP_KEY)
                                val nameIdx =
                                    cursor.getColumnIndex(
                                        ContactsContract.Contacts.DISPLAY_NAME_PRIMARY
                                    )
                                val photoIdx =
                                    cursor.getColumnIndex(
                                        ContactsContract.Contacts.PHOTO_THUMBNAIL_URI
                                    )
                                while (cursor.moveToNext()) {
                                    val key =
                                        if (keyIdx >= 0) cursor.getString(keyIdx) else continue
                                    if (key.isNullOrEmpty()) continue
                                    val liveName =
                                        if (nameIdx >= 0) {
                                            EssentialContactCodec.sanitizeText(
                                                cursor.getString(nameIdx)
                                            )
                                        } else ""
                                    if (liveName.isNotEmpty()) {
                                        loadedNames[key] = liveName
                                    }
                                    val photoUriStr =
                                        if (photoIdx >= 0) cursor.getString(photoIdx) else null
                                    if (!photoUriStr.isNullOrEmpty()) {
                                        loadedPhotos[key] = decodeContactPhoto(resolver, photoUriStr)
                                    }
                                }
                            }
                    }
                } catch (_: Exception) {}
            }
            contactPhotos = loadedPhotos
            liveContactNames = loadedNames
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceBright)
                .padding(
                    horizontal = PreferenceTokens.PaddingHorizontal,
                    vertical = PreferenceTokens.PaddingVertical,
                )
    ) {
        Text(
            text = stringResource(R.string.essential_contacts),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )

        Text(
            text = stringResource(R.string.essential_contacts_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(modifier = Modifier.height(16.dp))

        AnimatedVisibility(
            visible = selectedContacts.isNotEmpty(),
            enter = fadeIn() + scaleIn(initialScale = 0.9f),
            exit = fadeOut() + scaleOut(targetScale = 0.9f),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                selectedContacts.forEach { contact ->
                    val resolvedName = liveContactNames[contact.lookupKey] ?: contact.displayName
                    val chipLabel =
                        resolvedName.ifEmpty {
                            contact.phones.firstOrNull()
                                ?: contact.emails.firstOrNull()
                                ?: contact.lookupKey
                        }
                    val photo = contactPhotos[contact.lookupKey]
                    InputChip(
                        selected = true,
                        onClick = {
                            val updated =
                                selectedContacts.filterNot {
                                    if (contact.lookupKey.isNotEmpty()) {
                                        it.lookupKey == contact.lookupKey
                                    } else {
                                        it == contact
                                    }
                                }
                            flow.putString(
                                EssentialKeys.KEY_ESSENTIAL_CONTACTS,
                                EssentialContactCodec.serializeContacts(updated),
                            )
                        },
                        label = { Text(chipLabel) },
                        leadingIcon = {
                            if (photo != null) {
                                Image(
                                    bitmap = photo,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(20.dp).clip(CircleShape),
                                )
                            } else {
                                Box(
                                    modifier =
                                        Modifier.size(20.dp)
                                            .clip(CircleShape)
                                            .background(
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                            ),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val initial = chipLabel.firstOrNull()?.uppercaseChar()
                                    if (initial != null && initial.isLetterOrDigit()) {
                                        Text(
                                            text = initial.toString(),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.Person,
                                            contentDescription = null,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                        },
                        trailingIcon = {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Remove",
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        colors =
                            InputChipDefaults.inputChipColors(
                                selectedContainerColor =
                                    MaterialTheme.colorScheme.secondaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                selectedLeadingIconColor =
                                    MaterialTheme.colorScheme.onSecondaryContainer,
                                selectedTrailingIconColor =
                                    MaterialTheme.colorScheme.onSecondaryContainer,
                            ),
                        border =
                            InputChipDefaults.inputChipBorder(
                                enabled = true,
                                selected = true,
                                borderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
                                selectedBorderColor = MaterialTheme.colorScheme.secondaryContainer,
                            ),
                    )
                }
            }
        }

        if (selectedContacts.isEmpty()) {
            Text(
                text = stringResource(R.string.no_contacts_selected),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        ContactListAddButton(
            text = stringResource(R.string.add_contacts),
            onClick = onNavigateToContactPicker,
        )
    }
}

internal fun decodeContactPhoto(resolver: ContentResolver, photoUriStr: String): ImageBitmap? {
    return try {
        resolver.openInputStream(Uri.parse(photoUriStr))?.use { stream ->
            BitmapFactory.decodeStream(stream)?.asImageBitmap()
        }
    } catch (_: Exception) {
        null
    }
}

@Composable
private fun ContactListAddButton(text: String, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (isPressed) 0.95f else 1f,
            animationSpec =
                spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
            label = "scale",
        )

    Row(
        modifier =
            Modifier.scale(scale)
                .clip(ExpressiveShapes.large)
                .background(MaterialTheme.colorScheme.primary)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Default.Add,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onPrimary,
            modifier = Modifier.size(20.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelLargeEmphasized,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}
