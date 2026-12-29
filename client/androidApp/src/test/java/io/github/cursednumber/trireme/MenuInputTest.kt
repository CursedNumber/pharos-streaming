// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import android.view.KeyEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MenuInputTest {
    private val events = ArrayList<MenuEvent>()
    private val router = MenuRouter { events += it }.apply { present = true }
    private var now = 0L
    private val group = MenuTapGroup { now }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun hexBytes(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.with(vararg at: Pair<Int, Int>) =
        copyOf().also { a -> at.forEach { (i, v) -> a[i] = v.toByte() } }

    private val xIdle = ByteArray(20).with(1 to 0x14)
    private val xA = xIdle.with(3 to 0x10)
    private val xB = xIdle.with(3 to 0x20)
    private val xCombo = xIdle.with(2 to 0x30)
    private val xRight = xIdle.with(2 to 0x08)

    private fun press(k: Int) = MenuEvent.Key(k, true)
    private fun release(k: Int) = MenuEvent.Key(k, false)
    private fun taken(): List<MenuEvent> = events.toList().also { events.clear() }
    private fun tap(d: ReportDecoder = XInputDecoder()) = MenuTap(d, router, group)

    private fun startSelect(s: InputState?) = MenuCombo.StartSelect.isHeld(s!!.buttons)

    // --- who gets the input ---

    @Test fun whileStreamingTheHostGetsEverythingUntouched() {
        val tap = tap()
        for (r in listOf(xA, xRight, xB, xIdle)) assertArrayEquals(r, tap.onReport(r))
        assertEquals(emptyList<MenuEvent>(), taken())
    }

    @Test fun comboOpensTheMenuAndIsHiddenFromTheGame() {
        val tap = tap()
        tap.onReport(xIdle.with(2 to 0x10)) // Start alone still reaches the game
        assertArrayEquals(xIdle, tap.onReport(xCombo))
        assertEquals(listOf(MenuEvent.Toggle), taken())
        tap.onReport(xCombo)
        assertEquals("once per press", emptyList<MenuEvent>(), taken())
    }

    @Test fun aDifferentComboLeavesStartSelectToTheGame() {
        router.combo = MenuCombo.of(PAD_L3, PAD_R3)
        val tap = tap()
        assertArrayEquals(xCombo, tap.onReport(xCombo))
        assertArrayEquals("one stick alone", xIdle.with(2 to 0x40), tap.onReport(xIdle.with(2 to 0x40)))
        assertEquals(emptyList<MenuEvent>(), taken())
        assertArrayEquals(xIdle, tap.onReport(xIdle.with(2 to 0xC0)))
        assertEquals(listOf(MenuEvent.Toggle), taken())
    }

    @Test fun recordingTakesTheButtonsHeldTogether() {
        val tap = tap()
        router.capturing = true
        router.startRecording()
        tap.onReport(xA) // one ordinary button is not enough
        tap.onReport(xIdle)
        assertEquals(emptyList<MenuEvent>(), taken())
        tap.onReport(xIdle.with(3 to 0x01))
        tap.onReport(xIdle.with(3 to 0x03))
        tap.onReport(xIdle.with(3 to 0x02))
        assertEquals("not before they're let go", emptyList<MenuEvent>(), taken())
        tap.onReport(xIdle)
        val combo = MenuCombo.of(PAD_L1, PAD_R1)
        assertEquals(listOf(MenuEvent.Recorded(combo)), taken())
        assertEquals("L1 + R1", combo.label)
        tap.onReport(xA)
        assertEquals("back to normal", listOf(press(KeyEvent.KEYCODE_DPAD_CENTER)), taken())
    }

    @Test fun aSinglePaddleCanOpenTheMenuUnseenByTheGame() {
        val tap = tap(FlydigiDecoder())
        val paddle = flydigi(13 to 0x04)
        router.capturing = true
        router.startRecording()
        tap.onReport(paddle)
        tap.onReport(flydigi())
        val combo = (taken().single() as MenuEvent.Recorded).combo
        assertEquals("M1", combo.label)
        router.combo = combo
        router.capturing = false
        tap.onReport(flydigi())
        assertArrayEquals(flydigi(17 to 0), tap.onReport(paddle))
        assertEquals(listOf(MenuEvent.Toggle), taken())
    }

    /** Every combo, on every kind of pad: L1, R1, Select, Start, L3, R3 in turn. */
    @Test fun allPadsReportTheComboButtons() {
        val sw = ByteArray(12).with(0 to 0x30, 7 to 0x08, 8 to 0x80)
        val gip = ByteArray(18).with(0 to 0x20)
        val sony = bytes(1, 0x80, 0x80, 0x80, 0x80, 0x08, 0, 0, 0, 0)
        val pads = listOf(
            XInputDecoder() to listOf(3 to 1, 3 to 2, 2 to 0x20, 2 to 0x10, 2 to 0x40, 2 to 0x80).map { xIdle.with(it) },
            XboxOneDecoder() to listOf(5 to 0x10, 5 to 0x20, 4 to 8, 4 to 4, 5 to 0x40, 5 to 0x80).map { gip.with(it) },
            FlydigiDecoder() to listOf(12 to 4, 12 to 8, 11 to 0x40, 12 to 2, 12 to 0x40, 12 to 0x80).map { flydigi(it) },
            SwitchProDecoder() to listOf(5 to 0x40, 3 to 0x40, 4 to 1, 4 to 2, 4 to 8, 4 to 4).map { sw.with(it) },
            HidDecoder.from(ds4, 0x054C)!! to listOf(6 to 1, 6 to 2, 6 to 0x10, 6 to 0x20, 6 to 0x40, 6 to 0x80).map { sony.with(it) },
        )
        val wanted = listOf(PAD_L1, PAD_R1, PAD_SELECT, PAD_START, PAD_L3, PAD_R3).map { 1 shl it }
        for ((d, reports) in pads) {
            assertEquals(d.javaClass.simpleName, wanted, reports.map { d.decode(it)!!.buttons })
        }
    }

    @Test fun comboGoesToTheGameWhenTriremeIsNotInFront() {
        router.present = false
        assertArrayEquals(xCombo, tap().onReport(xCombo))
        assertEquals(emptyList<MenuEvent>(), taken())
    }

    @Test fun openMenuTakesTheInputAndTheHostSeesItReleased() {
        val tap = tap()
        router.capturing = true
        assertArrayEquals(xIdle, tap.onReport(xRight))
        assertArrayEquals(xIdle, tap.onReport(xA))
        val right = KeyEvent.KEYCODE_DPAD_RIGHT
        val ok = KeyEvent.KEYCODE_DPAD_CENTER
        assertEquals(listOf(press(right), release(right), press(ok)), taken())
    }

    @Test fun heldInputIsReleasedOnTheHostAsSoonAsTheMenuOpens() {
        val tap = tap()
        tap.onReport(xRight)
        router.capturing = true // opened with the remote; the pad itself sends nothing new
        assertArrayEquals(xIdle, tap.nextForHost())
        assertNull(tap.nextForHost())
        tap.onReport(xIdle)
        assertEquals("held since before the menu: not a press in it", emptyList<MenuEvent>(), taken())
    }

    @Test fun buttonThatClosedTheMenuDoesNotReachTheGame() {
        val tap = tap()
        router.capturing = true
        tap.onReport(xCombo)
        router.capturing = false
        assertArrayEquals(xIdle, tap.onReport(xCombo))
        assertArrayEquals(xIdle, tap.onReport(xIdle.with(2 to 0x10)))
        tap.onReport(xIdle)
        assertArrayEquals(xA, tap.onReport(xA))
    }

    @Test fun firstPressAfterTheMenuClosesIsNotSwallowed() {
        val tap = tap()
        router.capturing = true
        tap.onReport(xB)
        tap.onReport(xIdle)
        router.capturing = false
        assertArrayEquals(xA, tap.onReport(xA))
    }

    @Test fun frozenXboxInterfaceDoesNotSteerWhileTheVendorOneStreams() {
        val vendor = tap(FlydigiDecoder())
        val xbox = tap()
        router.capturing = true
        vendor.onReport(flydigi())
        xbox.onReport(xA)
        assertEquals(emptyList<MenuEvent>(), taken())
        now += 5000 // the vendor stream stopped: the Xbox interface is all there is
        xbox.onReport(xIdle)
        xbox.onReport(xB)
        assertEquals(listOf(press(KeyEvent.KEYCODE_BACK)), taken())
    }

    // --- reading while no host program is ---

    @Test fun repliesReadWhileTheHostWasNotListeningAreKeptInOrder() {
        val tap = tap()
        val a = bytes(1, 3, 6)
        val b = bytes(8, 0x80)
        tap.onIdleReport(a)
        tap.onIdleReport(xA)
        tap.onIdleReport(b)
        tap.onIdleReport(xRight)
        assertArrayEquals(a, tap.nextForHost())
        assertArrayEquals(b, tap.nextForHost())
        assertArrayEquals("only the newest state", xRight, tap.nextForHost())
        assertNull(tap.nextForHost())
    }

    @Test fun staleStateIsDroppedOnceANewerReportArrives() {
        val tap = tap()
        tap.onIdleReport(xA)
        tap.onReport(xIdle)
        assertNull(tap.nextForHost())
    }

    // --- report layouts ---

    @Test fun stickNavigatesOnceUntilLetGo() {
        val d = XInputDecoder()
        fun stick(x: Int, y: Int) =
            d.decode(xIdle.with(6 to x, 7 to (x shr 8), 8 to y, 9 to (y shr 8)))!!.keys
        assertEquals(emptySet<Int>(), stick(10000, 0))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_RIGHT), stick(25000, 0))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_RIGHT), stick(18000, 24000))
        assertEquals("up is positive on the wire", setOf(KeyEvent.KEYCODE_DPAD_UP), stick(0, 30000))
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_DOWN), stick(0, -30000))
        assertEquals(emptySet<Int>(), stick(0, 0))
    }

    private fun flydigi(vararg at: Pair<Int, Int>): ByteArray {
        val r = ByteArray(32).with(0 to 0x5A, 1 to 0xA5, 2 to 0xEF, 17 to 9, 28 to 16).with(*at)
        r[31] = (2..30).sumOf { r[it].toInt() and 0xff }.toByte()
        return r
    }

    @Test fun flydigiButtonsAndNeutral() {
        val d = FlydigiDecoder()
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_DOWN), d.decode(flydigi(11 to 0x04))!!.keys)
        assertEquals(true, startSelect(d.decode(flydigi(11 to 0x40, 12 to 0x02))))
        val out = d.neutral(flydigi(11 to 0x14, 4 to 0x70, 15 to 0xFF))
        assertArrayEquals("checksum redone, gravity kept", flydigi(17 to 0), out)
        assertNull("replies aren't input", d.decode(ByteArray(32).with(0 to 0x5A, 1 to 0xA5, 2 to 1)))
    }

    @Test fun switchProNeutralIsCentred() {
        val d = SwitchProDecoder()
        val r = ByteArray(64).with(0 to 0x30, 3 to 0x08, 4 to 0x81, 6 to 0xFF, 7 to 0x0F, 8 to 0x80)
        val s = d.decode(r)!!
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_RIGHT), s.keys)
        assertEquals(InputState(), d.decode(d.neutral(r)))
    }

    @Test fun xboxOneCombo() {
        val r = ByteArray(18).with(0 to 0x20, 3 to 14, 4 to 0x0C)
        val d = XboxOneDecoder()
        assertEquals(true, startSelect(d.decode(r)))
        assertEquals(InputState(), d.decode(d.neutral(r)))
    }

    /** The boot keyboard descriptor from the USB HID specification, appendix B.1. */
    private val keyboard = hexBytes(
        "05 01 09 06 A1 01 05 07 19 E0 29 E7 15 00 25 01 75 01 95 08 81 02 95 01 75 08 81 01 " +
            "95 05 75 01 05 08 19 01 29 05 91 02 95 01 75 03 91 01 95 06 75 08 15 00 25 65 " +
            "05 07 19 00 29 65 81 00 C0",
    )

    @Test fun keyboardDrivesTheMenu() {
        val d = HidDecoder.from(keyboard, 0x1234)!!
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_UP), d.decode(bytes(0, 0, 0x52, 0, 0, 0, 0, 0))!!.keys)
        val shiftA = d.decode(bytes(0x02, 0, 0x04, 0, 0, 0, 0, 0))!!
        assertEquals(setOf(KeyEvent.KEYCODE_A), shiftA.keys)
        assertEquals(true, shiftA.shift)
        assertEquals(true, d.decode(bytes(0, 0, 0x65, 0, 0, 0, 0, 0))!!.menuKey)
        assertArrayEquals(ByteArray(8), d.neutral(bytes(0x02, 0, 0x04, 5, 0, 0, 0, 0)))
        assertEquals(InputState(), d.decode(ByteArray(8)))
    }

    /** The boot mouse descriptor (appendix B.2) with a wheel added. */
    private val mouse = hexBytes(
        "05 01 09 02 A1 01 09 01 A1 00 05 09 19 01 29 03 15 00 25 01 95 03 75 01 81 02 " +
            "95 01 75 05 81 01 05 01 09 30 09 31 09 38 15 81 25 7F 75 08 95 03 81 06 C0 C0",
    )

    @Test fun mouseWheelAndButtonsDriveTheMenu() {
        val tap = tap(HidDecoder.from(mouse, 0x1234)!!)
        tap.onReport(bytes(1, 5, 5, 0)) // dragging in the game
        router.capturing = true
        assertArrayEquals("the drag ends", ByteArray(4), tap.nextForHost())
        assertArrayEquals(ByteArray(4), tap.onReport(bytes(0, 9, 9, 0xFF)))
        val down = KeyEvent.KEYCODE_DPAD_DOWN
        assertEquals(listOf(press(down), release(down)), taken())
        tap.onReport(bytes(2, 0, 0, 0))
        assertEquals(listOf(press(KeyEvent.KEYCODE_BACK)), taken())
    }

    /** The start of a DualShock 4's: report 1, two sticks, hat, 14 buttons, counter, triggers. */
    private val ds4 = hexBytes(
        "05 01 09 05 A1 01 85 01 09 30 09 31 09 32 09 35 15 00 26 FF 00 75 08 95 04 81 02 " +
            "09 39 15 00 25 07 35 00 46 3B 01 65 14 75 04 95 01 81 42 65 00 " +
            "05 09 19 01 29 0E 15 00 25 01 75 01 95 0E 81 02 " +
            "06 00 FF 09 20 75 06 95 01 15 00 25 7F 81 02 " +
            "05 01 09 33 09 34 15 00 26 FF 00 75 08 95 02 81 02 C0",
    )

    @Test fun dualShock4() {
        val d = HidDecoder.from(ds4, 0x054C)!!
        val idle = bytes(1, 0x80, 0x80, 0x80, 0x80, 0x08, 0, 0xA8, 0, 0)
        assertEquals(InputState(), d.decode(idle))
        // Cross + hat right.
        val s = d.decode(idle.with(5 to 0x22))!!
        assertEquals(setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_RIGHT), s.keys)
        assertEquals(true, startSelect(d.decode(idle.with(6 to 0x30))))
        assertArrayEquals(
            "sticks centred, triggers up, counter untouched",
            idle, d.neutral(idle.with(1 to 0, 3 to 0xFF, 5 to 0x22, 6 to 0x31, 8 to 0xFF, 9 to 0x40)),
        )
        assertNull("another report id", d.decode(idle.with(0 to 5)))
    }

    @Test fun onlyInterfacesTheMenuUnderstandsAreRead() {
        val none = { null as ByteArray? }
        assertNull("Bluetooth dongle", reportDecoderFor(0x2357, 0x0604, 0xE0, 1, 1, none))
        assertNotNull(reportDecoderFor(0x045E, 0x028E, 0xFF, 0x5D, 1, none))
        val vendor = bytes(0x06, 0xA0, 0xFF, 0x09, 0x01)
        assertEquals(true, reportDecoderFor(0x37D7, 0x2401, 3, 0, 0) { vendor } is FlydigiDecoder)
        assertNull("some other vendor-only HID", reportDecoderFor(0x1234, 1, 3, 0, 0) { vendor })
        assertNull("truncated", HidDecoder.from(keyboard.copyOf(9), 0))
    }
}
