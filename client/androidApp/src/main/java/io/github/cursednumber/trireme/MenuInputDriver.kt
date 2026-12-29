// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.view.inspector.WindowInspector
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import io.github.cursednumber.trireme.stream.StreamHub

/**
 * Lets shared USB devices drive one Trireme screen: plays the [MenuEvent]s from
 * [router] as key presses into whichever of the app's windows has focus (the screen
 * itself or a dialog over it). Main thread only.
 *
 * The on-screen keyboard is another app's window, out of reach here: text needs
 * the remote or a real keyboard.
 */
internal class MenuInputDriver(private val activity: Activity, private val onToggle: () -> Unit) {
    private var repeating: MenuEvent.Key? = null
    private var repeats = 0
    private var downAt = 0L

    /** True while a key press of ours is being delivered. */
    var injecting = false
        private set

    private val repeat = object : Runnable {
        override fun run() {
            val key = repeating ?: return
            // The cap is for a device that died with a direction held.
            if (!router.capturing || ++repeats > MAX_REPEATS) return stopRepeat()
            send(KeyEvent.ACTION_DOWN, key, repeats)
            handler.postDelayed(this, REPEAT_MS)
        }
    }

    /** The screen came to the front. */
    fun attach(capturing: Boolean) {
        current = this
        router.present = true
        setCapturing(capturing)
    }

    /** The screen is leaving the front. */
    fun detach() {
        if (current !== this) return
        router.present = false
        setCapturing(false)
        current = null
    }

    fun setCapturing(on: Boolean) {
        if (current !== this) return
        router.capturing = on
        if (!on) stopRepeat()
    }

    /** Android delivered a real key press: it outranks a direction held elsewhere. */
    fun stopRepeat() {
        repeating = null
        handler.removeCallbacks(repeat)
    }

    private fun handle(ev: MenuEvent) {
        if (ev !is MenuEvent.Key) {
            stopRepeat()
            if (ev is MenuEvent.Recorded) StreamHub.setMenuCombo(ev.combo) else onToggle()
            return
        }
        if (!router.capturing) return
        if (ev.down) {
            stopRepeat()
            downAt = SystemClock.uptimeMillis()
            if (ev.code == KeyEvent.KEYCODE_BACK) return // acts on release, like Android's
            send(KeyEvent.ACTION_DOWN, ev, 0)
            if (ev.code != KeyEvent.KEYCODE_DPAD_CENTER && ev.code != KeyEvent.KEYCODE_ENTER) {
                repeating = ev
                repeats = 0
                handler.postDelayed(repeat, REPEAT_AFTER_MS)
            }
        } else {
            if (repeating?.code == ev.code) stopRepeat()
            if (ev.code == KeyEvent.KEYCODE_BACK) goBack() else send(KeyEvent.ACTION_UP, ev, 0)
        }
    }

    private fun send(action: Int, key: MenuEvent.Key, repeat: Int) {
        val root = focusedRoot() ?: return
        // A click or touch leaves the UI without a focused item; real keys end that
        // state on their way in, these have to do it themselves.
        if (root.isInTouchMode) root.requestFocusFromTouch()
        val meta = if (key.shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
        injecting = true
        try {
            root.dispatchKeyEvent(
                KeyEvent(
                    downAt, SystemClock.uptimeMillis(), action, key.code, repeat, meta,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD,
                ),
            )
        } finally {
            injecting = false
        }
    }

    /** The dispatcher, not a Back key: with predictive back on, Android 13+ ignores
     *  the key. Activities and Compose dialogs each have their own; pop-up menus have
     *  none and close on the key itself. */
    private fun goBack() {
        val root = focusedRoot() ?: return
        if (ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) == true) {
            (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(root.windowToken, 0)
            return
        }
        val owner = root.findViewTreeOnBackPressedDispatcherOwner()
        if (owner != null) {
            owner.onBackPressedDispatcher.onBackPressed()
        } else {
            val back = MenuEvent.Key(KeyEvent.KEYCODE_BACK, true)
            send(KeyEvent.ACTION_DOWN, back, 0)
            send(KeyEvent.ACTION_UP, back, 0)
        }
    }

    private fun focusedRoot(): View? =
        if (Build.VERSION.SDK_INT >= 29) {
            WindowInspector.getGlobalWindowViews().lastOrNull { it.hasWindowFocus() }
        } else {
            activity.window.decorView.takeIf { it.hasWindowFocus() }
        }

    companion object {
        private const val REPEAT_AFTER_MS = 400L
        private const val REPEAT_MS = 90L
        private const val MAX_REPEATS = 100

        private val handler = Handler(Looper.getMainLooper())
        private var current: MenuInputDriver? = null

        /** Where every shared device reports to. */
        val router = MenuRouter { ev -> handler.post { current?.handle(ev) } }
    }
}
