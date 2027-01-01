// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 The Pharos authors

package io.github.cursednumber.trireme

import io.github.cursednumber.trireme.stream.screenTargetH
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenTargetTest {
    @Test
    fun phoneShowsItsOwnHeight() = assertEquals(1220, screenTargetH(2712, 1220, fill = false))

    @Test
    fun fillingAPhoneNeedsMoreLines() = assertEquals(1526, screenTargetH(2712, 1220, fill = true))

    @Test
    fun sixteenByNineIsTheSameEitherWay() {
        assertEquals(1080, screenTargetH(1920, 1080, fill = false))
        assertEquals(1080, screenTargetH(1920, 1080, fill = true))
    }

    @Test
    fun squarerTabletIsLimitedByWidth() = assertEquals(1440, screenTargetH(2560, 1600, fill = false))

    @Test
    fun unknownScreenSetsNoLimit() = assertEquals(0, screenTargetH(0, 0, fill = true))
}
