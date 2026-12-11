package com.lucrativeworm.seekframe.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class SpreadApartTest {
    private fun check(expected: List<Float>, actual: List<Float>) =
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, 0.001f) }

    @Test fun leavesWellSpacedPositionsAlone() =
        check(listOf(0f, 50f, 100f), spreadApart(listOf(0f, 50f, 100f), 20f, 0f, 200f))

    @Test fun pushesCrowdedOnesDown() =
        check(listOf(0f, 20f, 40f, 100f), spreadApart(listOf(0f, 5f, 10f, 100f), 20f, 0f, 200f))

    @Test fun pushesBackUpFromTheBottom() =
        check(listOf(0f, 160f, 180f, 200f), spreadApart(listOf(0f, 195f, 198f, 200f), 20f, 0f, 200f))

    @Test fun spacesEvenlyWhenTooManyToFit() =
        check(listOf(0f, 10f, 20f), spreadApart(listOf(0f, 1f, 2f), 50f, 0f, 20f))

    @Test fun keepsEveryPosition() =
        assertEquals(12, spreadApart(List(12) { it * 1f }, 22f, 0f, 1000f).size)
}
