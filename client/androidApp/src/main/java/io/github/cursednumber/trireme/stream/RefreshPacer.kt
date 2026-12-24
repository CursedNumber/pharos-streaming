// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme.stream

import kotlin.math.abs
import kotlin.math.roundToInt

/// Assigns each decoded frame its own screen refresh.
///
/// Shown the moment they are ready, frames land at a random point in the refresh
/// cycle. When that point sits near the display's cut-off, a millisecond of jitter
/// decides which refresh a frame makes: one picture is held for two refreshes and the
/// next is thrown away, over and over until the PC's and panel's clocks drift apart.
/// Booking consecutive refreshes with some time to spare absorbs that jitter.
///
/// The spare time is kept small: a late frame takes the next free refresh (one hold,
/// which also adds spare time), and once a whole window shows more than
/// [SHED_SPARE] refreshes going unused, one frame is given up to win the delay back.
class RefreshPacer(refreshHz: Float) {
    private var periodNs = periodOf(if (refreshHz > 0f) refreshHz else 60f)
    private var vsyncNs = 0L // any recent refresh; 0 until the first sample
    private var targetNs = 0L // refresh booked for the previous frame

    private var perFrame = 1 // refreshes per frame; 0 = the rates don't divide evenly
    private var windowStartNs = 0L
    private var windowFrames = 0
    private var minSpareNs = Long.MAX_VALUE
    private var spareSumNs = 0L

    /// Mean time frames were held beyond the minimum, over the last window.
    @Volatile var holdMs = 0f
        private set

    @Synchronized
    fun onVsync(atNs: Long, refreshHz: Float) {
        vsyncNs = atNs
        periodNs = periodOf(refreshHz)
    }

    /// The timestamp to release a frame with, or 0 to show it right away (no refresh
    /// timing yet).
    @Synchronized
    fun schedule(nowNs: Long): Long {
        if (vsyncNs == 0L) return 0L
        val earliest = nowNs + periodNs * LEAD_PCT / 100
        val behind = earliest - targetNs
        val step = if (perFrame > 0) perFrame else 1
        var target = nearest(targetNs + step * periodNs)
        when {
            // First frame, or a real pause: start over with half a refresh to spare.
            behind > RESTART_REFRESHES * periodNs || targetNs == 0L -> {
                target = firstFrom(earliest + periodNs / 2)
                resetWindow(nowNs)
            }
            perFrame == 0 -> target = maxOf(firstFrom(earliest + periodNs / 4), targetNs)
            target < earliest - periodNs / 100 -> target = firstFrom(earliest)
        }
        val spare = target - earliest
        minSpareNs = minOf(minSpareNs, spare)
        spareSumNs += spare
        windowFrames++
        if (nowNs - windowStartNs >= WINDOW_NS) {
            val perFrameNow = (nowNs - windowStartNs).toFloat() / windowFrames / periodNs
            val whole = perFrameNow.roundToInt().coerceAtLeast(1)
            perFrame = if (abs(perFrameNow - whole) < 0.15f) whole else 0
            holdMs = spareSumNs / windowFrames / 1e6f
            if (perFrame > 0 && minSpareNs > periodNs * SHED_SPARE) target -= periodNs
            resetWindow(nowNs)
        }
        targetNs = target
        // Aim early in the refresh interval before the target, so timestamp rounding
        // can't push the frame one refresh late (or early).
        return target - periodNs * 8 / 10
    }

    private fun resetWindow(nowNs: Long) {
        windowStartNs = nowNs
        windowFrames = 0
        minSpareNs = Long.MAX_VALUE
        spareSumNs = 0L
    }

    /// The refresh closest to [t]; re-snapping each time keeps rounding from adding up.
    private fun nearest(t: Long): Long = firstFrom(t - periodNs / 2)

    /// The first refresh at or after [t].
    private fun firstFrom(t: Long): Long =
        vsyncNs + Math.floorDiv(t - vsyncNs + periodNs - 1, periodNs) * periodNs

    private companion object {
        fun periodOf(hz: Float): Long = (1e9 / hz).toLong()

        // How far ahead of its refresh a frame must be handed over for the display
        // system to pick it up in time, in percent of a refresh.
        const val LEAD_PCT = 125
        const val RESTART_REFRESHES = 4
        const val SHED_SPARE = 1.25f
        const val WINDOW_NS = 1_000_000_000L
    }
}
