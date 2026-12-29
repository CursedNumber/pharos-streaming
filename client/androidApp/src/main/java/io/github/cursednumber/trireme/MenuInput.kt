// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

/*
 * Who gets which input. Every device has one owner at a time:
 *
 *  Menu closed, streaming: controllers, keyboards and mice belong to the HOST,
 *    however they are connected. Trireme only watches for the menu gesture
 *    (the chosen [MenuCombo], or a keyboard's Menu key). The TV remote's Back, Menu and
 *    held OK always belong to Trireme.
 *  Menu open, or nothing streaming: everything belongs to TRIREME. The host sees
 *    every device as let go, so nothing keeps moving in the game.
 *  Menu closed again: the device goes back to the host once its buttons are
 *    released, so the press that closed the menu doesn't also act in the game.
 *
 * Within the menu the newest press wins, and a press on the remote (or anything
 * else Android sees itself) stops a direction another device is holding.
 *
 * Android hands Trireme the input of devices it drives itself. It can't for a
 * device shared over USB/IP, since Trireme has taken that off Android's hands, so
 * [MenuTap] reads those from the USB reports on their way to the host.
 */

/** The controller buttons that open and close the menu when held together (Settings →
 *  Menu buttons), a bit per [padButtonIndex] or [PAD_EXTRA]. */
internal data class MenuCombo(val mask: Int) {
    /** Whether all of the combo is among [held]. */
    fun isHeld(held: Int) = held and mask == mask

    fun uses(button: Int) = mask and (1 shl button) != 0

    /** Two buttons or more, so ordinary play doesn't trip it; one is enough if it's an
     *  extra button that games don't have. */
    val usable get() = mask.countOneBits() >= 2 || mask ushr PAD_EXTRA != 0

    val label get() = NAMES.filter { uses(it.first) }.joinToString(" + ") { it.second }

    companion object {
        private val NAMES = listOf(
            PAD_START to "Start", PAD_SELECT to "Select", PAD_HOME to "Home",
            PAD_L1 to "L1", PAD_R1 to "R1", PAD_L3 to "L3", PAD_R3 to "R3",
            PAD_A to "A", PAD_B to "B", PAD_X to "X", PAD_Y to "Y",
        ) + listOf("C", "Z", "M1", "M2", "M3", "M4", "LM", "RM")
            .mapIndexed { i, name -> PAD_EXTRA + i to name }

        fun of(vararg buttons: Int) = MenuCombo(buttons.fold(0) { acc, b -> acc or (1 shl b) })
        val StartSelect = of(PAD_START, PAD_SELECT)
    }
}

internal sealed interface MenuEvent {
    data class Key(val code: Int, val down: Boolean, val shift: Boolean = false) : MenuEvent
    /** Open the menu, or close it. */
    data object Toggle : MenuEvent
    /** The user picked these menu buttons. */
    data class Recorded(val combo: MenuCombo) : MenuEvent
}

/** Turns what shared USB devices do into menu events. [emit] runs on USB threads. */
internal class MenuRouter(private val emit: (MenuEvent) -> Unit) {
    /** A Trireme screen is in front, so the menu gesture means something. */
    @Volatile var present = false

    @Volatile var combo = MenuCombo.StartSelect

    private fun gesture(s: InputState) = s.menuKey || combo.isHeld(s.buttons)

    /** Input belongs to Trireme rather than the host. */
    @Volatile var capturing = false

    /** The next buttons held together become the menu combo, instead of doing anything. */
    val recording get() = record != null
    @Volatile private var record: HashMap<Any, Int>? = null

    fun startRecording() { record = HashMap() }
    fun stopRecording() { record = null }

    /** While recording: [source] (one controller) now holds [held]. The most buttons it
     *  held at once count, and only when all are let go, so their order is free. */
    fun record(source: Any, held: Int) {
        val most = record ?: return
        val combo = synchronized(most) {
            val best = most[source] ?: 0
            if (held != 0) {
                if (held.countOneBits() > best.countOneBits()) most[source] = held
                return
            }
            most.remove(source)
            MenuCombo(best)
        }
        if (!combo.usable) return // a single ordinary button: keep waiting
        record = null
        emit(MenuEvent.Recorded(combo))
    }

    /** Emit what changed from [prev] to [now]. [sent] holds the device's keys the
     *  menu was told are down. Returns true if this was the menu gesture. */
    fun report(prev: InputState, now: InputState, sent: MutableSet<Int>): Boolean {
        if (recording) {
            sent.clear()
            return false
        }
        if (present && gesture(now) && !gesture(prev)) {
            sent.clear()
            emit(MenuEvent.Toggle)
            return true
        }
        if (!capturing) {
            sent.clear()
            return false
        }
        for (k in prev.keys - now.keys) if (sent.remove(k)) emit(MenuEvent.Key(k, false, now.shift))
        for (k in now.keys - prev.keys) if (sent.add(k)) emit(MenuEvent.Key(k, true, now.shift))
        for (k in now.pulses) {
            emit(MenuEvent.Key(k, true))
            emit(MenuEvent.Key(k, false))
        }
        return false
    }
}

/** What the interfaces of one USB device share. */
internal class MenuTapGroup(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    @Volatile private var primaryAt = Long.MIN_VALUE / 2

    fun primaryReported() { primaryAt = clock() }

    /** A Flydigi pad streaming on its own interface leaves its Xbox one frozen or
     *  repeating the same presses, so that one must not steer the menu too. */
    fun primaryActive() = clock() - primaryAt < 1000
}

/**
 * Sits on one shared device's input endpoint: shows the menu what the device does
 * and decides what the host gets to see of it.
 */
internal class MenuTap(
    private val decoder: ReportDecoder,
    private val router: MenuRouter,
    private val group: MenuTapGroup,
) {
    private var state = InputState()
    private val sent = HashSet<Int>()
    /** The host is being shown a released device. */
    private var withheld = false
    /** The last input report of each kind the host was given (or a stand-in for). */
    private val hostSaw = HashMap<Int, ByteArray>()
    /** Replies and notices read while no host program was listening, oldest first. */
    private val kept = ArrayDeque<ByteArray>()
    /** The newest input state read meanwhile, by report kind. */
    private val parked = LinkedHashMap<Int, ByteArray>()

    /** The device sent [r] to a waiting host. Returns what to pass on. */
    @Synchronized
    fun onReport(r: ByteArray): ByteArray {
        if (!observe(r)) return r
        parked.remove(decoder.reportId(r))
        return forHost(r)
    }

    /** The device sent [r], and nobody on the host is listening right now. */
    @Synchronized
    fun onIdleReport(r: ByteArray) {
        if (observe(r)) {
            if (decoder.isState(r)) parked[decoder.reportId(r)] = r
        } else {
            if (kept.size >= MAX_KEPT) kept.removeFirst()
            kept.addLast(r)
        }
    }

    /** Something the host should get before the device's next report, if anything. */
    @Synchronized
    fun nextForHost(): ByteArray? {
        if (router.capturing && !withheld) {
            withheld = true
            // An idle or steadily held device sends nothing more by itself, so tell
            // the host about the release.
            for (r in hostSaw.values) kept.addLast(decoder.neutral(r))
        }
        kept.removeFirstOrNull()?.let { return it }
        val id = parked.keys.firstOrNull() ?: return null
        return forHost(parked.remove(id)!!)
    }

    private fun forHost(r: ByteArray): ByteArray {
        hostSaw[decoder.reportId(r)] = r
        return if (withheld) decoder.neutral(r) else r
    }

    /** Update the menu and [withheld] from [r]; false if it isn't an input report. */
    private fun observe(r: ByteArray): Boolean {
        val now = decoder.decode(r) ?: return false
        val prev = state
        state = now
        if (decoder.primary) group.primaryReported()
        val shadowed = !decoder.primary && group.primaryActive()
        if (!shadowed && now.buttons != prev.buttons) router.record(this, now.buttons)
        val gesture = !shadowed && router.report(prev, now, sent)
        if (gesture || router.capturing) {
            withheld = true
        } else if (!(prev.busy && now.busy)) {
            withheld = false // let go since the menu closed
        }
        return true
    }

    private companion object {
        const val MAX_KEPT = 16
    }
}
