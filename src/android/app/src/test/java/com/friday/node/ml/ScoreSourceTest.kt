package com.friday.node.ml

import org.junit.Assert.assertEquals
import org.junit.Test

class ScoreSourceTest {
    private val now = 1_000_000L

    @Test
    fun freshHubWins() = assertEquals(70 to ScoreSource.HUB, ScoreSource.choose(40, 70, now - 1_000, now, 70, ScoreSource.HUB))

    @Test
    fun staleHubFallsBack() = assertEquals(40 to ScoreSource.DEVICE, ScoreSource.choose(40, 70, now - 121_000, now, 40, ScoreSource.DEVICE))

    @Test
    fun noHubFallsBack() = assertEquals(40 to ScoreSource.DEVICE, ScoreSource.choose(40, null, null, now, null, null))

    @Test
    fun sourceSwitchSmoothsOnce() {
        assertEquals(50 to ScoreSource.HUB, ScoreSource.choose(40, 60, now, now, 40, ScoreSource.DEVICE))
        assertEquals(60 to ScoreSource.HUB, ScoreSource.choose(40, 60, now, now, 50, ScoreSource.HUB))
    }
}
