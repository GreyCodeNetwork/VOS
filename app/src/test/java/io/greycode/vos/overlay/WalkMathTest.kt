package io.greycode.vos.overlay

import androidx.compose.ui.geometry.Offset
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WalkMathTest {
    @Test
    fun stickIsZeroNearTheCenterAndNeverLongerThanOne() {
        assertEquals(Offset.Zero, WalkMath.stick(2f, 2f, 100f))
        assertEquals(0.5f, WalkMath.stick(50f, 0f, 100f).x, 0.001f)
        assertEquals(1f, WalkMath.stick(300f, 400f, 100f).getDistance(), 0.001f)
        assertEquals(Offset.Zero, WalkMath.stick(10f, 10f, 0f))
    }

    @Test
    fun pushingUpWalksNorthAndRightWalksEast() {
        val (north, sameLng) = WalkMath.step(35.0, 139.0, Offset(0f, -1f), WalkSpeed.Walk, 10.0)
        assertEquals(14.0 / 111_320.0, north - 35.0, 1e-9)
        assertEquals(139.0, sameLng, 1e-9)
        val (sameLat, east) = WalkMath.step(35.0, 139.0, Offset(1f, 0f), WalkSpeed.Walk, 10.0)
        assertEquals(35.0, sameLat, 1e-9)
        assertTrue(east > 139.0)
    }

    @Test
    fun crossingTheDateLineComesOutOnTheOtherSide() {
        val (_, lng) = WalkMath.move(0.0, 179.9999, 0.0, 100.0)
        assertTrue(lng in -180.0..-179.99, "lng was $lng")
    }
}
