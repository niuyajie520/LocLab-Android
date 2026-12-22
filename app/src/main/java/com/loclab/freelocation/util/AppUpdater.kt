package com.loclab.freelocation.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.loclab.freelocation.engine.RootShell
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 从 GitHub Release 检查并安装新版本。
 *
 * 安全：只认本仓库 latest release 里的 .apk；下载时边下边算 SHA-256，和 GitHub 给的 digest 对不上就丢弃；
 * 安装前再比对 APK 签名和当前已装版本是否一致（签名不同系统也装不上，提前说明原因）。
 */
object AppUpdater {

    const val REPO = "niuyajie520/LocLab-Android"
    const val RELEASES_URL = "https://github.com/$REPO/releases"
    private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"

    data class ReleaseInfo(
        val tag: String,
        val versionName: String,
        val notes: String,
        val htmlUrl: String,
        val apkName: String,
        val apkUrl: String,
        val apkSize: Long,
        /** 小写十六进制；GitHub 没给 digest 时为 null（老 release）。 */
        val sha256: String?
    )

    sealed class CheckResult {
        data class NewVersion(val info: ReleaseInfo) : CheckResult()
        data class UpToDate(val latest: String) : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    enum class SignatureCheck { MATCH, MISMATCH, UNKNOWN }

    private val client by lazy {
        TileHttp.client.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS) // 下载大文件不设总超时，靠读超时兜底
            .build()
    }

    // ---------- 检查 ----------

    fun check(currentVersion: String): CheckResult {
        val body = try {
            val req = Request.Builder()
                .url(API_LATEST)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "LocLab-Android")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return CheckResult.Failed("HTTP ${resp.code}")
                resp.body?.string() ?: return CheckResult.Failed("empty response")
            }
        } catch (e: IOException) {
            return CheckResult.Failed(e.message ?: e.javaClass.simpleName)
        }
        val info = parseRelease(body) ?: return CheckResult.Failed("no apk in latest release")
        return if (isNewer(info.versionName, currentVersion)) CheckResult.NewVersion(info)
        else CheckResult.UpToDate(info.versionName)
    }

    /** 解析 GitHub `releases/latest` 的 JSON；没有 .apk 附件返回 null。 */
    fun parseRelease(json: String): ReleaseInfo? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val tag = root.optString("tag_name").ifBlank { return null }
        val assets = root.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            val url = a.optString("browser_download_url")
            if (url.isBlank() || !url.startsWith("https://github.com/$REPO/releases/download/")) continue
            val digest = a.optString("digest").takeIf { it.startsWith("sha256:") }
                ?.removePrefix("sha256:")?.lowercase()
            return ReleaseInfo(
                tag = tag,
                versionName = tag.removePrefix("v").removePrefix("V"),
                notes = root.optString("body"),
                htmlUrl = root.optString("html_url").ifBlank { "$RELEASES_URL/tag/$tag" },
                apkName = name,
                apkUrl = url,
                apkSize = a.optLong("size", -1L),
                sha256 = digest
            )
        }
        return null
    }

    /** 按数字逐段比较版本号（1.6.10 > 1.6.9），忽略前缀 v 和 -beta 之类的后缀。 */
    fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
            .split('.').map { it.toIntOrNull() ?: 0 }
        val r = parts(remote)
        val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    // ---------- 下载 ----------

    class ChecksumException : IOException("SHA-256 mismatch")

    /**
     * 下载到 cache/updates/ 并校验 SHA-256。[onProgress] 传入 (已下载, 总大小)，总大小未知时为 -1。
     * [isCancelled] 返回 true 时中止并删掉半截文件。
     */
    fun download(
        context: Context,
        info: ReleaseInfo,
        onProgress: (Long, Long) -> Unit,
        isCancelled: () -> Boolean
    ): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // 只留这一次的
        val out = File(dir, "LocLab-${info.versionName}.apk")
        val part = File(dir, out.name + ".part")
        val req = Request.Builder().url(info.apkUrl).header("User-Agent", "LocLab-Android").build()
        val md = MessageDigest.getInstance("SHA-256")
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val body = resp.body ?: throw IOException("empty body")
            val total = body.contentLength().takeIf { it > 0 } ?: info.apkSize
            var done = 0L
            var lastReport = 0L
            body.byteStream().use { input ->
                part.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            part.delete()
                            throw IOException("cancelled")
                        }
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        md.update(buf, 0, n)
                        done += n
                        if (done - lastReport >= 64 * 1024 || done == total) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                }
            }
        }
        val hex = md.digest().joinToString("") { "%02x".format(it) }
        if (info.sha256 != null && hex != info.sha256) {
            part.delete()
            throw ChecksumException()
        }
        if (!part.renameTo(out)) throw IOException("rename failed")
        return out
    }

    // ---------- 签名 ----------

    /** 下载的 APK 和当前已装的 LocLab 是不是同一把签名（不同就没法覆盖安装）。 */
    fun checkSignature(context: Context, apk: File): SignatureCheck {
        val pm = context.packageManager
        val installed = signerDigests(runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull())
        val archive = signerDigests(runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull())
        if (installed.isEmpty() || archive.isEmpty()) return SignatureCheck.UNKNOWN
        return if (installed == archive) SignatureCheck.MATCH else SignatureCheck.MISMATCH
    }

    private fun signerDigests(info: android.content.pm.PackageInfo?): Set<String> {
        info ?: return emptySet()
        // apkContentsSigners：当前用来签 APK 的证书（不含证书轮换前的旧证书），单签/多签都适用
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return emptySet()
        return sigs.map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    // ---------- 安装 ----------

    /**
     * 有 root：经 su 把 APK 从标准输入喂给 `pm install -r`（不用 SELinux 放行读私有目录），装完自动重新打开。
     * 返回 true 表示已交给 root 安装（成功后本进程会被系统结束）。
     */
    fun installWithRoot(context: Context, apk: File): Boolean {
        if (RootShell.findSuBinary() == null) return false
        val pkg = context.packageName
        // 覆盖安装会杀掉本进程，su 的管道随之断开：结果先写文件，成功后先重开 App，最后才回传输出，
        // 避免 root shell 往断开的管道写字被 SIGPIPE 结束、导致「装完自动重开」没执行。
        val log = "/data/local/tmp/loclab_update.log"
        val cmd = "pm install -r -S ${apk.length()} >$log 2>&1; " +
            "if grep -q Success $log; then am start -n $pkg/.ui.MainActivity >/dev/null 2>&1; fi; " +
            "cat $log; rm -f $log"
        val process = ProcessBuilder(*RootShell.rootArgv(cmd)).redirectErrorStream(true).start()
        return try {
            process.outputStream.use { os -> apk.inputStream().use { it.copyTo(os) } }
            val finished = ProcessCompat.waitFor(process, 90_000L)
            val output = process.inputStream.bufferedReader().readText()
            finished && process.exitValue() == 0 && output.contains("Success")
        } catch (_: Exception) {
            false
        } finally {
            process.destroy()
        }
    }

    /** 没有 Root 时交给系统安装器；未允许「安装未知应用」时返回 false，由界面先引导去开启。 */
    fun canUseSystemInstaller(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesSettingsIntent(context: Context): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun systemInstallIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
