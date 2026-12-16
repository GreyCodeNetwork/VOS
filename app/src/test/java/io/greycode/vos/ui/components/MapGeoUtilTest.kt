package io.greycode.vos.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MapGeoUtilTest {

    @Test
    fun mercatorRoundTrip() {
        val worldPx = 256.0 * (1 shl 12)
        val lat = 10.0261
        val lng = 76.3125
        val wx = MapGeoUtil.lngToWorldX(lng, worldPx)
        val wy = MapGeoUtil.latToWorldY(lat, worldPx)
        assertEquals(lng, MapGeoUtil.worldXToLng(wx, worldPx), 1e-6)
        assertEquals(lat, MapGeoUtil.worldYToLat(wy, worldPx), 1e-6)
    }

    @Test
    fun parseCoordinateQueryHandlesCoordsAndRejectsNames() {
        val parsed = MapGeoUtil.parseCoordinateQuery("35.6812, 139.7671")
        assertNotNull(parsed)
        assertEquals(35.6812, parsed!!.lat, 1e-4)
        assertEquals(139.7671, parsed.lng, 1e-4)

        val spaceParsed = MapGeoUtil.parseCoordinateQuery("-33.8688 151.2093")
        assertNotNull(spaceParsed)
        assertEquals(-33.8688, spaceParsed!!.lat, 1e-4)

        assertNull(MapGeoUtil.parseCoordinateQuery("Tokyo, Japan"))
        assertNull(MapGeoUtil.parseCoordinateQuery("95.0, 10.0"))
    }

    @Test
    fun parseNominatimJsonExtractsResults() {
        val json = """
            [
              {"lat": "9.9312328", "lon": "76.2673041", "display_name": "Kochi, Ernakulam, Kerala, India"},
              {"lat": "35.6812", "lon": "139.7671", "display_name": "Tokyo, Japan"}
            ]
        """.trimIndent()
        val res = MapGeoUtil.parseNominatimJson(json)
        assertEquals(2, res.size)
        assertEquals("Kochi", res[0].label)
        assertEquals(9.9312328, res[0].lat, 1e-6)
        assertEquals(76.2673041, res[0].lng, 1e-6)
        assertEquals("Tokyo", res[1].label)
    }
}
