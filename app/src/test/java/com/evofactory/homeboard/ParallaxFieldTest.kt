package com.evofactory.homeboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallaxFieldTest {
    private val cameras = (1..8).map { Camera.withAddresses(name = "Camera $it", url = "rtsp://cam$it/main", substreamUrl = "rtsp://cam$it/sub") }

    /** Ten minutes at 10 frames a second, checking after each one */
    private fun run(budget: Int, check: (ParallaxField, Long) -> Unit) {
        val field = ParallaxField(cameras, 1920f, 1080f, budget, log = {})
        var now = 1_000_000_000_000L
        field.start(now)
        repeat(6_000) {
            now += 100_000_000L
            field.tick(now)
            check(field, now)
        }
    }

    @Test
    fun oneDecoderGoesToTheNearestPlane() {
        var handovers = 0
        var last: Floater? = null
        run(budget = 1) { field, now ->
            val live = field.floaters.filter { it.live }
            val wanting = field.floaters.filter { it.soon(now) }
            assertTrue(live.size <= 1)
            if (wanting.isNotEmpty()) {
                assertEquals(1, live.size)
                assertEquals(wanting.maxOf { it.depth }, live.single().depth)
            }
            if (live.singleOrNull() != last) handovers++
            last = live.singleOrNull()
        }
        // Not taking turns within a plane: a few hundred handovers at most in ten minutes
        assertTrue("$handovers handovers", handovers < 300)
    }

    @Test
    fun tilesOfOnePlaneKeepTheirDistance() {
        run(budget = 8) { field, now ->
            val shown = field.floaters.filter { it.flying(now) }
            for (a in shown) for (b in shown) {
                if (a === b || a.depth != b.depth) continue
                val dx = maxOf(b.x - (a.x + a.width(1920f)), a.x - (b.x + b.width(1920f)))
                val at = a.top(now, 1920f, 1080f)
                val bt = b.top(now, 1920f, 1080f)
                val dy = maxOf(bt - (at + a.height(1920f)), at - (bt + b.height(1920f)))
                // Clear of each other by the gap one way or the other (a pixel of rounding allowed)
                assertTrue("${a.camera.name} and ${b.camera.name} at depth ${a.depth}: $dx, $dy", dx >= field.gap - 1 || dy >= field.gap - 1)
            }
        }
    }

    @Test
    fun startsBlackThenRisesOneByOne() {
        val field = ParallaxField(cameras, 1920f, 1080f, 8, log = {})
        val start = 1_000_000_000_000L
        field.start(start)
        var now = start
        val firstSeen = HashMap<Floater, Long>()
        while (now < start + 20_000_000_000L) {
            now += 100_000_000L
            field.tick(now)
            field.floaters.filter { it.flying(now) }.forEach { firstSeen.putIfAbsent(it, now) }
        }
        val entries = firstSeen.values.sorted()
        assertTrue(entries.first() >= start + 2_000_000_000L)
        // One after the other, never all at once
        assertTrue(entries.zipWithNext().all { (a, b) -> b - a >= 500_000_000L })
        field.floaters.filter { it.inFlight }.forEach { assertTrue(it.x >= 0f && it.x + it.width(1920f) <= 1920f) }
    }

    @Test
    fun theScreenNeverEmpties() {
        var least = Int.MAX_VALUE
        run(budget = 8) { field, now ->
            // Once every plane has had time to fill
            if (now > 1_000_000_000_000L + 90_000_000_000L) least = minOf(least, field.floaters.count { it.flying(now) })
        }
        assertTrue("as few as $least on screen", least >= 4)
    }

    @Test
    fun neverMoreThanTheDecoders() {
        run(budget = 2) { field, _ -> assertTrue(field.floaters.count { it.live } <= 2) }
    }

    @Test
    fun enoughDecodersKeepsEveryPlayerOpen() {
        run(budget = 8) { field, _ -> assertTrue(field.floaters.all { it.live }) }
    }
}
