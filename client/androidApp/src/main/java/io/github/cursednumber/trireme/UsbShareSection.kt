// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.github.cursednumber.trireme.stream.StreamHub
import io.github.cursednumber.trireme.ui.triremeFocus
import kotlinx.coroutines.delay

/**
 * USB sharing: the one USB/IP on/off switch plus the list of attached devices to
 * Share or Ignore. Lives in the Controllers & USB pane, and is also the body of
 * [UsbExportActivity] (the screen Android opens when a new device is plugged in),
 * so both read and write the same [UsbStore] and there is only one switch.
 *
 * A plain [Column], not a lazy list: the device list is short, and the caller may
 * already be inside a scrolling list.
 */
@Composable
fun UsbShareSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val engine = remember { UsbExportEngine.get(context) }
    val store = remember { UsbStore(context) }
    val pharos = remember { store.pharos() }
    var usbIp by remember { mutableStateOf(store.usbIpEnabled()) }

    // Keep the list fresh on plug/unplug while this section is visible, even when
    // the forwarding service isn't running (nothing shared yet).
    LaunchedEffect(Unit) {
        while (true) {
            engine.refreshRows()
            delay(2000)
        }
    }
    val rows by engine.rows
    val combo by StreamHub.menuCombo.collectAsState()

    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Off by default: with it off nothing is forwarded and no plug-in prompts fire.
        MasterSwitchRow(
            label = "Share USB devices with the host",
            enabled = usbIp,
            onClick = {
                usbIp = !usbIp
                store.setUsbIpEnabled(usbIp)
                if (usbIp) {
                    UsbExportService.ensureRunning(context)
                    engine.refreshRows()
                    engine.requestMissingPermissions()
                } else {
                    UsbExportService.stop(context)
                }
            },
        )
        val hint = when {
            !usbIp -> "Off: devices plugged into this TV or phone stay here. Turn it on to " +
                "pass controllers or Bluetooth dongles straight through to the host (USB/IP)."
            // The target is derived from the paired host; sharing with none would
            // silently go nowhere.
            pharos.isBlank() -> "No paired host yet. Pair one on the Hosts screen first."
            else -> "Share a device with ${pharos.replace(",", " or ")}, or Ignore it so " +
                "Trireme never takes it (e.g. your TV remote). Shared controllers still work " +
                "in this menu: ${combo.label} opens and closes it (Settings, Menu buttons)."
        }
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (usbIp && pharos.isNotBlank()) {
            if (rows.isEmpty()) {
                Text(
                    "No USB devices plugged in.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            for (row in rows) {
                DeviceItem(
                    row,
                    onToggle = {
                        if (engine.toggle(row)) {
                            UsbExportService.ensureRunning(context)
                            // Ask for USB access now, from a visible screen, so the
                            // dialog offers "use by default".
                            engine.requestMissingPermissions()
                        } else {
                            UsbExportService.stop(context)
                        }
                    },
                    onIgnore = {
                        // Ignoring also stops sharing it (reclaims e.g. the TV remote).
                        engine.setIgnored(row, !row.blocked)
                        if (!engine.anyEnabled()) UsbExportService.stop(context)
                    },
                )
            }
        }
    }
}

/**
 * A focusable on/off row: the whole row is the single D-pad target (no nested
 * focusables; see lesson-compose-tv-focus). OK toggles it.
 */
@Composable
internal fun MasterSwitchRow(label: String, enabled: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .triremeFocus(focused)
            .semantics {
                role = Role.Switch
                stateDescription = if (enabled) "On" else "Off"
            }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (enabled) "On" else "Off",
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * One device row: name + status, then two explicit focusable buttons, Ignore and
 * Share (no hidden long-press, which a TV remote can't fire reliably). An ignored
 * device shows only "Allow", since sharing is forced off.
 */
@Composable
private fun DeviceItem(row: DeviceRow, onToggle: () -> Unit, onIgnore: () -> Unit) {
    val status = when {
        row.blocked -> "ignored"
        row.exporting -> "sharing"
        row.online -> "plugged in"
        else -> "not plugged in"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .alpha(if (row.online || row.blocked) 1f else 0.6f)
            .padding(start = 12.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(row.name, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(
                "${hex(row.vid)}:${hex(row.pid)} · $status",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ActionPill(
            label = if (row.blocked) "Allow" else "Ignore",
            emphasized = row.blocked,
            emphasisColor = MaterialTheme.colorScheme.error,
            onClick = onIgnore,
        )
        if (!row.blocked) {
            Spacer(Modifier.width(8.dp))
            ActionPill(
                label = if (row.enabled) "Stop" else "Share",
                emphasized = row.enabled,
                emphasisColor = MaterialTheme.colorScheme.primary,
                enabled = row.online,
                onClick = onToggle,
            )
        }
    }
}

/** A focusable pill button: its own D-pad target (gold ring via [triremeFocus]). */
@Composable
internal fun ActionPill(
    label: String,
    emphasized: Boolean,
    emphasisColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        emphasized -> emphasisColor
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        Modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (emphasized) emphasisColor.copy(alpha = 0.15f)
                else MaterialTheme.colorScheme.surfaceContainerHighest,
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(enabled = enabled, onClick = onClick)
            .triremeFocus(focused)
            .semantics { role = Role.Button }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = fg)
    }
}
