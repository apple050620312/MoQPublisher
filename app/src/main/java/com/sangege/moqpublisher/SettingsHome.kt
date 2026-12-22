package com.sangege.moqpublisher

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class SettingsGroup(@param:StringRes val title: Int) {
    STREAM(R.string.settings_group_stream),
    CONTENT(R.string.settings_group_content),
    APP(R.string.settings_group_app)
}

/** Settings pages in display order. A null [summary] means the row shows the current value instead. */
internal enum class SettingsSection(
    val group: SettingsGroup, @param:StringRes val title: Int, val icon: ImageVector,
    @param:StringRes val summary: Int? = null, val lockedWhileLive: Boolean = false
) {
    CONNECTION(SettingsGroup.STREAM, R.string.settings_connection, Icons.Default.CloudQueue, lockedWhileLive = true),
    VIDEO(SettingsGroup.STREAM, R.string.settings_video, Icons.Default.HighQuality, lockedWhileLive = true),
    CAMERA(SettingsGroup.STREAM, R.string.settings_camera, Icons.Default.Videocam),
    AUDIO(SettingsGroup.STREAM, R.string.audio_settings, Icons.Default.Mic, lockedWhileLive = true),
    RECORDING(SettingsGroup.CONTENT, R.string.recording_settings, Icons.Default.FiberManualRecord, lockedWhileLive = true),
    OVERLAY(SettingsGroup.CONTENT, R.string.overlay_settings, Icons.Default.Layers, R.string.settings_overlay_summary),
    CHAT(SettingsGroup.CONTENT, R.string.chat_title, Icons.AutoMirrored.Filled.Chat, R.string.settings_chat_summary),
    BEHAVIOR(SettingsGroup.APP, R.string.settings_behavior, Icons.Default.NotificationsNone, R.string.settings_behavior_summary),
    REMOTE(SettingsGroup.APP, R.string.remote_settings, Icons.Default.Computer, R.string.settings_remote_summary),
    APPEARANCE(SettingsGroup.APP, R.string.appearance, Icons.Default.Palette, R.string.settings_appearance_summary),
    ABOUT(SettingsGroup.APP, R.string.settings_about, Icons.Default.Info)
}

/** The settings list. Without a [summary] it is the compact side list, which marks the [selected] page. */
@Composable
internal fun SettingsHome(
    summary: (@Composable (SettingsSection) -> String)? = null, selected: SettingsSection? = null, onOpen: (SettingsSection) -> Unit
) {
    for (group in SettingsGroup.entries) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(group.title), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 16.dp).semantics { heading() })
        Card(shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceColorAtElevation(1.dp))) {
            for (section in SettingsSection.entries) if (section.group == group) ListItem(
                headlineContent = { Text(stringResource(section.title)) },
                supportingContent = summary?.let { { Text(it(section), maxLines = 3, overflow = TextOverflow.Ellipsis) } },
                leadingContent = { Icon(section.icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                trailingContent = if (summary == null) null else {
                    { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) }
                },
                colors = ListItemDefaults.colors(
                    containerColor = if (section == selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent),
                modifier = if (summary == null) Modifier.selectable(section == selected, role = Role.Tab) { onOpen(section) }
                    else Modifier.clickable(role = Role.Button) { onOpen(section) }
            )
        }
    }
}
