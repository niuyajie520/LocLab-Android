package com.loclab.freelocation

import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.parser.CoordinateParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CoordinateParserTest {

    @Test
    fun parseLatLng() {
        val item = CoordinateParser.parse("31.2304,121.4737")
        assertNotNull(item)
        assertEquals(31.2304, item!!.latitude, 1e-6)
        assertEquals(121.4737, item.longitude, 1e-6)
    }

    @Test
    fun parseLatLngAltitudeAndChineseComma() {
        val item = CoordinateParser.parse("37.421998，-122.084000, 12.5")
        assertNotNull(item)
        assertEquals(37.421998, item!!.latitude, 1e-6)
        assertEquals(-122.084, item.longitude, 1e-6)
        assertEquals(12.5, item.altitude, 1e-6)
    }

    @Test
    fun sCodeRoundTrip() {
        val original = MockLocationItem(
            name = "Shanghai Bund",
            address = "Waitan, Shanghai",
            latitude = 31.2397,
            longitude = 121.4908,
            altitude = 8.0
        )
        val code = CoordinateParser.encodeSCode(original)
        val decoded = CoordinateParser.parse(code)
        assertNotNull(decoded)
        assertEquals("Shanghai Bund", decoded!!.name)
        assertEquals("Waitan, Shanghai", decoded.address)
        assertEquals(31.2397, decoded.latitude, 1e-6)
        assertEquals(121.4908, decoded.longitude, 1e-6)
        assertEquals(8.0, decoded.altitude, 1e-6)
    }

    @Test
    fun parseGeoAndGoogleMapsUrls() {
        val geo = CoordinateParser.parse("geo:49.2827,-123.1207?z=15")
        assertNotNull(geo)
        assertEquals(49.2827, geo!!.latitude, 1e-6)
        assertEquals(-123.1207, geo.longitude, 1e-6)

        val gmaps = CoordinateParser.parse("https://www.google.com/maps/@35.6762,139.6503,15z")
        assertNotNull(gmaps)
        assertEquals(35.6762, gmaps!!.latitude, 1e-6)
        assertEquals(139.6503, gmaps.longitude, 1e-6)

        val gmapsQ = CoordinateParser.parse("https://maps.google.com/?q=51.5074,-0.1278")
        assertNotNull(gmapsQ)
        assertEquals(51.5074, gmapsQ!!.latitude, 1e-6)
        assertEquals(-0.1278, gmapsQ.longitude, 1e-6)
    }

    @Test
    fun parseGpxAndAppleMaps() {
        val gpx = CoordinateParser.parse("""<trkpt lat="39.9042" lon="116.4074"><ele>50</ele></trkpt>""")
        assertNotNull(gpx)
        assertEquals(39.9042, gpx!!.latitude, 1e-6)
        assertEquals(116.4074, gpx.longitude, 1e-6)

        val apple = CoordinateParser.parse("https://maps.apple.com/?ll=48.8566,2.3522&q=Paris")
        assertNotNull(apple)
        assertEquals(48.8566, apple!!.latitude, 1e-6)
        assertEquals(2.3522, apple.longitude, 1e-6)
    }

    @Test
    fun rejectInvalidCoordinates() {
        assertNull(CoordinateParser.parse("91.0,120.0"))
        assertNull(CoordinateParser.parse("30.0,181.0"))
        assertNull(CoordinateParser.parse("hello world"))
        assertNull(CoordinateParser.parse(""))
    }
}
