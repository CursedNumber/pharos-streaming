// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PadSilenceWatchTest {
    private val watch = PadSilenceWatch()
    private val ep = 2

    private fun frame(vararg b: Int) = ByteArray(32).also { a -> b.forEachIndexed { i, v -> a[i] = v.toByte() } }
    private fun stream(n: Int) = repeat(n) { watch.onReport(ep, frame(0x5A, 0xA5, 0xEF), 32) }
    private fun slicesUntilDead(max: Int = 1000) = (1..max).firstOrNull { watch.onSilentSlice(ep) }

    @Test fun streamingPadThatStopsIsDeadAfter300ms() {
        stream(500)
        assertEquals(6, slicesUntilDead())
        assertEquals("reported once", null, slicesUntilDead())
    }

    @Test fun shortGapsAreFine() {
        stream(500)
        repeat(100) {
            repeat(5) { assertFalse(watch.onSilentSlice(ep)) }
            stream(1)
        }
    }

    @Test fun ordinaryIdleControllersNeverTrigger() {
        repeat(5000) { watch.onReport(ep, frame(0x00, 0x14, 0x01), 20) }
        assertEquals(null, slicesUntilDead())
    }

    @Test fun otherEndpointsStayQuietWithoutTriggering() {
        stream(500)
        repeat(1000) { assertFalse(watch.onSilentSlice(1)) }
    }

    @Test fun releaseByTheHostDisarmsUntilItStreamsAgain() {
        stream(500)
        watch.onHostWrite(frame(0x5A, 0xA5, 0x1C, 23, 0))
        assertEquals(null, slicesUntilDead())
        watch.onHostWrite(frame(0x5A, 0xA5, 0x1C, 23, 1))
        stream(500)
        assertTrue(slicesUntilDead() == 6)
    }

    @Test fun heartbeatAndRumbleDoNotDisarm() {
        stream(500)
        watch.onHostWrite(frame(0x5A, 0xA5, 0x1C, 23, 1))
        watch.onHostWrite(PadSilenceWatch.GET_INFO)
        assertEquals(6, slicesUntilDead())
    }
}
