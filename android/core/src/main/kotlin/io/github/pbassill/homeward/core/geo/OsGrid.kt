package io.github.pbassill.homeward.core.geo

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** A position on the Ordnance Survey National Grid, in metres. */
data class GridPosition(val easting: Double, val northing: Double) {
    /**
     * "TQ 30624 78388": two letters and [digits] figures each way. Figures are cut, not rounded,
     * because a grid reference names the square that contains the point.
     */
    fun reference(digits: Int = 5): String {
        require(digits in 1..5)
        val e = floor(easting).toInt()
        val n = floor(northing).toInt()
        val letters = "${letter(e / 500_000 + 2, n / 500_000 + 1)}${letter(e % 500_000 / 100_000, n % 500_000 / 100_000)}"
        return "$letters ${figures(e, digits)} ${figures(n, digits)}"
    }

    /** Squares are lettered A to Z without I, from the top left, five to a row. */
    private fun letter(column: Int, row: Int): Char = "ABCDEFGHJKLMNOPQRSTUVWXYZ"[(4 - row) * 5 + column]

    private fun figures(metres: Int, digits: Int): String = (metres % 100_000).toString().padStart(5, '0').take(digits)

    override fun toString(): String = "GridPosition"
}

/**
 * Converts GPS positions to the National Grid with the published Helmert transformation, which is
 * good to about 5 metres: close to what a phone's GPS manages.
 */
object OsGrid {
    private class Ellipsoid(val a: Double, val b: Double) {
        val e2 = 1 - b * b / (a * a)
    }

    private val wgs84 = Ellipsoid(6_378_137.0, 6_356_752.314245)
    private val airy = Ellipsoid(6_377_563.396, 6_356_256.909)

    private const val F0 = 0.9996012717
    private const val E0 = 400_000.0
    private const val N0 = -100_000.0
    private val lat0 = rad(49.0)
    private val lon0 = rad(-2.0)

    /** Returns null outside Great Britain, where a National Grid reference would mislead. */
    fun fromWgs84(lat: Double, lon: Double): GridPosition? {
        if (lat !in 49.5..61.5 || lon !in -9.5..2.5 || isIreland(lat, lon) || isAcrossTheChannel(lat, lon)) return null
        val (osLat, osLon) = toOsgb36(rad(lat), rad(lon))
        return project(osLat, osLon)
            .takeIf { it.easting >= 0 && it.easting < 700_000 && it.northing >= 0 && it.northing < 1_300_000 }
    }

    /** A line down the middle of the Channel and the Strait of Dover, as longitude and latitude, from west to east. */
    private val channel = listOf(
        -9.5 to 49.5, -5.5 to 49.8, -3.6 to 50.0, -2.4 to 50.2, -1.3 to 50.2, 0.0 to 50.35, 0.8 to 50.6, 1.2 to 50.9, 1.45 to 51.03,
        1.8 to 51.1, 2.5 to 51.4,
    )

    /** France, Belgium and the Channel Islands. */
    private fun isAcrossTheChannel(lat: Double, lon: Double): Boolean = channel.zipWithNext().any { (west, east) ->
        lon in west.first..east.first &&
            lat < west.second + (lon - west.first) / (east.first - west.first) * (east.second - west.second)
    }

    /** Roughly the island of Ireland, which has its own grid. The line runs between it, Kintyre and Galloway. */
    private fun isIreland(lat: Double, lon: Double): Boolean = when {
        lat !in 51.2..55.5 -> false
        lat >= 55.0 -> lon < -5.95
        lat >= 54.0 -> lon < -5.4
        else -> lon < -5.8
    }

    private fun toOsgb36(lat: Double, lon: Double): Pair<Double, Double> {
        val nu = wgs84.a / sqrt(1 - wgs84.e2 * sin(lat).pow(2))
        val x = nu * cos(lat) * cos(lon)
        val y = nu * cos(lat) * sin(lon)
        val z = nu * (1 - wgs84.e2) * sin(lat)

        val s = 1 + 20.4894e-6
        val rx = rad(-0.1502 / 3600)
        val ry = rad(-0.2470 / 3600)
        val rz = rad(-0.8421 / 3600)
        val x2 = -446.448 + s * x - rz * y + ry * z
        val y2 = 125.157 + rz * x + s * y - rx * z
        val z2 = -542.060 - ry * x + rx * y + s * z

        val p = sqrt(x2 * x2 + y2 * y2)
        var phi = atan2(z2, p * (1 - airy.e2))
        do {
            val previous = phi
            val nu2 = airy.a / sqrt(1 - airy.e2 * sin(phi).pow(2))
            phi = atan2(z2 + airy.e2 * nu2 * sin(phi), p)
        } while (abs(phi - previous) > 1e-12)
        return phi to atan2(y2, x2)
    }

    /** Transverse Mercator on the Airy ellipsoid, with the terms named as in the Ordnance Survey guide. */
    internal fun project(lat: Double, lon: Double): GridPosition {
        val sin = sin(lat)
        val cos = cos(lat)
        val tan2 = tan(lat).pow(2)
        val nu = airy.a * F0 / sqrt(1 - airy.e2 * sin * sin)
        val rho = airy.a * F0 * (1 - airy.e2) / (1 - airy.e2 * sin * sin).pow(1.5)
        val eta2 = nu / rho - 1

        val i = meridianArc(lat) + N0
        val ii = nu / 2 * sin * cos
        val iii = nu / 24 * sin * cos.pow(3) * (5 - tan2 + 9 * eta2)
        val iiia = nu / 720 * sin * cos.pow(5) * (61 - 58 * tan2 + tan2 * tan2)
        val iv = nu * cos
        val v = nu / 6 * cos.pow(3) * (nu / rho - tan2)
        val vi = nu / 120 * cos.pow(5) * (5 - 18 * tan2 + tan2 * tan2 + 14 * eta2 - 58 * tan2 * eta2)

        val d = lon - lon0
        val d2 = d * d
        return GridPosition(
            easting = E0 + d * (iv + d2 * (v + d2 * vi)),
            northing = i + d2 * (ii + d2 * (iii + d2 * iiia)),
        )
    }

    private fun meridianArc(lat: Double): Double {
        val n = (airy.a - airy.b) / (airy.a + airy.b)
        val n2 = n * n
        val n3 = n2 * n
        val minus = lat - lat0
        val plus = lat + lat0
        return airy.b * F0 * (
            (1 + n + 1.25 * n2 + 1.25 * n3) * minus -
                (3 * n + 3 * n2 + 2.625 * n3) * sin(minus) * cos(plus) +
                (1.875 * n2 + 1.875 * n3) * sin(2 * minus) * cos(2 * plus) -
                35.0 / 24 * n3 * sin(3 * minus) * cos(3 * plus)
            )
    }

    private fun rad(degrees: Double): Double = degrees * PI / 180
}
