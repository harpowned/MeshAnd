package com.meshand.app.domain

import com.meshand.app.domain.model.MeshNode
import com.meshand.app.domain.model.TrailPoint
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Puts teammates in the order they are strung out along the trail, relative to you (your radio).
 *
 * For each teammate, in this order:
 * 1. **Trail match.** If they are on the path you rode, they are behind you, by the length of your
 *    path from that spot to you. If you are on the path they rode, they are ahead, by the length of
 *    their path from that spot to them. If both match (an out-and-back route, or riding together),
 *    the more recent passage wins. This follows bends and switchbacks.
 * 2. **Heading.** Otherwise (or when the trail gap is shorter than [ON_TRAIL_METERS], where
 *    sparse positions make the trail too coarse), their offset projected on your direction of travel,
 *    taken from your own recent track.
 * 3. Neither works (no position, or you haven't moved yet): unplaced.
 *
 * Pure and unit-tested; distances use a local flat projection, fine over a few tens of km.
 */
object TrailOrder {
    /** Your track must cover at least this much ground to give a direction. */
    const val HEADING_MIN_METERS = 25.0

    /** How far from a path a position may be and still count as "on" it (GPS error + sparse points). */
    const val ON_TRAIL_METERS = 60.0

    data class Rider(
        val node: MeshNode,
        /** Straight-line distance from your radio, if both positions are known. */
        val distanceMeters: Double?,
        /** Along the trail (or your heading): positive ahead of you, negative behind. Null if unplaced. */
        val gapMeters: Double?,
        /** Direction from you to them, degrees clockwise from north, if both positions are known. */
        val bearingDegrees: Double? = null,
        /** Their recent speed from their last positions ([speedKmh]), or null if not known or too old. */
        val speedKmh: Double? = null,
    ) {
        /**
         * Where to point an arrow: relative to your direction of travel (0 = straight ahead) when
         * [headingDegrees] is known, otherwise relative to north.
         */
        fun arrowDegrees(headingDegrees: Double?): Double? =
            bearingDegrees?.let { ((it - (headingDegrees ?: 0.0)) % 360 + 360) % 360 }

        /**
         * Stopped (or nearly): a known speed that, rounded to whole km/h as shown, is at or below
         * [warnAtKmh] (the user's choice, e.g. 2 km/h).
         */
        fun isStopped(warnAtKmh: Int): Boolean = speedKmh != null && speedKmh.roundToInt() <= warnAtKmh

        /** Nothing heard from them (any packet) for more than [threshold], or never. */
        fun isOutOfCoverage(now: Instant, threshold: Duration): Boolean =
            node.lastSeen?.let { Duration.between(it, now) > threshold } ?: true
    }

    data class Result(
        /** Furthest ahead first, so the list reads front to back. */
        val ahead: List<Rider>,
        /** Nearest behind first. */
        val behind: List<Rider>,
        /** Teammates that couldn't be placed (no position, or your direction unknown). */
        val unplaced: List<Rider>,
        /** Your direction of travel, degrees clockwise from north, or null if unknown. */
        val headingDegrees: Double?,
    ) {
        val isEmpty: Boolean get() = ahead.isEmpty() && behind.isEmpty() && unplaced.isEmpty()
    }

    fun order(nodes: List<MeshNode>, trails: Map<Long, List<TrailPoint>>, now: Instant): Result {
        val members = nodes.filterNot { it.isOwnNode }
        val me = nodes.firstOrNull { it.isOwnNode }?.takeIf { it.hasPosition }
        if (me == null) {
            val riders = members.map { Rider(it, null, null, speedKmh = speedKmh(trails[it.id], it.positionReportedAt, now)) }
            return Result(emptyList(), emptyList(), riders.sortedForUnplaced(), null)
        }
        val frame = Frame(me.latitude!!, me.longitude!!)
        val myPath = path(me, trails[me.id], frame, now)
        val myPos = myPath.last()
        val heading = heading(myPath)

        val ahead = ArrayList<Rider>()
        val behind = ArrayList<Rider>()
        val unplaced = ArrayList<Rider>()
        for (node in members) {
            if (!node.hasPosition) {
                unplaced += Rider(node, null, null, speedKmh = speedKmh(trails[node.id], node.positionReportedAt, now))
                continue
            }
            val distance = Geo.distanceMeters(me.latitude, me.longitude, node.latitude!!, node.longitude!!)
            val theirPath = path(node, trails[node.id], frame, now)
            val theirPos = theirPath.last()

            // They are where I was → behind. I am where they were → ahead.
            val onMyPath = match(myPath, theirPos)?.takeIf { it.offTrack <= ON_TRAIL_METERS }
            val onTheirPath = match(theirPath, myPos)?.takeIf { it.offTrack <= ON_TRAIL_METERS }
            val trailGap = when {
                onMyPath != null && onTheirPath != null ->
                    if (onTheirPath.time >= onMyPath.time) onTheirPath.toEnd else -onMyPath.toEnd
                onTheirPath != null -> onTheirPath.toEnd
                onMyPath != null -> -onMyPath.toEnd
                else -> null
            }
            val headingGap = heading?.let { (hx, hy) -> (theirPos.x - myPos.x) * hx + (theirPos.y - myPos.y) * hy }
            val gap = when {
                trailGap != null && (abs(trailGap) >= ON_TRAIL_METERS || headingGap == null) -> trailGap
                headingGap != null -> headingGap
                else -> null
            }
            val bearing = degrees(theirPos.x - myPos.x, theirPos.y - myPos.y)
            val rider = Rider(node, distance, gap, bearing, speedKmh(trails[node.id], node.positionReportedAt, now))
            when {
                gap == null -> unplaced += rider
                gap > 0 -> ahead += rider
                else -> behind += rider
            }
        }
        val headingDegrees = heading?.let { (hx, hy) -> degrees(hx, hy) }
        return Result(
            ahead = ahead.sortedByDescending { it.gapMeters },
            behind = behind.sortedByDescending { it.gapMeters },
            unplaced = unplaced.sortedForUnplaced(),
            headingDegrees = headingDegrees,
        )
    }

    /** A speed over a shorter span is mostly GPS noise. */
    val SPEED_MIN_SPAN: Duration = Duration.ofSeconds(60)

    /** Averaging over longer than this would hide stops and starts. */
    val SPEED_MAX_SPAN: Duration = Duration.ofMinutes(30)

    /**
     * After this long without a new position the rider has probably stopped (a still radio sends
     * rarely) or gone out of range, so the last speed would mislead.
     */
    val SPEED_MAX_AGE: Duration = Duration.ofMinutes(15)

    /**
     * Speed in km/h from a trail (oldest first): path length from the newest point back to the
     * latest point at least [SPEED_MIN_SPAN] older, over the time between them. Null when the trail
     * is too short or the newest report is older than [SPEED_MAX_AGE].
     *
     * The trail only gets a point when the coordinates change, so [reportedAt] (the node's last
     * position report, possibly the same coordinates again) counts as "still there at that time":
     * a rider re-sending one spot for a minute or more is at 0 km/h.
     */
    fun speedKmh(trail: List<TrailPoint>?, reportedAt: Instant?, now: Instant): Double? {
        if (trail.isNullOrEmpty()) return null
        val newest = trail.last()
        val lastReport = if (reportedAt != null && reportedAt > newest.time) reportedAt else newest.time
        if (Duration.between(lastReport, now) > SPEED_MAX_AGE) return null
        // Same spot re-reported for a minute or more: stopped, however long ago they arrived.
        if (Duration.between(newest.time, lastReport) >= SPEED_MIN_SPAN) return 0.0
        val points = if (lastReport > newest.time) trail + newest.copy(time = lastReport) else trail
        val last = points.last()
        var meters = 0.0
        for (i in points.size - 2 downTo 0) {
            val a = points[i]
            val b = points[i + 1]
            meters += Geo.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
            val span = Duration.between(a.time, last.time)
            if (span > SPEED_MAX_SPAN) return null
            if (span >= SPEED_MIN_SPAN) return meters / span.toMillis() * 3_600.0
        }
        return null
    }

    private fun List<Rider>.sortedForUnplaced() = sortedWith(
        compareBy<Rider> { it.distanceMeters == null }.thenBy { it.distanceMeters }.thenByDescending { it.node.lastSeen },
    )

    /** Metres east (x) / north (y) of an origin. */
    private class Frame(private val lat0: Double, private val lon0: Double) {
        private val cosLat = cos(Math.toRadians(lat0))
        fun point(lat: Double, lon: Double, time: Instant) = P(
            x = Math.toRadians(lon - lon0) * cosLat * EARTH_RADIUS_M,
            y = Math.toRadians(lat - lat0) * EARTH_RADIUS_M,
            time = time,
        )
    }

    private data class P(val x: Double, val y: Double, val time: Instant)

    /** Compass angle of an (east, north) vector, 0–360 clockwise from north; null for a zero vector. */
    private fun degrees(east: Double, north: Double): Double? =
        if (east == 0.0 && north == 0.0) null else (Math.toDegrees(atan2(east, north)) + 360) % 360

    private fun dist(a: P, b: P) = hypot(a.x - b.x, a.y - b.y)

    /** The node's recorded trail plus its current position, oldest first. Never empty. */
    private fun path(node: MeshNode, trail: List<TrailPoint>?, frame: Frame, now: Instant): List<P> {
        val points = trail.orEmpty().mapTo(ArrayList()) { frame.point(it.latitude, it.longitude, it.time) }
        val last = trail?.lastOrNull()
        if (last == null || last.latitude != node.latitude || last.longitude != node.longitude) {
            val time = maxOf(node.lastSeen ?: now, last?.time ?: Instant.EPOCH)
            points += frame.point(node.latitude!!, node.longitude!!, time)
        }
        return points
    }

    /** Unit vector (east, north) of the last [HEADING_MIN_METERS] or more of the path, or null. */
    private fun heading(path: List<P>): Pair<Double, Double>? {
        val end = path.last()
        val from = path.asReversed().firstOrNull { dist(it, end) >= HEADING_MIN_METERS } ?: return null
        val length = dist(from, end)
        return (end.x - from.x) / length to (end.y - from.y) / length
    }

    /** Where [q] is closest to [path]: how far off it, the path length left to its end, and when that spot was passed. */
    private class Match(val offTrack: Double, val toEnd: Double, val time: Instant)

    private fun match(path: List<P>, q: P): Match? {
        if (path.isEmpty()) return null
        if (path.size == 1) return Match(dist(path[0], q), 0.0, path[0].time)
        var total = 0.0
        var bestOff = Double.MAX_VALUE
        var bestAlong = 0.0
        var bestTime = path[0].time
        for (i in 0 until path.size - 1) {
            val a = path[i]
            val b = path[i + 1]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len2 = dx * dx + dy * dy
            val t = if (len2 == 0.0) 0.0 else (((q.x - a.x) * dx + (q.y - a.y) * dy) / len2).coerceIn(0.0, 1.0)
            val off = hypot(a.x + t * dx - q.x, a.y + t * dy - q.y)
            val len = Math.sqrt(len2)
            // "<=": on an out-and-back route the later passage wins.
            if (off <= bestOff) {
                bestOff = off
                bestAlong = total + t * len
                val millis = b.time.toEpochMilli() - a.time.toEpochMilli()
                bestTime = a.time.plusMillis((t * millis).toLong())
            }
            total += len
        }
        return Match(bestOff, total - bestAlong, bestTime)
    }

    private const val EARTH_RADIUS_M = 6_371_000.0
}
