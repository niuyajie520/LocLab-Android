package com.loclab.freelocation.sync

/** 同步方式。id 写进同步记录，不能改。 */
enum class SyncBackend(val id: String) {
    CLOUD_DRIVE_SAF("saf"),
    WEBDAV("webdav"),
    GITHUB_GIST("gist");

    companion object {
        fun fromId(raw: String?): SyncBackend? = entries.firstOrNull { it.id == raw }
    }
}

/** 失败原因。界面按 code 显示本地化文案，[detail] 只放 HTTP 状态码或异常类名，不含 URL 和密钥。 */
enum class SyncErrorCode {
    NOT_CONFIGURED,
    NO_PERMISSION,
    INSECURE_URL,
    AUTH,
    NOT_FOUND,
    NOT_A_BACKUP,
    HTTP,
    NETWORK,
    IO
}

data class SyncError(val code: SyncErrorCode, val detail: String = "")

data class CloudFileMeta(
    val name: String,
    val updatedAt: Long,
    val sizeBytes: Long
)

/** 拉取结果只有三种：拿到了、云端还没有（首次同步）、出错。只有 [Empty] 才允许直接上传本地数据。 */
sealed class PullResult {
    data class Found(val json: String) : PullResult()
    object Empty : PullResult()
    data class Failed(val error: SyncError) : PullResult()
}

sealed class PushResult {
    data class Ok(val historyCount: Int = 0) : PushResult()
    data class Failed(val error: SyncError) : PushResult()
}

interface CloudSyncBackend {
    val kind: SyncBackend

    /** 只检查能不能访问，不改任何数据。null = 正常。 */
    suspend fun test(): SyncError?
    suspend fun pull(): PullResult
    suspend fun push(json: String, keepHistoryCount: Int): PushResult
    suspend fun listHistory(): Result<List<CloudFileMeta>>
}

/** 合并一步的结果，由 [com.loclab.freelocation.data.store.LocLabRepository.mergeRemote] 给出。 */
data class MergeOutcome(val remoteTotal: Int, val addedLocally: Int, val mergedTotal: Int, val mergedJson: String)

sealed class SyncOutcome {
    data class Success(
        val firstSync: Boolean,
        val remoteTotal: Int,
        val addedLocally: Int,
        val mergedTotal: Int,
        val historyCount: Int
    ) : SyncOutcome()

    /** [addedLocally] > 0 表示云端数据已经合并进本机，只是回传失败。 */
    data class Failure(val error: SyncError, val addedLocally: Int = 0) : SyncOutcome()
}

/** 不合并就能判断的“这不是 LocLab 备份”。 */
class NotABackupException : IllegalArgumentException("not a LocLab backup")

object CloudSyncEngine {

    /**
     * 双向合并同步：拉取 → 把云端多出来的写进本机（[merge]）→ 把合并后的完整数据推回云端。
     * 拉取失败（断网、认证失败、超时）直接中止，绝不拿本地数据覆盖云端。
     */
    suspend fun sync(
        backend: CloudSyncBackend,
        keepHistoryCount: Int,
        merge: suspend (remoteJson: String?) -> MergeOutcome
    ): SyncOutcome {
        val remote: String? = when (val p = backend.pull()) {
            is PullResult.Failed -> return SyncOutcome.Failure(p.error)
            PullResult.Empty -> null
            is PullResult.Found -> p.json
        }
        val merged = try {
            merge(remote)
        } catch (_: NotABackupException) {
            return SyncOutcome.Failure(SyncError(SyncErrorCode.NOT_A_BACKUP))
        } catch (e: org.json.JSONException) {
            return SyncOutcome.Failure(SyncError(SyncErrorCode.NOT_A_BACKUP, e.javaClass.simpleName))
        }
        return when (val r = backend.push(merged.mergedJson, keepHistoryCount)) {
            is PushResult.Failed -> SyncOutcome.Failure(r.error, merged.addedLocally)
            is PushResult.Ok -> SyncOutcome.Success(
                firstSync = remote == null,
                remoteTotal = merged.remoteTotal,
                addedLocally = merged.addedLocally,
                mergedTotal = merged.mergedTotal,
                historyCount = r.historyCount
            )
        }
    }

    /** HTTP 状态码 → 错误。 */
    internal fun httpError(code: Int): SyncError = when (code) {
        401, 403 -> SyncError(SyncErrorCode.AUTH, "HTTP $code")
        404, 409 -> SyncError(SyncErrorCode.NOT_FOUND, "HTTP $code")
        else -> SyncError(SyncErrorCode.HTTP, "HTTP $code")
    }

    internal fun networkError(e: Throwable): SyncError = SyncError(SyncErrorCode.NETWORK, e.javaClass.simpleName)
}
