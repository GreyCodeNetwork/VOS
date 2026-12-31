package io.greycode.vos.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MinimizeGestureTest {
    @Test fun triggersOnThreeFingerSwipeDownInTopZone() {
        val g = MinimizeGesture(density = 1f)
        val w = 1080
        val h = 2400

        assertEquals(MinimizeGesture.Turn.WAIT, g.see(floatArrayOf(200f), floatArrayOf(200f), w, h, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.WAIT, g.see(floatArrayOf(200f, 400f), floatArrayOf(200f, 210f), w, h, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.TAKE, g.see(floatArrayOf(200f, 400f, 600f), floatArrayOf(200f, 210f, 205f), w, h, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.HOLD, g.see(floatArrayOf(200f, 400f, 600f), floatArrayOf(220f, 225f, 220f), w, h, fresh = false, lifted = false))
        assertEquals(MinimizeGesture.Turn.OPEN, g.see(floatArrayOf(200f, 400f, 600f), floatArrayOf(260f, 265f, 260f), w, h, fresh = false, lifted = false))
        assertTrue(g.taken)
        assertEquals(MinimizeGesture.Turn.HOLD, g.see(floatArrayOf(200f), floatArrayOf(260f), w, h, fresh = false, lifted = true))
        assertFalse(g.taken)
    }

    @Test fun passesTouchesOutsideTriggerZoneDirectly() {
        val g = MinimizeGesture(density = 1f)
        assertEquals(
            MinimizeGesture.Turn.PASS,
            g.see(floatArrayOf(500f), floatArrayOf(1800f), 1080, 2400, fresh = true, lifted = false),
        )
        assertTrue(g.given)
    }

    @Test fun flushesSingleFingerWhenMovingOrTimedOut() {
        val g = MinimizeGesture(density = 1f)
        assertEquals(MinimizeGesture.Turn.WAIT, g.see(floatArrayOf(200f), floatArrayOf(200f), 1080, 2400, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.GIVE, g.see(floatArrayOf(200f), floatArrayOf(230f), 1080, 2400, fresh = false, lifted = false))

        val g2 = MinimizeGesture(density = 1f)
        assertEquals(MinimizeGesture.Turn.WAIT, g2.see(floatArrayOf(200f), floatArrayOf(200f), 1080, 2400, fresh = true, lifted = false))
        assertTrue(g2.late())
        assertTrue(g2.given)
    }

    @Test fun triggersOnLandscapeThreeFingerSwipeRight() {
        val g = MinimizeGesture(density = 1f)
        val w = 2400
        val h = 1080
        assertEquals(MinimizeGesture.Turn.WAIT, g.see(floatArrayOf(150f), floatArrayOf(300f), w, h, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.WAIT, g.see(floatArrayOf(150f, 160f), floatArrayOf(300f, 500f), w, h, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.TAKE, g.see(floatArrayOf(150f, 160f, 155f), floatArrayOf(300f, 500f, 700f), w, h, fresh = true, lifted = false))
        assertEquals(MinimizeGesture.Turn.OPEN, g.see(floatArrayOf(220f, 225f, 220f), floatArrayOf(300f, 500f, 700f), w, h, fresh = false, lifted = false))
    }
}
