package io.greycode.vos.ui

/**
 * Pure Kotlin three-finger swipe-to-minimize gesture state machine, adapted from Droidmony's
 * `Swipe.kt` (no Android classes so it can be unit tested).
 *
 * - Portrait: swipe DOWN starting in the top 40% of the screen.
 * - Landscape: swipe RIGHT starting in the left 40% of the screen.
 * - Buffers 1–2 fingers for up to [PATIENCE_MS] (90 ms) so when three fingers land together and
 *   swipe, the guest never sees the touch (no accidental taps, scrolls, or stuck pointers).
 */
class MinimizeGesture(private val density: Float) {
    enum class Turn {
        /** Forward event directly to the guest. */
        PASS,
        /** Buffer event briefly; more fingers may land within [PATIENCE_MS]. */
        WAIT,
        /** Not a minimize gesture; flush buffered events to the guest and continue forwarding. */
        GIVE,
        /** Three fingers landed in the trigger zone; hold further events while watching motion. */
        TAKE,
        /** Still watching / consuming the taken gesture. */
        HOLD,
        /** Minimize triggered! Consume the rest of the gesture until all fingers lift. */
        OPEN,
        /** Gesture abandoned (moved wrong way / sideways / too far); cancel or replay to guest. */
        BACK,
    }

    private var startX = FloatArray(0)
    private var startY = FloatArray(0)
    private var waiting = false
    private var watching = false
    private var held = false
    private var maxAlong = 0f
    private var prevCount = 0

    var taken: Boolean = false
        private set
    var given: Boolean = true
        private set

    /**
     * Evaluates a pointer snapshot.
     * - [fresh]: a pointer went down or up on this event.
     * - [lifted]: the final pointer lifted (`ACTION_UP` or `ACTION_CANCEL`).
     */
    fun see(
        px: FloatArray,
        py: FloatArray,
        width: Int,
        height: Int,
        fresh: Boolean,
        lifted: Boolean,
    ): Turn {
        val first = fresh && !lifted && px.size == 1
        val came = first || px.size > prevCount
        prevCount = when {
            lifted -> 0
            fresh && !came -> (px.size - 1).coerceAtLeast(0)
            else -> px.size
        }

        if (first) {
            taken = false
            held = false
            waiting = false
        }
        if (taken) {
            if (lifted) {
                taken = false
                watching = false
            }
            return Turn.HOLD
        }

        val wide = width > height
        val inZone = if (wide) {
            px.all { it < width * TRIGGER_FRACTION }
        } else {
            py.all { it < height * TRIGGER_FRACTION }
        }

        if (fresh || lifted) {
            if (held) {
                held = false
                watching = false
                given = true
                return Turn.BACK
            }
            if (first) {
                watching = false
                waiting = inZone
                given = !inZone
                startX = px.copyOf()
                startY = py.copyOf()
                return if (inZone) Turn.WAIT else Turn.PASS
            }
            if (waiting && (!came || lifted || !inZone)) {
                return give()
            }
            startX = px.copyOf()
            startY = py.copyOf()
            if (waiting && px.size == 2) return Turn.WAIT
            waiting = false
            watching = came && !lifted && px.size == 3 && inZone
            maxAlong = 0f
            held = watching
            return if (held) Turn.TAKE else Turn.PASS
        }

        if (waiting) {
            val slop = (if (px.size == 1) 8f else 24f) * density
            val moved = px.indices.any { i ->
                if (i >= startX.size || i >= startY.size) return@any false
                val dx = px[i] - startX[i]
                val dy = py[i] - startY[i]
                dx * dx + dy * dy > slop * slop
            }
            return if (moved) give() else Turn.WAIT
        }

        if (!watching || px.size != 3 || startX.size < 3 || startY.size < 3) return Turn.PASS

        var most = 0f
        var least = Float.MAX_VALUE
        var aside = 0f
        var back = 0f
        for (i in 0..2) {
            val along = if (wide) px[i] - startX[i] else py[i] - startY[i]
            val across = if (wide) py[i] - startY[i] else px[i] - startX[i]
            most = maxOf(most, along)
            least = minOf(least, along)
            back = maxOf(back, -along)
            aside = maxOf(aside, if (across < 0f) -across else across)
        }
        maxAlong = most

        if (least >= 28f * density && most >= 40f * density && aside <= most * 0.7f) {
            taken = true
            watching = false
            held = false
            return Turn.OPEN
        }
        if (!held) return Turn.PASS
        if (back > 16f * density || (aside > 24f * density && aside > most * 0.7f) || most > 120f * density) {
            held = false
            watching = false
            given = true
            return Turn.BACK
        }
        return Turn.HOLD
    }

    private fun give(): Turn {
        waiting = false
        given = true
        return Turn.GIVE
    }

    /** Called [PATIENCE_MS] after WAIT; returns true if buffered touches should now be flushed. */
    fun late(): Boolean = waiting && give() == Turn.GIVE

    /** Called briefly after TAKE; three stationary fingers belong to the guest. */
    fun still(): Boolean {
        if (!held || maxAlong > 6f * density) return false
        held = false
        given = true
        return true
    }

    companion object {
        const val PATIENCE_MS = 90L
        private const val TRIGGER_FRACTION = 0.4f
    }
}
