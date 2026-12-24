// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme.stream

/// What reached the screen. [shownFps] covers the last ~1s; the rest covers the
/// last [spanSec] seconds (up to 60), so a brief hitch stays readable on the HUD.
///
/// A skip is a picture that stayed up well past its turn. Each one is charged to
/// the first stage where the delay is visible:
///  - [late]: the next frame's data reached the decoder late (host, network, or
///    this app's receive path)
///  - [decode]: data was on time, but the decoder handed the frame back late
///  - [sync]: both were on time; the frame just missed its screen refresh
data class PacingStats(
    val shownFps: Float,
    val spanSec: Int,
    val late: Int,
    val decode: Int,
    val sync: Int,
    val longestMs: Float,
) {
    val skips: Int get() = late + decode + sync

    override fun toString(): String =
        "shown: ${"%.1f".format(shownFps)} fps; last ${spanSec}s: skips=$skips " +
            "(late=$late decode=$decode sync=$sync) longest=${"%.0f".format(longestMs)}ms"
}

/// Turns per-frame timestamps into [PacingStats]. Frames-per-second counters hide
/// judder: 60 frames can be released in a second while some are never shown and
/// others stay up for two refreshes. This works from on-screen times instead.
///
/// [onArrived], [onReleased] and [closeWindow] run on the decode thread, [onShown]
/// on the rendered-frame callback thread, hence the lock.
class FramePacing(refreshHz: Float) {
    private class Frame(val ptsUs: Long, val arrivalGapNs: Long, val releaseGapNs: Long)
    private class Second(
        val late: Int, val decode: Int, val sync: Int, val longestNs: Long,
    )

    private val refreshNs = (1e9 / (if (refreshHz > 0f) refreshHz else 60f)).toLong()
    // The gap we expect between pictures: the stream's own cadence, never finer than
    // the panel can show. Keeps a steady 30 fps stream from counting as all skips.
    // 0 until one full window has measured it; nothing is judged before then.
    private var expectedNs = 0L

    private val pending = ArrayDeque<Frame>() // released, on-screen time not known yet
    private var arrivalGapNs = 0L // longest since the last release
    private var arrivals = 0
    private var lastReleaseNs = 0L
    private var lastShownNs = 0L
    private var everShown = false

    private var windowStartNs = 0L
    private var shown = 0
    private var late = 0
    private var decode = 0
    private var sync = 0
    private var longestNs = 0L
    private val history = ArrayDeque<Second>()

    /// The decode loop only collects output after taking in a new unit, so a late
    /// arrival delays the release that follows it, whichever frame that releases.
    /// That is why gaps are charged to the next release, not to their own frame.
    @Synchronized
    fun onArrived(gapNs: Long) {
        arrivals++
        arrivalGapNs = maxOf(arrivalGapNs, gapNs)
    }

    @Synchronized
    fun onReleased(ptsUs: Long, nowNs: Long) {
        val releaseGap = if (lastReleaseNs == 0L) 0L else nowNs - lastReleaseNs
        lastReleaseNs = nowNs
        pending.addLast(Frame(ptsUs, arrivalGapNs, releaseGap))
        arrivalGapNs = 0L
        // Bounded even if the platform never reports rendered frames.
        while (pending.size > MAX_PENDING) pending.removeFirst()
    }

    @Synchronized
    fun onShown(ptsUs: Long, shownNs: Long) {
        // Frames released before this one but never reported were replaced before
        // they were shown; their delays explain this gap as much as its own.
        var arrivalGap = 0L
        var releaseGap = 0L
        while (pending.isNotEmpty() && pending.first().ptsUs <= ptsUs) {
            val f = pending.removeFirst()
            arrivalGap = maxOf(arrivalGap, f.arrivalGapNs)
            releaseGap = maxOf(releaseGap, f.releaseGapNs)
        }
        everShown = true
        shown++
        val gap = shownNs - lastShownNs
        val first = lastShownNs == 0L
        lastShownNs = shownNs
        if (first || gap <= 0L || expectedNs == 0L) return
        longestNs = maxOf(longestNs, gap)
        val limit = expectedNs * 3 / 2
        if (gap <= limit) return
        when {
            arrivalGap > limit -> late++
            releaseGap > limit -> decode++
            else -> sync++
        }
    }

    /// Close the ~1s window. Null until any frame has been reported as shown.
    @Synchronized
    fun closeWindow(nowNs: Long): PacingStats? {
        val elapsed = nowNs - windowStartNs
        val fps = if (windowStartNs == 0L || elapsed <= 0L) 0f else shown * 1e9f / elapsed
        if (windowStartNs != 0L && arrivals > 0) {
            expectedNs = maxOf(refreshNs, elapsed / arrivals)
        }
        history.addLast(Second(late, decode, sync, longestNs))
        while (history.size > HISTORY_SEC) history.removeFirst()
        windowStartNs = nowNs
        arrivals = 0
        shown = 0
        late = 0
        decode = 0
        sync = 0
        longestNs = 0L
        if (!everShown || fps == 0f && history.size == 1) return null
        return PacingStats(
            shownFps = fps,
            spanSec = history.size,
            late = history.sumOf { it.late },
            decode = history.sumOf { it.decode },
            sync = history.sumOf { it.sync },
            longestMs = history.maxOf { it.longestNs } / 1e6f,
        )
    }

    private companion object {
        const val MAX_PENDING = 64
        const val HISTORY_SEC = 60
    }
}
