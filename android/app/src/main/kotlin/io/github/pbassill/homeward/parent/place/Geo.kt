package io.github.pbassill.homeward.parent.place

import java.util.Locale
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A position on its own. Never log one. */
data class Point(val lat: Double, val lon: Double) {
    override fun toString(): String = "Point"
}

object Geo {
    private const val EARTH_METRES = 6_371_008.8

    fun metresBetween(a: Point, b: Point): Double {
        val dLat = rad(b.lat - a.lat)
        val dLon = rad(b.lon - a.lon)
        val h = sin(dLat / 2).let { it * it } + cos(rad(a.lat)) * cos(rad(b.lat)) * sin(dLon / 2).let { it * it }
        return 2 * EARTH_METRES * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /** A closed ring of points [metres] from [centre], for drawing how accurate a fix is. */
    fun circle(centre: Point, metres: Double, corners: Int = 64): List<Point> {
        val angular = metres / EARTH_METRES
        val lat = rad(centre.lat)
        val ring = (0 until corners).map { corner ->
            val bearing = 2 * PI * corner / corners
            val toLat = asin(sin(lat) * cos(angular) + cos(lat) * sin(angular) * cos(bearing))
            val east = atan2(sin(bearing) * sin(angular) * cos(lat), cos(angular) - sin(lat) * sin(toLat))
            Point(deg(toLat), centre.lon + deg(east))
        }
        return ring + ring.first()
    }

    /** "51.50740, -0.12780": five places is about a metre. Always with a full stop, whatever the phone's language. */
    fun coordinates(point: Point): String = String.format(Locale.ROOT, "%.5f, %.5f", point.lat, point.lon)

    private fun rad(degrees: Double) = degrees * PI / 180

    private fun deg(radians: Double) = radians * 180 / PI
}
