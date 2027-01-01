// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme.stream

/**
 * How many lines of a 16:9 stream a landscape [width]x[height] screen can show: all of it
 * inside the screen, or, when [fill] zooms it to the full width, the taller picture that
 * runs off the top and bottom. Even, as encoders need. 0 (no limit) if the size is unknown.
 * A wider stream needs fewer lines than this, so assuming 16:9 never costs sharpness.
 */
internal fun screenTargetH(width: Int, height: Int, fill: Boolean): Int {
    if (width <= 0 || height <= 0) return 0
    val fullWidth = (width * 9 + 15) / 16
    val lines = if (fill) fullWidth else minOf(height, fullWidth)
    return (lines + 1) / 2 * 2
}
