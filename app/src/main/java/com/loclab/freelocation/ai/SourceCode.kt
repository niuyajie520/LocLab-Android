package com.loclab.freelocation.ai

import android.content.Context
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.AppUpdater
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * LocLab 自己的源码，给 Agent 查 bug 用。仓库是公开的，直接下载整包，不用令牌。
 * 压缩包（约 1 MB）放在缓存目录里直接读，不解压。
 */
object SourceCode {

    const val INSTALLED = "installed"
    const val MAIN = "main"

    private const val MAX_BYTES = 30L * 1024 * 1024
    private const val MAIN_FRESH_MS = 30 * 60_000L

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).callTimeout(2, TimeUnit.MINUTES).build()
    }

    /** 打开源码包。[ref] 是 [INSTALLED] 时取手机上这个版本的源码，没有对应的标签就用 main。 */
    suspend fun open(context: Context, ref: String): SourceArchive = runInterruptible(AppDispatchers.io) {
        val dir = File(context.cacheDir, "source").apply { mkdirs() }
        val tag = "v" + BuildConfig.VERSION_NAME
        if (ref != MAIN) fetch(dir, tag, "refs/tags/$tag", fresh = Long.MAX_VALUE)?.let { return@runInterruptible SourceArchive(it, tag) }
        val file = fetch(dir, MAIN, "refs/heads/main", MAIN_FRESH_MS) ?: throw IOException("仓库里没有 main 分支")
        SourceArchive(file, MAIN)
    }

    /** null 表示没有这个版本。网络不通但有旧的就用旧的。 */
    private fun fetch(dir: File, name: String, ref: String, fresh: Long): File? {
        val file = File(dir, "$name.zip")
        if (file.isFile && System.currentTimeMillis() - file.lastModified() < fresh) return file
        val part = File(dir, "$name.part")
        try {
            http.newCall(Request.Builder().url("https://codeload.github.com/${AppUpdater.REPO}/zip/$ref").build()).execute().use { r ->
                if (r.code == 404) return null
                if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    val input = r.body.byteStream()
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_BYTES) throw IOException("源码包太大")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (!part.renameTo(file)) throw IOException("存不下源码包")
            return file
        } catch (e: IOException) {
            part.delete()
            if (file.isFile) return file
            throw e
        }
    }
}

/** 一个下载好的源码包。路径都相对仓库根目录。 */
class SourceArchive(private val file: File, val ref: String) {

    class Hit(val path: String, val line: Int, val text: String)

    private fun <T> zip(block: (ZipFile, Map<String, String>) -> T): T = ZipFile(file).use { z ->
        // GitHub 的包外面套了一层「仓库名-版本」目录
        block(z, z.entries().asSequence().filter { !it.isDirectory && '/' in it.name }.associate { it.name.substringAfter('/') to it.name })
    }

    private fun isText(path: String) = path.substringAfterLast('.', "") in TEXT || path.substringAfterLast('/') in setOf("NOTICE", "LICENSE", "gradlew")

    /** 目录下一层的内容，目录以 / 结尾。 */
    fun list(dir: String): List<String> = zip { _, files ->
        val prefix = dir.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        files.keys.filter { it.startsWith(prefix) }.map { p ->
            val rest = p.removePrefix(prefix)
            if ('/' in rest) rest.substringBefore('/') + "/" else rest
        }.distinct().sorted()
    }

    /** 按文字找，不分大小写；[path] 只看路径里含它的文件。文件名对上的也算（line = 0）。 */
    fun search(query: String, path: String, max: Int): List<Hit> = zip { z, files ->
        val out = ArrayList<Hit>()
        for ((p, entry) in files.toSortedMap()) {
            if (!isText(p) || !p.contains(path, true)) continue
            if (p.substringAfterLast('/').contains(query, true)) out.add(Hit(p, 0, ""))
            z.getInputStream(z.getEntry(entry)).bufferedReader().useLines { lines ->
                lines.forEachIndexed { i, l -> if (out.size < max && l.contains(query, true)) out.add(Hit(p, i + 1, l.trim().take(200))) }
            }
            if (out.size >= max) break
        }
        out
    }

    /** 读一段，返回带行号的文字和总行数；没有这个文件返回 null。只给文件名、又只有一个同名文件时也能读到。 */
    fun read(path: String, from: Int, count: Int): Triple<String, String, Int>? = zip { z, files ->
        val p = path.trim('/')
        val real = if (p in files) p else files.keys.filter { it.endsWith("/$p") }.singleOrNull()
        if (real == null || !isText(real)) return@zip null
        val lines = z.getInputStream(z.getEntry(files.getValue(real))).bufferedReader().readLines()
        val start = from.coerceAtLeast(1)
        val body = StringBuilder()
        for (i in start until start + count) {
            val l = lines.getOrNull(i - 1) ?: break
            if (body.length + l.length > MAX_CHARS) break
            body.append(i).append('\t').append(l).append('\n')
        }
        Triple(real, body.toString(), lines.size)
    }

    private companion object {
        const val MAX_CHARS = 16_000
        val TEXT = setOf("kt", "kts", "java", "xml", "md", "yml", "properties", "pro", "txt", "toml", "json")
    }
}
