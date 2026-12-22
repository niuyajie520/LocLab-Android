package com.loclab.freelocation

import com.loclab.freelocation.sync.GitHubGistSyncClient
import com.loclab.freelocation.sync.PullResult
import com.loclab.freelocation.sync.PushResult
import com.loclab.freelocation.sync.SyncErrorCode
import com.loclab.freelocation.sync.WebDavSyncClient
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** WebDAV / Gist 客户端，用拦截器假装服务器，不走网络。 */
class CloudSyncClientsTest {

    private fun body(req: Request): String = req.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() }.orEmpty()

    private fun resp(req: Request, code: Int, text: String = "", type: String = "application/json") = Response.Builder()
        .request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
        .body(text.toResponseBody(type.toMediaType())).build()

    private fun fakeClient(handler: (Request) -> Response) =
        OkHttpClient.Builder().addInterceptor { chain -> handler(chain.request()) }.build()

    /** 简易 WebDAV 服务器：/dav/ 下的文件表。 */
    private class Dav(val folderExists: Boolean = true) {
        val files = ConcurrentHashMap<String, String>()
        var mkcol = 0
        var folder = folderExists
        val auth = mutableListOf<String?>()
    }

    private fun davClient(dav: Dav, requireAuth: String? = null) = fakeClient { req ->
        dav.auth += req.header("Authorization")
        if (requireAuth != null && req.header("Authorization") != requireAuth) return@fakeClient resp(req, 401)
        val name = req.url.encodedPath.removePrefix("/dav/")
        when (req.method) {
            "MKCOL" -> { dav.mkcol++; dav.folder = true; resp(req, 201) }
            "PUT" -> if (!dav.folder) resp(req, 409) else { dav.files[name] = body(req); resp(req, 201) }
            "GET" -> dav.files[name]?.let { resp(req, 200, it) } ?: resp(req, 404)
            "DELETE" -> { dav.files.remove(name); resp(req, 204) }
            "PROPFIND" -> if (!dav.folder) resp(req, 404) else {
                val xml = buildString {
                    append("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href></d:response>""")
                    dav.files.forEach { (n, c) ->
                        append("<d:response><d:href>/dav/$n</d:href><d:propstat><d:prop><d:getcontentlength>${c.length}</d:getcontentlength></d:prop></d:propstat></d:response>")
                    }
                    append("</d:multistatus>")
                }
                resp(req, 207, xml, "application/xml")
            }
            else -> resp(req, 405)
        }
    }

    private val base = WebDavSyncClient.parseBaseUrl("https://dav.example.com/dav").first!!

    @Test
    fun webDavFirstSyncIsEmptyThenPushPullAndPrune() = runBlocking {
        val dav = Dav()
        dav.files["loclab_history_20250101_000001.json"] = "{}"
        dav.files["loclab_history_20250101_000002.json"] = "{}"
        dav.files["loclab_history_20250101_000003.json"] = "{}"
        val client = WebDavSyncClient(base, "user", "p@ss", davClient(dav))

        assertNull(client.test())
        assertEquals(PullResult.Empty, client.pull())
        val push = client.push("""{"format":"loclab-backup-v2"}""", keepHistoryCount = 2)
        assertEquals(PushResult.Ok(2), push)
        assertEquals(PullResult.Found("""{"format":"loclab-backup-v2"}"""), client.pull())
        val history = dav.files.keys.filter { it.startsWith("loclab_history_") }
        assertEquals(2, history.size)
        assertTrue("oldest pruned", "loclab_history_20250101_000001.json" !in history)
        assertTrue(dav.auth.all { it == okhttp3.Credentials.basic("user", "p@ss", Charsets.UTF_8) })
        assertEquals(2, client.listHistory().getOrThrow().size)
    }

    @Test
    fun webDavCreatesMissingFolderOnFirstPush() = runBlocking {
        val dav = Dav(folderExists = false)
        val client = WebDavSyncClient(base, "u", "p", davClient(dav))
        assertEquals(PullResult.Empty, client.pull())
        assertTrue(client.push("{}", 0) is PushResult.Ok)
        assertEquals(1, dav.mkcol)
        assertEquals("{}", dav.files["loclab_latest.json"])
    }

    @Test
    fun webDavAuthFailureIsAnErrorNotAnEmptyRemote() = runBlocking {
        val client = WebDavSyncClient(base, "u", "wrong", davClient(Dav(), requireAuth = "nope"))
        val pull = client.pull()
        assertTrue(pull is PullResult.Failed)
        assertEquals(SyncErrorCode.AUTH, (pull as PullResult.Failed).error.code)
        assertEquals(SyncErrorCode.AUTH, client.test()?.code)
    }

    @Test
    fun webDavUrlRulesRejectPlainHttpOnTheInternet() {
        assertEquals(SyncErrorCode.INSECURE_URL, WebDavSyncClient.parseBaseUrl("http://dav.example.com/x").second)
        assertEquals(SyncErrorCode.NOT_CONFIGURED, WebDavSyncClient.parseBaseUrl("").second)
        assertEquals(SyncErrorCode.NOT_CONFIGURED, WebDavSyncClient.parseBaseUrl("not a url").second)
        listOf("http://192.168.1.10:5005/dav", "http://10.0.0.2/", "http://172.20.1.1/x", "http://nas.local/dav", "http://localhost:8080/")
            .forEach { assertNull(it, WebDavSyncClient.parseBaseUrl(it).second) }
        assertEquals(SyncErrorCode.INSECURE_URL, WebDavSyncClient.parseBaseUrl("http://172.32.0.1/").second)
        assertEquals("https://dav.example.com/a/b/", WebDavSyncClient.parseBaseUrl("https://dav.example.com/a/b").first.toString())
    }

    @Test
    fun webDavMultistatusParsingKeepsOnlyHistoryFiles() {
        val xml = """<D:multistatus xmlns:D="DAV:">
            <D:response><D:href>/dav/loclab/</D:href></D:response>
            <D:response><D:href>/dav/loclab/loclab_latest.json</D:href></D:response>
            <D:response><D:href>/dav/loclab/loclab_history_20260101_120000.json</D:href><D:propstat><D:prop><D:getcontentlength>42</D:getcontentlength></D:prop></D:propstat></D:response>
            <D:response><D:href>/dav/loclab/notes.txt</D:href></D:response>
        </D:multistatus>"""
        val list = WebDavSyncClient.parseMultiStatus(xml)
        assertEquals(listOf("loclab_history_20260101_120000.json"), list.map { it.name })
        assertEquals(42L, list.single().sizeBytes)
        assertTrue(list.single().updatedAt > 0)
    }

    @Test
    fun gistCreatesThenPatchesAndPulls() = runBlocking {
        val gists = ConcurrentHashMap<String, String>()
        var created = 0
        val http = fakeClient { req ->
            assertEquals("Bearer tok", req.header("Authorization"))
            val path = req.url.encodedPath
            when {
                req.method == "POST" && path == "/gists" -> {
                    created++
                    val content = JSONObject(body(req)).getJSONObject("files").getJSONObject(GitHubGistSyncClient.FILE_NAME).getString("content")
                    assertEquals(false, JSONObject(body(req)).getBoolean("public"))
                    gists["g1"] = content
                    resp(req, 201, """{"id":"g1"}""")
                }
                req.method == "PATCH" && path == "/gists/g1" -> {
                    gists["g1"] = JSONObject(body(req)).getJSONObject("files").getJSONObject(GitHubGistSyncClient.FILE_NAME).getString("content")
                    resp(req, 200, """{"id":"g1"}""")
                }
                req.method == "GET" && path == "/gists/g1" -> {
                    val c = gists["g1"] ?: return@fakeClient resp(req, 404)
                    resp(req, 200, JSONObject().put("files", JSONObject().put(GitHubGistSyncClient.FILE_NAME, JSONObject().put("content", c))).toString())
                }
                else -> resp(req, 404)
            }
        }
        var savedId = ""
        val client = GitHubGistSyncClient("tok", "", onGistIdChanged = { savedId = it }, apiBase = "https://api.example.com", client = http)
        assertEquals(PullResult.Empty, client.pull())
        assertTrue(client.push("v1", 0) is PushResult.Ok)
        assertEquals("g1", savedId)
        assertTrue(client.push("v2", 0) is PushResult.Ok)
        assertEquals(1, created)
        assertEquals(PullResult.Found("v2"), client.pull())
    }

    @Test
    fun gistDeletedRemotelyIsRecreated() = runBlocking {
        var posted = false
        val http = fakeClient { req ->
            when {
                req.method == "POST" -> { posted = true; resp(req, 201, """{"id":"new"}""") }
                else -> resp(req, 404)
            }
        }
        val client = GitHubGistSyncClient("tok", "gone", apiBase = "https://api.example.com", client = http)
        assertEquals(PullResult.Empty, client.pull())
        assertTrue(client.push("x", 0) is PushResult.Ok)
        assertTrue(posted)
        assertEquals("new", client.gistId)
    }

    @Test
    fun gistTruncatedFileIsFetchedFromRawUrl() = runBlocking {
        val http = fakeClient { req ->
            if (req.url.host == "raw.example.com") resp(req, 200, "FULL")
            else resp(
                req, 200,
                JSONObject().put(
                    "files", JSONObject().put(
                        GitHubGistSyncClient.FILE_NAME,
                        JSONObject().put("content", "PART").put("truncated", true).put("raw_url", "https://raw.example.com/f")
                    )
                ).toString()
            )
        }
        val client = GitHubGistSyncClient("tok", "g", apiBase = "https://api.example.com", client = http)
        assertEquals(PullResult.Found("FULL"), client.pull())
    }

    @Test
    fun gistBadTokenIsAuthError() = runBlocking {
        val client = GitHubGistSyncClient("bad", "g", apiBase = "https://api.example.com", client = fakeClient { resp(it, 401) })
        assertEquals(SyncErrorCode.AUTH, (client.pull() as PullResult.Failed).error.code)
        assertEquals(SyncErrorCode.NOT_CONFIGURED, GitHubGistSyncClient("", "").test()?.code)
    }
}
