// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.cursednumber.trireme.ui.TriremeTheme

/**
 * Trireme USB export: pick which local USB devices to share with Pharos. The
 * actual forwarding runs in [UsbExportService] (a foreground service) so it
 * survives leaving this screen — and keeps going while a game is streaming. This
 * activity is a thin UI over [UsbExportEngine]: it lists devices and toggles them;
 * enabling one starts the service, disabling the last one stops it.
 */
class UsbExportActivity : ComponentActivity() {
    private lateinit var engine: UsbExportEngine
    private val usbMenu by lazy { MenuInputDriver(this) { bounceToStream() } }
    // True when the system opened us on a fresh USB attach. That delivery already
    // granted permission for the device, so the first onResume must NOT also fire
    // a redundant "Allow access?" prompt.
    private var launchedViaAttach = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchedViaAttach = intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
        engine = UsbExportEngine.get(this)
        val store = UsbStore(this)

        // On a fresh plug-in (attach), skip this screen entirely when there is
        // nothing for the user to decide — bounce straight to the stream shell.
        // The live session resumes (StreamHub is a process singleton), or the
        // Hosts menu shows if nothing is connected. We only show the export screen
        // for a *new* device that the user might want to Share or Ignore.
        if (launchedViaAttach && skipScreenOnAttach(store)) {
            // Already enrolled (the attach itself just granted the session): make
            // sure forwarding is running before we leave. No-op when master off.
            UsbExportService.ensureRunning(this)
            bounceToStream()
            finish()
            return
        }

        setContent {
            TriremeTheme {
                ExportScreen(
                    // Give the user a way back to the main Trireme shell: this screen
                    // is reached standalone (USB attach), so without it the only exit
                    // is leaving the app. Reuses the running MainActivity.
                    onOpenTrireme = { bounceToStream() },
                )
            }
        }
    }

    /**
     * Decide whether a fresh attach has nothing to ask the user, so we can skip
     * the export screen and go straight to the stream:
     *  - master USB/IP off → not forwarding anything, just open the app;
     *  - the attached device is ignored → silently reclaimed, never offered;
     *  - the attached device is already enrolled → resume forwarding + stream.
     * A *new* (unknown / not-yet-enrolled, not-ignored) device returns false so the
     * screen is shown. Missing device extra → false (show the screen, fail safe).
     */
    private fun skipScreenOnAttach(store: UsbStore): Boolean {
        if (!store.usbIpEnabled()) return true // master off — nothing to offer here
        val dev = attachedDevice() ?: return false
        val entry = store.entries()[key(dev.vendorId, dev.productId)] ?: return false
        return entry.blocked || entry.enabled
    }

    private fun attachedDevice(): UsbDevice? {
        val i = intent ?: return null
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    /** Bring the stream shell to the front (resumes the live session via StreamHub,
     *  or shows Hosts if idle). REORDER_TO_FRONT reuses the running MainActivity
     *  without recreating it; if it isn't running yet, a normal start happens. */
    private fun bounceToStream() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
        )
    }

    override fun onResume() {
        super.onResume()
        engine.refreshRows()
        UsbExportService.ensureRunning(this) // resume forwarding any enrolled devices
        // Prompt for any already-enabled device that's plugged in but not yet
        // granted — unless we were just opened by an attach, which already granted.
        if (!launchedViaAttach) engine.requestMissingPermissions()
        launchedViaAttach = false
        usbMenu.attach(capturing = true)
    }

    override fun onPause() {
        usbMenu.detach()
        super.onPause()
    }
}

/** Header with a way back to the shell, over the shared [UsbShareSection]. */
@Composable
private fun ExportScreen(onOpenTrireme: () -> Unit) {
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            // The whole pill is its own D-pad target (see lesson-compose-tv-focus).
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Trireme: USB devices",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(12.dp))
                ActionPill(
                    label = "Open Trireme",
                    emphasized = true,
                    emphasisColor = MaterialTheme.colorScheme.primary,
                    onClick = onOpenTrireme,
                )
            }
            Spacer(Modifier.height(12.dp))
            UsbShareSection()
        }
    }
}
