package com.loclab.freelocation

import com.loclab.freelocation.cell.CellRecord
import com.loclab.freelocation.cell.CellSource
import com.loclab.freelocation.cell.CellTowerResolver
import com.loclab.freelocation.cell.InMemoryCellIndex
import com.loclab.freelocation.cell.OpenCellIdClient
import com.loclab.freelocation.cell.OpenCellIdCsvParser
import com.loclab.freelocation.cell.RealCellCluster
import com.loclab.freelocation.util.CellTowerSynthesizer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class CellDataSourcesTest {

    private val lat = 39.9042
    private val lng = 116.4074

    private fun http(code: Int, body: String, seen: MutableList<HttpUrl>? = null): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            seen?.add(chain.request().url)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("x").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

    private val apiBody = """
        {"count":3,"cells":[
          {"radio":"LTE","mcc":460,"mnc":0,"lac":4101,"cellid":1001,"lon":116.410,"lat":39.908,"range":800,"averageSignalStrength":0},
          {"radio":"LTE","mcc":460,"mnc":0,"lac":4101,"cellid":1002,"lon":116.4075,"lat":39.9043,"range":500,"averageSignalStrength":-78},
          {"radio":"GSM","mcc":460,"mnc":0,"lac":4101,"cellid":7,"lon":116.4074,"lat":39.9042}
        ]}
    """.trimIndent()

    @After
    fun reset() = CellTowerResolver.configureForTest(null, null)

    @Test
    fun csvParserFiltersMccRadioAndReadsGzip() {
        val csv = """
            radio,mcc,net,area,cell,unit,lon,lat,range,samples,changeable,created,updated,averageSignal
            LTE,460,00,4101,123456,120,116.4074,39.9042,500,10,1,0,0,-80
            LTE,310,410,100,999999,10,-122.084,37.422,1200,5,1,0,0,0
            GSM,460,00,4101,555,0,116.4074,39.9042,500,10,1,0,0,0
            LTE,460,00,4101,536870911,0,116.4074,39.9042,500,10,1,0,0,0
            LTE,460,00,0,123,0,116.4074,39.9042,500,10,1,0,0,0
            broken line
        """.trimIndent()
        val plain = mutableListOf<CellRecord>()
        assertEquals(1, OpenCellIdCsvParser.stream(ByteArrayInputStream(csv.toByteArray()), setOf(460)) { plain += it })
        assertEquals(123456L, plain[0].ci)
        assertEquals(120, plain[0].pci)
        assertEquals(-80, plain[0].avgSignalDbm)
        assertEquals(CellSource.OFFLINE_DB, plain[0].source)

        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(csv.toByteArray()) } }.toByteArray()
        assertEquals(2, OpenCellIdCsvParser.stream(ByteArrayInputStream(gz), emptySet()) {})
    }

    @Test
    fun openCellIdEncodesKeyKeepsBboxUnderLimitAndRanksNearest() = runBlocking {
        val seen = mutableListOf<HttpUrl>()
        val client = OpenCellIdClient("a+b&c=d", "https://opencellid.test", http(200, apiBody, seen))
        val res = client.query(lat, lng) as OpenCellIdClient.Result.Ok
        assertEquals(listOf(1002L, 1001L), res.cells.map { it.ci })
        assertEquals(-78, res.cells[0].avgSignalDbm)
        assertTrue(res.cells[1].avgSignalDbm in -120..-55)

        val url = seen.single()
        assertEquals("a+b&c=d", url.queryParameter("key"))
        assertFalse(url.encodedQuery!!.contains("&c=d"))
        val box = url.queryParameter("BBOX")!!.split(',').map { it.toDouble() }
        val kmLat = (box[2] - box[0]) * 111.32
        val kmLng = (box[3] - box[1]) * 111.32 * Math.cos(Math.toRadians(lat))
        assertTrue("BBOX ${kmLat * kmLng} km²", kmLat * kmLng <= 4.0)
    }

    @Test
    fun openCellIdFailuresAreReportedWithoutThrowing() = runBlocking {
        val e1 = OpenCellIdClient("k", "https://opencellid.test", http(200, """{"error":"Invalid API key","code":2}""")).query(lat, lng)
        assertTrue(e1 is OpenCellIdClient.Result.Failed)
        val e2 = OpenCellIdClient("k", "https://opencellid.test", http(429, "")).query(lat, lng)
        assertEquals("HTTP 429", (e2 as OpenCellIdClient.Result.Failed).detail)
        val e3 = OpenCellIdClient("", "https://opencellid.test", http(200, apiBody)).query(lat, lng)
        assertTrue(e3 is OpenCellIdClient.Result.Failed)
    }

    @Test
    fun realClusterMatchesSelectedChinaCarrier() {
        val cmcc = CellRecord("LTE", 460, 0, 4101, 1002L, 12, 39.9043, 116.4075, 500, -78, CellSource.OFFLINE_DB)
        val cucc = CellRecord("LTE", 460, 1, 4102, 2002L, 33, 39.9050, 116.4080, 500, 0, CellSource.OFFLINE_DB)
        val records = listOf(cmcc, cucc)

        val synthCmcc = CellTowerSynthesizer.synthesizeCluster(lat, lng, "cmcc")
        val a = RealCellCluster.build(records, lat, lng, synthCmcc, "cmcc")!!
        assertEquals(listOf(1002), a.map { it.ci })
        assertTrue(a[0].registered)
        assertEquals(synthCmcc[0].operatorName, a[0].operatorName)
        assertEquals(synthCmcc[0].band, a[0].band)

        val synthCucc = CellTowerSynthesizer.synthesizeCluster(lat, lng, "cucc")
        assertEquals(listOf(2002), RealCellCluster.build(records, lat, lng, synthCucc, "cucc")!!.map { it.ci })

        val synthCtcc = CellTowerSynthesizer.synthesizeCluster(lat, lng, "ctcc")
        assertNull(RealCellCluster.build(records, lat, lng, synthCtcc, "ctcc"))
    }

    @Test
    fun resolverNeverBlocksAndUsesOfflineDataOnNextTick() {
        val synth = CellTowerSynthesizer.synthesizeCluster(lat, lng, "cmcc")
        assertEquals(synth, CellTowerResolver.clusterFor(lat, lng, "cmcc"))

        val offline = CellRecord("LTE", 460, 0, 4101, 1002L, 12, 39.9043, 116.4075, 500, -78, CellSource.OFFLINE_DB)
        CellTowerResolver.configureForTest(InMemoryCellIndex(listOf(offline)), null)
        // 第一次没有缓存：立刻返回合成基站，后台去查
        assertEquals(synth, CellTowerResolver.clusterFor(lat, lng, "cmcc"))
        var real = CellTowerResolver.clusterFor(lat, lng, "cmcc")
        val deadline = System.currentTimeMillis() + 3000
        while (real[0].ci != 1002 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            real = CellTowerResolver.clusterFor(lat, lng, "cmcc")
        }
        assertEquals(1002, real[0].ci)
        // 同一网格里的另一点走缓存
        assertEquals(1002, CellTowerResolver.clusterFor(lat + 0.0005, lng + 0.0005, "cmcc")[0].ci)
        // 选了别的运营商：离线库没有 → 合成
        assertNotNull(CellTowerResolver.clusterFor(lat, lng, "ctcc").firstOrNull())
    }
}
