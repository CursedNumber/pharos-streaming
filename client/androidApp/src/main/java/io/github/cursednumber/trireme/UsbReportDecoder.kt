// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import android.view.KeyEvent
import kotlin.math.abs

/**
 * What a shared USB device is doing right now, reduced to what Trireme's menu
 * understands. [keys] are Android keycodes held down; [pulses] are one-off presses
 * (a wheel notch); [buttons] are the pad buttons a [MenuCombo] can use, as a bit per
 * [padButtonIndex]; [menuKey] is a keyboard's Menu key; [busy] means any button or
 * key at all is held, menu-relevant or not.
 */
internal data class InputState(
    val keys: Set<Int> = emptySet(),
    val busy: Boolean = false,
    val buttons: Int = 0,
    val menuKey: Boolean = false,
    val pulses: List<Int> = emptyList(),
    val shift: Boolean = false,
)

/** Reads one interrupt-IN endpoint's input reports. Used from one thread at a time. */
internal interface ReportDecoder {
    /** The device's state after [r], or null when [r] isn't an input report. */
    fun decode(r: ByteArray): InputState?

    /** [r] as the device would send it untouched: everything released and centred. */
    fun neutral(r: ByteArray): ByteArray

    /** Which of the endpoint's report kinds [r] is; each has its own last state. */
    fun reportId(r: ByteArray): Int = 0

    /** False for a mouse-style report: a movement, not a state worth repeating. */
    fun isState(r: ByteArray): Boolean = true

    /** The pad's own full-rate interface, which silences its Xbox one. */
    val primary: Boolean get() = false
}

private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xff
private fun ByteArray.s16(i: Int) = (u8(i) or (this[i + 1].toInt() shl 8)) / 32768f
private fun ByteArray.bit(i: Int, mask: Int) = u8(i) and mask != 0
private fun ByteArray.zeroed(from: Int, to: Int) = copyOf().also { it.fill(0, from, minOf(to, it.size)) }

private fun comboButtons(
    l1: Boolean, r1: Boolean, select: Boolean, start: Boolean, l3: Boolean, r3: Boolean,
    x: Boolean, y: Boolean, home: Boolean = false, extra: Int = 0,
): Int = (extra shl PAD_EXTRA) or (if (x) 1 shl PAD_X else 0) or (if (y) 1 shl PAD_Y else 0) or
    (if (home) 1 shl PAD_HOME else 0) or (if (l1) 1 shl PAD_L1 else 0) or (if (r1) 1 shl PAD_R1 else 0) or
    (if (select) 1 shl PAD_SELECT else 0) or (if (start) 1 shl PAD_START else 0) or
    (if (l3) 1 shl PAD_L3 else 0) or (if (r3) 1 shl PAD_R3 else 0)

/** Turns a pad's d-pad, left stick and buttons into menu input. */
internal class PadNav {
    private var stick = 0

    /** [x] is right-positive and [y] down-positive, both -1..1. */
    fun state(
        up: Boolean, down: Boolean, left: Boolean, right: Boolean,
        a: Boolean, b: Boolean, buttons: Int,
        busy: Boolean, x: Float, y: Float,
    ): InputState {
        stick = stickDir(x, y)
        // One direction at a time: a menu has no diagonals.
        val dir = when {
            up -> KeyEvent.KEYCODE_DPAD_UP
            down -> KeyEvent.KEYCODE_DPAD_DOWN
            left -> KeyEvent.KEYCODE_DPAD_LEFT
            right -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> stick
        }
        val keys = buildSet {
            if (dir != 0) add(dir)
            if (a) add(KeyEvent.KEYCODE_DPAD_CENTER)
            if (b) add(KeyEvent.KEYCODE_BACK)
        }
        val ab = (if (a) 1 shl PAD_A else 0) or (if (b) 1 shl PAD_B else 0)
        return InputState(keys, busy, buttons or ab)
    }

    private fun stickDir(x: Float, y: Float): Int {
        // Keep the current direction until the stick is clearly let go, so a wobble
        // near the threshold or the diagonal is one step, not several.
        val held = when (stick) {
            KeyEvent.KEYCODE_DPAD_UP -> -y
            KeyEvent.KEYCODE_DPAD_DOWN -> y
            KeyEvent.KEYCODE_DPAD_LEFT -> -x
            KeyEvent.KEYCODE_DPAD_RIGHT -> x
            else -> 0f
        }
        return when {
            held > RELEASE -> stick
            maxOf(abs(x), abs(y)) < PRESS -> 0
            abs(x) > abs(y) -> if (x > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            else -> if (y > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        }
    }

    private companion object {
        const val PRESS = 0.6f
        const val RELEASE = 0.4f
    }
}

/** Xbox 360 / XInput pads (layout: `xpad360_process_packet` in Linux's xpad.c). */
internal class XInputDecoder : ReportDecoder {
    private val nav = PadNav()

    private fun isInput(r: ByteArray) = r.size >= 14 && r.u8(0) == 0x00 && r.u8(1) == 0x14

    override fun decode(r: ByteArray): InputState? {
        if (!isInput(r)) return null
        return nav.state(
            up = r.bit(2, 0x01), down = r.bit(2, 0x02), left = r.bit(2, 0x04), right = r.bit(2, 0x08),
            a = r.bit(3, 0x10), b = r.bit(3, 0x20),
            buttons = comboButtons(
                l1 = r.bit(3, 0x01), r1 = r.bit(3, 0x02), select = r.bit(2, 0x20),
                start = r.bit(2, 0x10), l3 = r.bit(2, 0x40), r3 = r.bit(2, 0x80),
                x = r.bit(3, 0x40), y = r.bit(3, 0x80), home = r.bit(3, 0x04),
            ),
            busy = r.u8(2) or r.u8(3) != 0, x = r.s16(6), y = -r.s16(8),
        )
    }

    override fun neutral(r: ByteArray) = if (isInput(r)) r.zeroed(2, 14) else r
}

/** Xbox One / Series pads (GIP; layout: `xpadone_process_packet` in xpad.c). */
internal class XboxOneDecoder : ReportDecoder {
    private val nav = PadNav()

    private fun isInput(r: ByteArray) = r.size >= 18 && r.u8(0) == 0x20

    override fun decode(r: ByteArray): InputState? {
        if (!isInput(r)) return null
        return nav.state(
            up = r.bit(5, 0x01), down = r.bit(5, 0x02), left = r.bit(5, 0x04), right = r.bit(5, 0x08),
            a = r.bit(4, 0x10), b = r.bit(4, 0x20),
            buttons = comboButtons(
                l1 = r.bit(5, 0x10), r1 = r.bit(5, 0x20), select = r.bit(4, 0x08),
                start = r.bit(4, 0x04), l3 = r.bit(5, 0x40), r3 = r.bit(5, 0x80),
                x = r.bit(4, 0x40), y = r.bit(4, 0x80),
            ),
            busy = (r.u8(4) and 0xFC) or r.u8(5) != 0, x = r.s16(10), y = -r.s16(12),
        )
    }

    override fun neutral(r: ByteArray) = if (isInput(r)) r.zeroed(4, 18) else r
}

/** Flydigi's vendor interface (layout: SDL's `SDL_hidapi_flydigi.c`, V2 state packet). */
internal class FlydigiDecoder : ReportDecoder {
    private val nav = PadNav()
    override val primary get() = true

    private fun isInput(r: ByteArray) = r.size >= 31 && PadSilenceWatch.isFrame(r) && r.u8(2) == 0xEF

    override fun decode(r: ByteArray): InputState? {
        if (!isInput(r)) return null
        return nav.state(
            up = r.bit(11, 0x01), right = r.bit(11, 0x02), down = r.bit(11, 0x04), left = r.bit(11, 0x08),
            a = r.bit(11, 0x10), b = r.bit(11, 0x20),
            buttons = comboButtons(
                l1 = r.bit(12, 0x04), r1 = r.bit(12, 0x08), select = r.bit(11, 0x40),
                start = r.bit(12, 0x02), l3 = r.bit(12, 0x40), r3 = r.bit(12, 0x80),
                x = r.bit(11, 0x80), y = r.bit(12, 0x01), home = r.bit(14, 0x08),
                extra = r.u8(13), // C, Z, M1-M4, LM, RM
            ),
            busy = r.u8(11) or r.u8(12) or r.u8(13) or (r.u8(14) and 0x09) != 0,
            x = r.s16(3), y = -r.s16(5),
        )
    }

    /** Sticks, buttons, triggers and gyro; the accelerometer still knows which way is down. */
    override fun neutral(r: ByteArray): ByteArray {
        if (!isInput(r)) return r
        val out = r.zeroed(3, 23)
        // Not every firmware fills in the checksum; SDL checks it on those that do.
        if (r.size >= 32 && r[31] == checksum(r)) out[31] = checksum(out)
        return out
    }

    private fun checksum(r: ByteArray): Byte = (2..30).sumOf { r.u8(it) }.toByte()
}

/** A Switch Pro pad in the full-report mode the host puts it in (report 0x30). */
internal class SwitchProDecoder : ReportDecoder {
    private val nav = PadNav()

    private fun isInput(r: ByteArray) = r.size >= 12 && r.u8(0) == 0x30

    override fun decode(r: ByteArray): InputState? {
        if (!isInput(r)) return null
        val x = r.u8(6) or ((r.u8(7) and 0x0F) shl 8)
        val y = (r.u8(7) shr 4) or (r.u8(8) shl 4)
        return nav.state(
            down = r.bit(5, 0x01), up = r.bit(5, 0x02), right = r.bit(5, 0x04), left = r.bit(5, 0x08),
            a = r.bit(3, 0x08), b = r.bit(3, 0x04),
            buttons = comboButtons(
                l1 = r.bit(5, 0x40), r1 = r.bit(3, 0x40), select = r.bit(4, 0x01),
                start = r.bit(4, 0x02), l3 = r.bit(4, 0x08), r3 = r.bit(4, 0x04),
                x = r.bit(3, 0x02), y = r.bit(3, 0x01), home = r.bit(4, 0x10),
            ),
            // The top bits of byte 4 describe the pad, not its buttons.
            busy = r.u8(3) or (r.u8(4) and 0x3F) or r.u8(5) != 0,
            // Raw sticks swing roughly 1400 either side of 2048.
            x = (x - 2048) / 1400f, y = (2048 - y) / 1400f,
        )
    }

    override fun neutral(r: ByteArray): ByteArray {
        if (!isInput(r)) return r
        val out = r.copyOf()
        out[3] = 0
        out[4] = (r.u8(4) and 0xC0).toByte()
        out[5] = 0
        for (i in intArrayOf(6, 9)) { // 2048, 2048 packed as two 12-bit values
            out[i] = 0x00
            out[i + 1] = 0x08
            out[i + 2] = 0x80.toByte()
        }
        return out
    }
}

/** One value inside a HID input report. For an [array] field, [usage] is the first
 *  usage and the value picks one; otherwise the value belongs to [usage] itself. */
internal data class HidField(
    val report: Int, val bit: Int, val size: Int, val min: Int, val max: Int,
    val page: Int, val usage: Int, val array: Boolean, val relative: Boolean, val app: Int,
) {
    fun read(r: ByteArray): Int? {
        if (bit + size > r.size * 8) return null
        var v = 0L
        for (i in 0 until size) {
            val b = bit + i
            if ((r[b shr 3].toInt() shr (b and 7)) and 1 != 0) v = v or (1L shl i)
        }
        if (min < 0 && size < 64 && v shr (size - 1) != 0L) v -= 1L shl size
        return v.toInt()
    }

    fun write(r: ByteArray, value: Int) {
        if (bit + size > r.size * 8) return
        for (i in 0 until size) {
            val b = bit + i
            val mask = 1 shl (b and 7)
            val old = r[b shr 3].toInt()
            r[b shr 3] = (if ((value shr i) and 1 != 0) old or mask else old and mask.inv()).toByte()
        }
    }
}

/** The input fields of a HID report descriptor (USB HID 1.11, section 6.2.2). */
internal fun parseHidInputs(d: ByteArray): List<HidField> {
    data class Globals(
        val page: Int = 0, val min: Int = 0, val max: Int = 0, val maxRaw: Int = 0,
        val size: Int = 0, val count: Int = 0, val report: Int = 0,
    )
    var g = Globals()
    val stack = ArrayDeque<Globals>()
    val usages = ArrayList<Int>()
    var usageMin = 0
    var usageMax = 0
    val collections = ArrayDeque<Int?>()
    val nextBit = HashMap<Int, Int>()
    val out = ArrayList<HidField>()
    var i = 0
    while (i < d.size) {
        val prefix = d.u8(i)
        if (prefix == 0xFE) { // long item: skip
            i += 3 + (if (i + 1 < d.size) d.u8(i + 1) else 0)
            continue
        }
        val len = if (prefix and 3 == 3) 4 else prefix and 3
        if (i + len >= d.size) break
        var raw = 0
        for (j in 0 until len) raw = raw or (d.u8(i + 1 + j) shl (8 * j))
        val signed = when (len) { 1 -> raw.toByte().toInt(); 2 -> raw.toShort().toInt(); else -> raw }
        // A 4-byte usage carries its own page.
        val usage = if (len == 4) raw else (g.page shl 16) or raw
        i += 1 + len
        when (prefix and 0xFC) {
            0x04 -> g = g.copy(page = raw)
            0x14 -> g = g.copy(min = signed)
            0x24 -> g = g.copy(max = signed, maxRaw = raw)
            0x74 -> g = g.copy(size = raw)
            0x84 -> g = g.copy(report = raw)
            0x94 -> g = g.copy(count = raw)
            0xA4 -> stack.addLast(g)
            0xB4 -> g = stack.removeLastOrNull() ?: g
            0x08 -> usages += usage
            0x18 -> usageMin = usage
            0x28 -> usageMax = usage
            0xA0 -> {
                collections.addLast(if (raw == 1) usages.lastOrNull() ?: 0 else null)
                usages.clear(); usageMin = 0; usageMax = 0
            }
            0xC0 -> collections.removeLastOrNull()
            0x80 -> {
                if (g.size !in 0..32 || g.count !in 0..1024) return out // nonsense
                val start = nextBit[g.report] ?: if (g.report != 0) 8 else 0
                nextBit[g.report] = start + g.size * g.count
                val app = collections.firstNotNullOfOrNull { it } ?: 0
                val constant = raw and 1 != 0
                val array = raw and 2 == 0
                // Descriptors often write an unsigned maximum such as 255 as one byte.
                val max = if (g.max < g.min) g.maxRaw else g.max
                if (!constant && g.size > 0) for (n in 0 until g.count) {
                    val u = when {
                        array -> if (usageMin != 0) usageMin else usages.firstOrNull() ?: (g.page shl 16)
                        usages.isNotEmpty() -> usages[minOf(n, usages.size - 1)]
                        else -> minOf(usageMin + n, usageMax)
                    }
                    out += HidField(
                        g.report, start + n * g.size, g.size, g.min, max,
                        u ushr 16, u and 0xFFFF, array, raw and 4 != 0, app,
                    )
                }
                usages.clear(); usageMin = 0; usageMax = 0
            }
            0x90, 0xB0 -> { usages.clear(); usageMin = 0; usageMax = 0 } // output, feature
        }
    }
    return out
}

/** Standard HID keyboards, mice and gamepads, read through their report descriptor. */
internal class HidDecoder private constructor(
    fields: List<HidField>,
    private val vendor: Int,
) : ReportDecoder {
    private val numbered = fields.any { it.report != 0 }
    private val reports = fields.filter { it.app in APPS }.groupBy { it.report }
    private val navs = HashMap<Int, PadNav>()
    private val states = HashMap<Int, InputState>()
    /** Where each pad axis rests: a trigger at its minimum, a stick in the middle. */
    private val rest = HashMap<HidField, Int>()

    override fun reportId(r: ByteArray) = if (numbered && r.isNotEmpty()) r.u8(0) else 0
    override fun isState(r: ByteArray) = reports[reportId(r)]?.none { it.relative } ?: true

    override fun decode(r: ByteArray): InputState? {
        val id = reportId(r)
        val fields = reports[id] ?: return null
        val now = when (fields.first().app) {
            APP_KEYBOARD, APP_KEYPAD -> keyboard(fields, r)
            APP_MOUSE -> mouse(fields, r)
            else -> pad(fields, r, navs.getOrPut(id) { PadNav() })
        }
        // One endpoint can carry several reports (keyboard + mouse receivers), and
        // a movement in one doesn't release what's held in another.
        states[id] = now.copy(pulses = emptyList())
        val all = states.values
        return InputState(
            keys = all.flatMapTo(HashSet()) { it.keys },
            busy = all.any { it.busy },
            buttons = all.fold(0) { acc, s -> acc or s.buttons },
            menuKey = all.any { it.menuKey },
            pulses = now.pulses,
            shift = all.any { it.shift },
        )
    }

    private fun keyboard(fields: List<HidField>, r: ByteArray): InputState {
        val held = HashSet<Int>()
        for (f in fields) {
            if (f.page != PAGE_KEYS) continue
            val v = f.read(r) ?: continue
            if (f.array) held += f.usage + v - f.min else if (v != 0) held += f.usage
        }
        held.removeAll { it <= 3 } // "no key" and rollover errors
        return InputState(
            keys = held.mapNotNullTo(HashSet()) { keyCode(it) },
            busy = held.isNotEmpty(),
            menuKey = 0x65 in held || 0x76 in held,
            shift = 0xE1 in held || 0xE5 in held,
        )
    }

    /** No pointer is drawn, so the wheel moves the selection, left is OK, right is Back. */
    private fun mouse(fields: List<HidField>, r: ByteArray): InputState {
        val buttons = buttons(fields, r)
        val wheel = fields.firstOrNull { it.page == PAGE_DESKTOP && it.usage == WHEEL }?.read(r) ?: 0
        val notch = if (wheel > 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
        return InputState(
            keys = buildSet {
                if (1 in buttons) add(KeyEvent.KEYCODE_DPAD_CENTER)
                if (2 in buttons) add(KeyEvent.KEYCODE_BACK)
            },
            busy = buttons.isNotEmpty(),
            pulses = List(abs(wheel).coerceAtMost(3)) { notch },
        )
    }

    private fun pad(fields: List<HidField>, r: ByteArray, nav: PadNav): InputState {
        for (f in fields) if (f.isAxis()) f.read(r)?.let { v ->
            rest.getOrPut(f) {
                val mid = f.middle()
                if (f.usage == X || f.usage == Y || abs(v - mid) < abs(v - f.min)) mid else f.min
            }
        }
        val b = buttons(fields, r)
        val hat = fields.firstOrNull { it.page == PAGE_DESKTOP && it.usage == HAT }
        val way = hat?.read(r)?.takeIf { it in hat.min..hat.max }
            ?.let { (it - hat.min) * 8 / (hat.max - hat.min + 1) } ?: -1
        fun axis(usage: Int): Float {
            val f = fields.firstOrNull { it.page == PAGE_DESKTOP && it.usage == usage } ?: return 0f
            val half = (f.max.toLong() - f.min) / 2f
            return if (half <= 0f) 0f else ((f.read(r) ?: return 0f) - f.middle()) / half
        }
        // HID only numbers buttons: A, B, L1, R1, Select, Start, L3, R3, X, Y as Sony and
        // DirectInput-style pads have them, or pads with a full Android/Linux set.
        val count = fields.count { it.page == PAGE_BUTTON }
        val order = if (vendor == SONY || count < 15) {
            intArrayOf(2, 3, 5, 6, 9, 10, 11, 12, 1, 4)
        } else {
            intArrayOf(1, 2, 7, 8, 11, 12, 14, 15, 4, 5)
        }
        return nav.state(
            up = way == 7 || way == 0 || way == 1, down = way in 3..5, left = way == 6, right = way == 2,
            a = order[0] in b, b = order[1] in b,
            buttons = comboButtons(
                l1 = order[2] in b, r1 = order[3] in b, select = order[4] in b,
                start = order[5] in b, l3 = order[6] in b, r3 = order[7] in b,
                x = order[8] in b, y = order[9] in b, home = 13 in b,
            ),
            busy = b.isNotEmpty() || way >= 0, x = axis(X), y = axis(Y),
        )
    }

    private fun buttons(fields: List<HidField>, r: ByteArray): Set<Int> {
        val held = HashSet<Int>()
        for (f in fields) {
            if (f.page != PAGE_BUTTON) continue
            val v = f.read(r) ?: continue
            if (f.array) held += f.usage + v - f.min else if (v != 0) held += f.usage
        }
        held.remove(0)
        return held
    }

    override fun neutral(r: ByteArray): ByteArray {
        val fields = reports[reportId(r)] ?: return r
        val out = r.copyOf()
        for (f in fields) {
            if (f.page !in NEUTRAL_PAGES) continue // counters, touchpads, motion
            val v = when {
                f.relative || f.array || f.page == PAGE_BUTTON || f.page == PAGE_KEYS -> 0
                f.page == PAGE_DESKTOP && f.usage == HAT -> if (f.min > 0) 0 else f.max + 1
                else -> rest[f] ?: f.middle()
            }
            f.write(out, v)
        }
        return out
    }

    private fun HidField.middle() = ((min.toLong() + max + 1) / 2).toInt()
    private fun HidField.isAxis() = !relative && !array &&
        (page == PAGE_SIMULATION || (page == PAGE_DESKTOP && usage in X..DIAL))

    companion object {
        private const val PAGE_DESKTOP = 0x01
        private const val PAGE_SIMULATION = 0x02
        private const val PAGE_KEYS = 0x07
        private const val PAGE_BUTTON = 0x09
        private val NEUTRAL_PAGES = setOf(PAGE_DESKTOP, PAGE_SIMULATION, PAGE_KEYS, PAGE_BUTTON)
        private const val X = 0x30
        private const val Y = 0x31
        private const val DIAL = 0x37
        private const val WHEEL = 0x38
        private const val HAT = 0x39
        private const val APP_MOUSE = 0x10002
        private const val APP_JOYSTICK = 0x10004
        private const val APP_GAMEPAD = 0x10005
        private const val APP_KEYBOARD = 0x10006
        private const val APP_KEYPAD = 0x10007
        private val APPS = setOf(APP_MOUSE, APP_JOYSTICK, APP_GAMEPAD, APP_KEYBOARD, APP_KEYPAD)
        private const val SONY = 0x054C

        /** Null when the descriptor describes nothing a menu could use. */
        fun from(descriptor: ByteArray, vendor: Int): HidDecoder? =
            HidDecoder(parseHidInputs(descriptor), vendor).takeIf { it.reports.isNotEmpty() }

        /** HID keyboard usage → Android keycode, for moving around and typing. */
        private fun keyCode(usage: Int): Int? = when (usage) {
            in 0x04..0x1D -> KeyEvent.KEYCODE_A + usage - 0x04
            in 0x1E..0x26 -> KeyEvent.KEYCODE_1 + usage - 0x1E
            0x27 -> KeyEvent.KEYCODE_0
            0x28, 0x58 -> KeyEvent.KEYCODE_ENTER
            0x29 -> KeyEvent.KEYCODE_BACK // Esc
            0x2A -> KeyEvent.KEYCODE_DEL // Backspace
            0x2B -> KeyEvent.KEYCODE_TAB
            0x2C -> KeyEvent.KEYCODE_SPACE
            0x2D -> KeyEvent.KEYCODE_MINUS
            0x37 -> KeyEvent.KEYCODE_PERIOD
            0x4C -> KeyEvent.KEYCODE_FORWARD_DEL
            0x4F -> KeyEvent.KEYCODE_DPAD_RIGHT
            0x50 -> KeyEvent.KEYCODE_DPAD_LEFT
            0x51 -> KeyEvent.KEYCODE_DPAD_DOWN
            0x52 -> KeyEvent.KEYCODE_DPAD_UP
            else -> null
        }
    }
}

/**
 * The decoder for one USB interface, or null when its input means nothing to the
 * menu (a Bluetooth dongle, storage, …). [descriptor] fetches the HID report
 * descriptor; it is only called for HID interfaces.
 */
internal fun reportDecoderFor(
    vendor: Int, product: Int, cls: Int, subclass: Int, protocol: Int,
    descriptor: () -> ByteArray?,
): ReportDecoder? = when {
    cls == 0xFF && subclass == 0x5D && protocol == 0x01 -> XInputDecoder()
    cls == 0xFF && subclass == 0x47 && protocol == 0xD0 -> XboxOneDecoder()
    cls != 0x03 -> null
    vendor == 0x057E && product == 0x2009 -> SwitchProDecoder()
    else -> descriptor()?.let { d ->
        val flydigi = vendor == 0x37D7 && d.size >= 3 &&
            d.u8(0) == 0x06 && d.u8(1) == 0xA0 && d.u8(2) == 0xFF
        if (flydigi) FlydigiDecoder() else HidDecoder.from(d, vendor)
    }
}
