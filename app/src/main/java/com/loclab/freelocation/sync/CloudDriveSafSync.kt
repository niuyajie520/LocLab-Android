package com.loclab.freelocation.sync

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 用系统文件选择器（SAF）同步到 Google Drive / OneDrive / Dropbox / Nextcloud 等云盘 App 提供的位置，
 * 不需要 OAuth、服务器或 SDK。支持两种目标：
 * - 文件夹：放 `loclab_latest.json` + 带时间戳的历史版本（推荐）；
 * - 单个文件：直接覆盖这个文件。
 */
class CloudDriveSafSync(
    context: Context,
    private val uri: Uri,
    private val isFolder: Boolean
) : CloudSyncBackend {

    override val kind = SyncBackend.CLOUD_DRIVE_SAF

    private val appContext = context.applicationContext
    private val resolver: ContentResolver get() = appContext.contentResolver

    override suspend fun test(): SyncError? = withContext(Dispatchers.IO) {
        if (!hasPersistedPermission(appContext, uri)) return@withContext SyncError(SyncErrorCode.NO_PERMISSION)
        try {
            if (isFolder) {
                val dir = DocumentFile.fromTreeUri(appContext, uri)
                if (dir != null && dir.exists() && dir.canWrite()) null else SyncError(SyncErrorCode.NOT_FOUND)
            } else {
                val readable = resolver.openInputStream(uri)?.use { true } ?: false
                if (readable) null else SyncError(SyncErrorCode.NOT_FOUND)
            }
        } catch (e: SecurityException) {
            SyncError(SyncErrorCode.NO_PERMISSION, e.javaClass.simpleName)
        } catch (e: FileNotFoundException) {
            SyncError(SyncErrorCode.NOT_FOUND, e.javaClass.simpleName)
        } catch (e: IOException) {
            SyncError(SyncErrorCode.IO, e.javaClass.simpleName)
        }
    }

    override suspend fun pull(): PullResult = withContext(Dispatchers.IO) {
        if (!hasPersistedPermission(appContext, uri)) return@withContext PullResult.Failed(SyncError(SyncErrorCode.NO_PERMISSION))
        guarded({ PullResult.Failed(it) }) {
            val target: Uri = if (isFolder) {
                val dir = DocumentFile.fromTreeUri(appContext, uri)
                if (dir == null || !dir.exists()) return@guarded PullResult.Failed(SyncError(SyncErrorCode.NOT_FOUND))
                // 没有 latest 就退而用最新的历史版本；都没有就是首次同步
                val doc = dir.findFile(LATEST_FILE_NAME)
                    ?: dir.listFiles().filter { it.isFile && isHistoryName(it.name) }.maxByOrNull { it.name.orEmpty() }
                    ?: return@guarded PullResult.Empty
                doc.uri
            } else {
                uri
            }
            val text = resolver.openInputStream(target)?.use { it.bufferedReader(Charsets.UTF_8).readText() }
                ?: return@guarded PullResult.Failed(SyncError(SyncErrorCode.NOT_FOUND))
            // 刚新建的空文件：首次同步
            if (text.isBlank()) PullResult.Empty else PullResult.Found(text)
        }
    }

    override suspend fun push(json: String, keepHistoryCount: Int): PushResult = withContext(Dispatchers.IO) {
        if (!hasPersistedPermission(appContext, uri)) return@withContext PushResult.Failed(SyncError(SyncErrorCode.NO_PERMISSION))
        val bytes = json.toByteArray(Charsets.UTF_8)
        guarded({ PushResult.Failed(it) }) {
            if (!isFolder) {
                writeTruncating(uri, bytes)
                return@guarded PushResult.Ok(0)
            }
            val dir = DocumentFile.fromTreeUri(appContext, uri)
            if (dir == null || !dir.exists() || !dir.canWrite()) return@guarded PushResult.Failed(SyncError(SyncErrorCode.NOT_FOUND))
            val latest = dir.findFile(LATEST_FILE_NAME) ?: dir.createFile(MIME_JSON, LATEST_FILE_NAME)
                ?: return@guarded PushResult.Failed(SyncError(SyncErrorCode.IO, "createFile"))
            writeTruncating(latest.uri, bytes)

            var kept = 0
            if (keepHistoryCount > 0) {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                dir.createFile(MIME_JSON, "$HISTORY_PREFIX$stamp$HISTORY_SUFFIX")?.let { runCatching { writeTruncating(it.uri, bytes) } }
                val history = dir.listFiles().filter { it.isFile && isHistoryName(it.name) }.sortedByDescending { it.name.orEmpty() }
                history.drop(keepHistoryCount).forEach { runCatching { it.delete() } }
                kept = history.size.coerceAtMost(keepHistoryCount)
            }
            PushResult.Ok(kept)
        }
    }

    override suspend fun listHistory(): Result<List<CloudFileMeta>> = withContext(Dispatchers.IO) {
        runCatching {
            if (!isFolder) {
                val size = resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
                } ?: -1L
                return@runCatching listOf(CloudFileMeta(displayName(appContext, uri, false), 0L, size))
            }
            val dir = DocumentFile.fromTreeUri(appContext, uri) ?: return@runCatching emptyList()
            dir.listFiles()
                .filter { it.isFile && (isHistoryName(it.name) || it.name == LATEST_FILE_NAME) }
                .sortedByDescending { it.lastModified() }
                .map { CloudFileMeta(it.name.orEmpty(), it.lastModified(), it.length()) }
        }
    }

    /**
     * 覆盖写入。各家提供方支持的模式不一样：先试 "wt"（截断），不支持再试 "rwt"，最后才用 "w"
     * （个别提供方的 "w" 不截断，所以排最后）。
     */
    private fun writeTruncating(target: Uri, bytes: ByteArray) {
        var last: Exception? = null
        for (mode in WRITE_MODES) {
            val out: OutputStream? = try {
                resolver.openOutputStream(target, mode)
            } catch (e: IllegalArgumentException) {
                last = e; null
            } catch (e: UnsupportedOperationException) {
                last = e; null
            } catch (e: FileNotFoundException) {
                last = e; null
            }
            if (out != null) {
                out.use { it.write(bytes) }
                return
            }
        }
        throw last as? IOException ?: IOException(last?.javaClass?.simpleName ?: "openOutputStream")
    }

    private inline fun <T> guarded(onError: (SyncError) -> T, block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        onError(SyncError(SyncErrorCode.NO_PERMISSION, e.javaClass.simpleName))
    } catch (e: FileNotFoundException) {
        onError(SyncError(SyncErrorCode.NOT_FOUND, e.javaClass.simpleName))
    } catch (e: IOException) {
        onError(SyncError(SyncErrorCode.IO, e.javaClass.simpleName))
    } catch (e: IllegalArgumentException) {
        onError(SyncError(SyncErrorCode.NOT_FOUND, e.javaClass.simpleName))
    }

    companion object {
        const val LATEST_FILE_NAME = "loclab_latest.json"
        const val DEFAULT_FILE_NAME = "loclab_cloud_sync.json"
        const val MIME_JSON = "application/json"
        private const val HISTORY_PREFIX = "loclab_history_"
        private const val HISTORY_SUFFIX = ".json"
        private val WRITE_MODES = arrayOf("wt", "rwt", "w")

        private fun isHistoryName(name: String?): Boolean =
            name != null && name.startsWith(HISTORY_PREFIX) && name.endsWith(HISTORY_SUFFIX)

        /** 选完位置后调用：拿持久读写权限，重启后还能用。拿不到写权限就算失败。 */
        fun persistPermission(context: Context, uri: Uri): Boolean = runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            true
        }.getOrDefault(false)

        /** 换了位置时把旧的持久权限还回去，避免越攒越多（系统有上限）。 */
        fun releasePermission(context: Context, uri: Uri) {
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }

        fun hasPersistedPermission(context: Context, uri: Uri): Boolean =
            context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission && it.isWritePermission }

        fun displayName(context: Context, uri: Uri, isFolder: Boolean): String = runCatching {
            if (isFolder) {
                DocumentFile.fromTreeUri(context, uri)?.name
            } else {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }
        }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment.orEmpty() }

        /** 常见云盘的 DocumentsProvider authority → 名称；不认识的返回 null，界面显示“系统文件”。 */
        fun providerLabel(uri: Uri): String? {
            val a = uri.authority.orEmpty()
            return when {
                a.startsWith("com.google.android.apps.docs") -> "Google Drive"
                a.startsWith("com.microsoft.skydrive") -> "OneDrive"
                a.startsWith("com.dropbox") -> "Dropbox"
                a.contains("nextcloud") -> "Nextcloud"
                a.contains("owncloud") -> "ownCloud"
                a.contains("synology") -> "Synology"
                else -> null
            }
        }
    }
}
