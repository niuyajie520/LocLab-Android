package com.loclab.freelocation

import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.GpxCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

class GpxCodecTest {

    @Test
    fun writesWellFormedGpxWithEscapedNameAndElevation() {
        val gpx = GpxCodec.write("Lake <loop> & \"back\"", listOf(RoutePoint(30.25, 120.15, 12.5), RoutePoint(30.26, 120.16)))
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(gpx.byteInputStream())
        assertEquals("gpx", doc.documentElement.localName)
        assertEquals("1.1", doc.documentElement.getAttribute("version"))
        assertEquals("Lake <loop> & \"back\"", doc.getElementsByTagName("name").item(0).textContent)
        val pts = doc.getElementsByTagName("trkpt")
        assertEquals(2, pts.length)
        assertEquals("30.2500000", (pts.item(0) as org.w3c.dom.Element).getAttribute("lat"))
        assertEquals("12.5", doc.getElementsByTagName("ele").item(0).textContent)
        assertEquals(1, doc.getElementsByTagName("ele").length)
    }

    @Test
    fun stripsControlCharacters() {
        assertTrue(GpxCodec.escape("a\u0001b").let { it == "ab" })
    }
}
