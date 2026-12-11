package com.meshand.app.domain

import com.meshand.app.domain.model.MeshNode
import com.meshand.app.domain.model.TrailPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant

class TrailOrderTest {
    private val now = Instant.parse("2026-12-11T12:00:00Z")
    private val lon = 44.8

    private fun node(id: Long, lat: Double?, lon: Double? = this.lon, own: Boolean = false) = MeshNode(
        id = id, shortName = "N$id", longName = null, latitude = lat, longitude = lon, altitude = null,
        batteryLevel = null, snr = null, hopsAway = null, lastSeen = now, isOwnNode = own,
    )

    /** Points 1 min apart, ending a minute before now. */
    private fun trail(vararg points: Pair<Double, Double>) = points.mapIndexed { i, (lat, lon) ->
        TrailPoint(lat, lon, null, now.minusSeconds(60L * (points.size - i)))
    }

    private fun ids(riders: List<TrailOrder.Rider>) = riders.map { it.node.id }

    @Test
    fun `straight trail - ahead first, then behind`() {
        val me = node(1, 41.010, own = true)
        val nodes = listOf(
            me,
            node(2, 41.005), // on the path I rode → behind
            node(3, 41.015), // no trail, in front along my heading → ahead
            node(4, 41.020), // its trail passes where I am → ahead, further
        )
        val trails = mapOf(
            1L to trail(41.000 to lon, 41.005 to lon, 41.010 to lon),
            4L to trail(41.000 to lon, 41.010 to lon, 41.020 to lon),
        )
        val result = TrailOrder.order(nodes, trails, now)
        assertEquals(listOf(4L, 3L), ids(result.ahead))
        assertEquals(listOf(2L), ids(result.behind))
        assertTrue(result.unplaced.isEmpty())
        assertEquals(0.0, result.headingDegrees!!, 1.0) // north
        assertEquals(-556.0, result.behind.single().gapMeters!!, 5.0)
        assertEquals(1112.0, result.ahead.first().gapMeters!!, 5.0)
        assertEquals(1112.0, result.ahead.first().distanceMeters!!, 5.0)
    }

    @Test
    fun `switchback - trail match beats heading`() {
        // North, a short step east, then back south: I'm now heading south.
        val myTrail = trail(41.000 to lon, 41.010 to lon, 41.010 to lon + 0.0006, 41.006 to lon + 0.0006)
        val me = node(1, 41.006, lon + 0.0006, own = true)
        // South-west of me, so heading alone says "ahead", but it's on the first leg I rode.
        val follower = node(2, 41.003)
        val result = TrailOrder.order(listOf(me, follower), mapOf(1L to myTrail), now)
        assertEquals(180.0, result.headingDegrees!!, 1.0)
        assertEquals(listOf(2L), ids(result.behind))
        assertTrue(result.gapMeters(2) < -1_000)
    }

    @Test
    fun `followers on my path are ordered nearest first`() {
        val me = node(1, 41.010, own = true)
        val nodes = listOf(me, node(2, 41.001), node(3, 41.008), node(4, 41.004))
        val trails = mapOf(1L to trail(41.000 to lon, 41.005 to lon, 41.010 to lon))
        assertEquals(listOf(3L, 4L, 2L), ids(TrailOrder.order(nodes, trails, now).behind))
    }

    @Test
    fun `direction unknown - unmatched riders are unplaced`() {
        val me = node(1, 41.010, own = true)
        val result = TrailOrder.order(listOf(me, node(2, 41.020), node(3, null, null)), emptyMap(), now)
        assertNull(result.headingDegrees)
        assertTrue(result.ahead.isEmpty() && result.behind.isEmpty())
        assertEquals(listOf(2L, 3L), ids(result.unplaced)) // with distance first
        assertNotNull(result.unplaced.first().distanceMeters)
        assertNull(result.unplaced.last().distanceMeters)
    }

    @Test
    fun `my position unknown - everyone unplaced`() {
        val result = TrailOrder.order(listOf(node(1, null, null, own = true), node(2, 41.0)), emptyMap(), now)
        assertEquals(listOf(2L), ids(result.unplaced))
        assertNull(result.unplaced.single().distanceMeters)
    }

    @Test
    fun `no teammates`() {
        assertTrue(TrailOrder.order(listOf(node(1, 41.0, own = true)), emptyMap(), now).isEmpty)
    }

    @Test
    fun `arrows point relative to my direction of travel`() {
        // Heading south (switchback trail); one rider due east, one due south.
        val myTrail = trail(41.000 to lon, 41.010 to lon, 41.010 to lon + 0.0006, 41.006 to lon + 0.0006)
        val me = node(1, 41.006, lon + 0.0006, own = true)
        val east = node(2, 41.006, lon + 0.003)
        val south = node(3, 40.990, lon + 0.0006)
        val result = TrailOrder.order(listOf(me, east, south), mapOf(1L to myTrail), now)
        val heading = result.headingDegrees
        val byId = (result.ahead + result.behind + result.unplaced).associateBy { it.node.id }
        assertEquals(90.0, byId.getValue(2).bearingDegrees!!, 1.0)
        assertEquals(270.0, byId.getValue(2).arrowDegrees(heading)!!, 1.0) // to my left
        assertEquals(0.0, byId.getValue(3).arrowDegrees(heading)!!, 1.0) // straight ahead
        assertEquals(90.0, byId.getValue(2).arrowDegrees(null)!!, 1.0) // north-up fallback
    }

    @Test
    fun `no arrow without a position`() {
        val result = TrailOrder.order(listOf(node(1, 41.0, own = true), node(2, null, null)), emptyMap(), now)
        assertNull(result.unplaced.single().arrowDegrees(null))
    }

    private fun point(lat: Double, secondsAgo: Long) = TrailPoint(lat, lon, null, now.minusSeconds(secondsAgo))

    @Test
    fun `speed from the last positions`() {
        // 0.01° of latitude ≈ 1112 m in 5 min ≈ 13.3 km/h.
        val trail = listOf(point(41.000, 600), point(41.010, 300), point(41.020, 0))
        assertEquals(13.3, TrailOrder.speedKmh(trail, null, now)!!, 0.2)
        // Re-reported at the same spot moments ago: still moving at about the same speed.
        assertEquals(13.3, TrailOrder.speedKmh(trail, now, now)!!, 0.2)
    }

    @Test
    fun `speed spans at least a minute`() {
        // The last step is only 10 s, so the 2-min step before it is included: 2 × 111 m in 130 s.
        val trail = listOf(point(41.000, 130), point(41.001, 10), point(41.002, 0))
        assertEquals(222.4 / 130 * 3.6, TrailOrder.speedKmh(trail, null, now)!!, 0.2)
    }

    @Test
    fun `no speed when unknown or stale`() {
        assertNull(TrailOrder.speedKmh(null, null, now))
        assertNull(TrailOrder.speedKmh(listOf(point(41.0, 0)), null, now)) // one point
        assertNull(TrailOrder.speedKmh(listOf(point(41.0, 1_500), point(41.01, 1_200)), null, now)) // last fix 20 min old
        assertNull(TrailOrder.speedKmh(listOf(point(41.0, 3_000), point(41.01, 0)), null, now)) // 50 min gap
    }

    @Test
    fun `same spot re-reported means stopped`() {
        // Arrived 40 min ago, still re-sending that spot: 0 km/h, even past the 30-min span limit.
        val trail = listOf(point(41.000, 3_000), point(41.010, 2_400))
        assertEquals(0.0, TrailOrder.speedKmh(trail, now.minusSeconds(120), now)!!, 0.0)
        // Arrived 5 min ago, re-reported now.
        val recent = listOf(point(41.000, 600), point(41.010, 300))
        assertEquals(0.0, TrailOrder.speedKmh(recent, now, now)!!, 0.0)
        // Same spot, but its last report is 20 min old: unknown, not stopped.
        val quiet = listOf(point(41.000, 1_800), point(41.010, 1_500))
        assertNull(TrailOrder.speedKmh(quiet, now.minusSeconds(1_200), now))
    }

    @Test
    fun `riders carry their speed and stopped flag`() {
        val me = node(1, 41.030, own = true)
        val trails = mapOf(
            2L to listOf(point(41.000, 600), point(41.010, 300), point(41.020, 0)),
            3L to listOf(point(41.000, 900), point(41.005, 600)),
        )
        val parked = node(3, 41.005).copy(positionReportedAt = now)
        val result = TrailOrder.order(listOf(me, node(2, 41.020), parked), trails, now)
        val byId = (result.ahead + result.behind + result.unplaced).associateBy { it.node.id }
        assertEquals(13.3, byId.getValue(2).speedKmh!!, 0.2)
        assertFalse(byId.getValue(2).isStopped(5))
        assertTrue(byId.getValue(3).isStopped(2))
    }

    @Test
    fun `stopped means at or below the chosen speed, as shown`() {
        fun rider(kmh: Double?) = TrailOrder.Rider(node(2, 41.0), null, null, speedKmh = kmh)
        assertTrue(rider(0.0).isStopped(2))
        assertTrue(rider(2.4).isStopped(2)) // shown as "2 km/h"
        assertFalse(rider(2.5).isStopped(2)) // shown as "3 km/h"
        assertTrue(rider(2.5).isStopped(3))
        assertTrue(rider(4.9).isStopped(5))
        assertFalse(rider(6.0).isStopped(5))
        assertFalse(rider(null).isStopped(5)) // unknown speed is not "stopped"
    }

    @Test
    fun `out of coverage after the threshold without any packet`() {
        val minute = Duration.ofSeconds(60)
        fun rider(heardSecondsAgo: Long?) = TrailOrder.Rider(
            node(2, 41.0).copy(lastSeen = heardSecondsAgo?.let { now.minusSeconds(it) }), null, null,
        )
        assertFalse(rider(30).isOutOfCoverage(now, minute))
        assertFalse(rider(60).isOutOfCoverage(now, minute)) // exactly the threshold: still in
        assertTrue(rider(61).isOutOfCoverage(now, minute))
        assertTrue(rider(null).isOutOfCoverage(now, minute)) // never heard
        assertFalse(rider(250).isOutOfCoverage(now, Duration.ofSeconds(300)))
    }

    private fun TrailOrder.Result.gapMeters(id: Long) =
        (ahead + behind + unplaced).first { it.node.id == id }.gapMeters!!
}
