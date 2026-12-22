package com.loclab.freelocation.sync

import android.content.Context
import android.net.Uri
import com.loclab.freelocation.data.store.LocLabRepository

/** 按配置创建各同步方式的客户端，跑一次同步并写同步记录。 */
class CloudSyncManager(context: Context, private val repo: LocLabRepository) {

    private val appContext = context.applicationContext
    val config = CloudSyncConfig(appContext)

    /** 返回客户端，或者为什么建不出来（没配置 / 地址不安全）。 */
    fun backendFor(kind: SyncBackend): Pair<CloudSyncBackend?, SyncError?> = when (kind) {
        SyncBackend.CLOUD_DRIVE_SAF -> {
            val raw = config.safUri
            if (raw.isBlank()) null to SyncError(SyncErrorCode.NOT_CONFIGURED)
            else CloudDriveSafSync(appContext, Uri.parse(raw), config.safIsFolder) to null
        }
        SyncBackend.WEBDAV -> {
            val (url, err) = WebDavSyncClient.parseBaseUrl(config.webDavUrl)
            if (url == null) null to SyncError(err ?: SyncErrorCode.NOT_CONFIGURED)
            else WebDavSyncClient(url, config.webDavUser, config.webDavPassword) to null
        }
        SyncBackend.GITHUB_GIST -> {
            val token = config.githubToken
            if (token.isBlank()) null to SyncError(SyncErrorCode.NOT_CONFIGURED)
            else GitHubGistSyncClient(token, config.gistId, onGistIdChanged = { config.gistId = it }) to null
        }
    }

    suspend fun test(kind: SyncBackend): SyncError? {
        val (backend, err) = backendFor(kind)
        return backend?.test() ?: err
    }

    suspend fun sync(kind: SyncBackend): SyncOutcome {
        val (backend, err) = backendFor(kind)
        val outcome = if (backend == null) {
            SyncOutcome.Failure(err ?: SyncError(SyncErrorCode.NOT_CONFIGURED))
        } else {
            CloudSyncEngine.sync(backend, config.historyLimit) { remote -> repo.mergeRemote(remote) }
        }
        config.appendLog(kind, outcome)
        return outcome
    }

    suspend fun listHistory(kind: SyncBackend): Result<List<CloudFileMeta>> {
        val (backend, err) = backendFor(kind)
        return backend?.listHistory() ?: Result.failure(IllegalStateException(err?.code?.name ?: "NOT_CONFIGURED"))
    }
}
