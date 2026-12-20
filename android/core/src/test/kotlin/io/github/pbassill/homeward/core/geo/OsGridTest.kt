package io.github.pbassill.homeward.core.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class OsGridTest {
    private fun rad(degrees: Int, minutes: Int, seconds: Double) = Math.toRadians(degrees + minutes / 60.0 + seconds / 3600)

    /** The worked example in Ordnance Survey's "A guide to coordinate systems in Great Britain". */
    @Test
    fun `projection matches the published worked example`() {
        val position = OsGrid.project(rad(52, 39, 27.2531), rad(1, 43, 4.5177))
        assertEquals(651_409.903, position.easting, 0.002)
        assertEquals(313_177.270, position.northing, 0.002)
        assertEquals("TG 51409 13177", position.reference())
    }

    /** Test points published with OSTN15, the exact transformation. Ours is the simple one, good to about 5 m. */
    @Test
    fun `GPS positions land within six metres of the published points`() {
        val points = listOf(
            listOf(49.92226393730, -6.29977752014, 91_492.146, 11_318.804),
            listOf(50.43885825610, -4.10864563561, 250_359.811, 62_016.569),
            listOf(51.42754743020, -2.54407618349, 362_269.991, 169_978.690),
            listOf(51.48936564950, -0.11992557180, 530_624.974, 178_388.464),
            listOf(57.48625000720, -4.21926398555, 267_056.768, 846_176.972),
        )
        for ((lat, lon, easting, northing) in points) {
            val position = checkNotNull(OsGrid.fromWgs84(lat, lon))
            val error = hypot(position.easting - easting, position.northing - northing)
            assertTrue("$lat,$lon is $error m out", error < 6)
        }
    }

    @Test
    fun `references are cut, padded and lettered`() {
        assertEquals("TQ 30624 78388", GridPosition(530_624.974, 178_388.464).reference())
        assertEquals("TQ 306 783", GridPosition(530_624.974, 178_388.464).reference(digits = 3))
        assertEquals("SV 00000 00009", GridPosition(0.0, 9.99).reference())
        assertEquals("HU 00000 00000", GridPosition(400_000.0, 1_100_000.0).reference())
        assertEquals("NN 16600 71200", GridPosition(216_600.0, 771_200.0).reference())
    }

    @Test
    fun `nowhere outside Great Britain gets a reference`() {
        val elsewhere = mapOf(
            "Dublin" to (53.35 to -6.26), "Belfast" to (54.60 to -5.93), "Paris" to (48.86 to 2.35), "New York" to (40.7 to -74.0),
            "nonsense" to (Double.NaN to 0.0),
            "Calais" to (50.95 to 1.86), "Cap Gris-Nez" to (50.87 to 1.58), "Dunkirk" to (51.03 to 2.37), "Boulogne" to (50.73 to 1.61),
            "Le Touquet" to (50.52 to 1.59), "Dieppe" to (49.92 to 1.08), "Cherbourg" to (49.64 to -1.62), "Alderney" to (49.71 to -2.20),
        )
        elsewhere.forEach { (name, at) -> assertNull(name, OsGrid.fromWgs84(at.first, at.second)) }
        val near = mapOf(
            "Campbeltown" to (55.42 to -5.60), "Islay" to (55.63 to -6.19), "Stranraer" to (54.90 to -5.03), "St Davids" to (51.88 to -5.27),
            "Scilly" to (49.92 to -6.30), "Dover" to (51.13 to 1.31), "St Margaret's Bay" to (51.15 to 1.39), "Deal" to (51.22 to 1.40),
            "Ramsgate" to (51.33 to 1.42), "Folkestone" to (51.08 to 1.18), "Dungeness" to (50.91 to 0.97), "Hastings" to (50.85 to 0.57),
            "Beachy Head" to (50.735 to 0.25), "Selsey" to (50.72 to -0.79), "St Catherine's Point" to (50.575 to -1.30),
            "Portland Bill" to (50.51 to -2.46), "Start Point" to (50.22 to -3.64), "the Lizard" to (49.96 to -5.20), "Lowestoft" to (52.48 to 1.76),
        )
        near.forEach { (name, at) -> assertTrue(name, OsGrid.fromWgs84(at.first, at.second) != null) }
    }
}
