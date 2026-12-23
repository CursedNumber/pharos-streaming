// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

/**
 * Notices when a Flydigi pad that was streaming input goes silent with its USB
 * device still present (seen on the X90J, 2026-12-23).
 *
 * The host only hears about changes, so a pad that dies mid-push leaves the game
 * holding the last stick position. An idle controller is normally
 * indistinguishable from a dead one, but a Flydigi V2 pad that a host program has
 * *acquired* sends a `0xEF` report every few ms whether or not it is touched
 * (longest gap measured: 60 ms), so silence there means trouble. Every other
 * device, and a pad nobody acquired, never arms this.
 */
class PadSilenceWatch {
    private var streamEp = -1
    private var reports = 0
    private var silentSlices = 0

    /** An IN report arrived on [ep]. */
    @Synchronized
    fun onReport(ep: Int, data: ByteArray, len: Int) {
        if (len < 3 || !isFrame(data) || data[2] != INPUT_REPORT) return
        if (streamEp != ep) {
            streamEp = ep
            reports = 0
        }
        if (reports < ARM_AFTER) reports++
        silentSlices = 0
    }

    /** The host is about to write [data]. Releasing the pad stops the stream on
     *  purpose (a game exiting does it), so wait for a new stream after that. */
    @Synchronized
    fun onHostWrite(data: ByteArray) {
        if (data.size >= 5 && isFrame(data) && data[2] == CMD_ACQUIRE && data[4] == 0.toByte()) {
            reports = 0
            silentSlices = 0
        }
    }

    /** A read on [ep] waited [READ_SLICE_MS] in vain. True once, when the pad is
     *  to be treated as dead. */
    @Synchronized
    fun onSilentSlice(ep: Int): Boolean {
        if (ep != streamEp || reports < ARM_AFTER) return false
        if (++silentSlices * READ_SLICE_MS < SILENCE_MS) return false
        reports = 0
        return true
    }

    companion object {
        /** How long one interrupt read waits before re-pending. */
        const val READ_SLICE_MS = 50
        const val SILENCE_MS = 300
        private const val ARM_AFTER = 100
        private const val INPUT_REPORT = 0xEF.toByte()
        private const val CMD_ACQUIRE: Byte = 0x1C

        /** Flydigi "get info" request: any live pad answers it, acquired or not.
         *  31 bytes, as the host's hidraw writes arrive. */
        val GET_INFO: ByteArray = byteArrayOf(0x5A, 0xA5.toByte(), 0x01, 0x02, 0x03).copyOf(31)

        fun isFrame(d: ByteArray) = d.size >= 2 && d[0] == 0x5A.toByte() && d[1] == 0xA5.toByte()
    }
}
