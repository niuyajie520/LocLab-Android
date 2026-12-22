package com.loclab.freelocation

import com.loclab.freelocation.sync.CloudFileMeta
import com.loclab.freelocation.sync.CloudSyncBackend
import com.loclab.freelocation.sync.CloudSyncEngine
import com.loclab.freelocation.sync.MergeOutcome
import com.loclab.freelocation.sync.NotABackupException
import com.loclab.freelocation.sync.PullResult
import com.loclab.freelocation.sync.PushResult
import com.loclab.freelocation.sync.SyncBackend
import com.loclab.freelocation.sync.SyncError
import com.loclab.freelocation.sync.SyncErrorCode
import com.loclab.freelocation.sync.SyncOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 同步流程：只有“云端确实为空”才直接上传；任何拉取失败都不能覆盖云端。 */
class CloudSyncEngineTest {

    private class FakeBackend(var pullResult: PullResult, var pushResult: PushResult = PushResult.Ok(3)) : CloudSyncBackend {
        override val kind = SyncBackend.WEBDAV
        var pushed: String? = null
        override suspend fun test(): SyncError? = null
        override suspend fun pull() = pullResult
        override suspend fun push(json: String, keepHistoryCount: Int): PushResult { pushed = json; return pushResult }
        override suspend fun listHistory() = Result.success(emptyList<CloudFileMeta>())
    }

    private fun merger(added: Int = 0) = { remote: String? ->
        MergeOutcome(remoteTotal = if (remote == null) 0 else 5, addedLocally = added, mergedTotal = 7, mergedJson = "MERGED")
    }

    @Test
    fun networkFailureNeverPushes() = runBlocking {
        val b = FakeBackend(PullResult.Failed(SyncError(SyncErrorCode.NETWORK)))
        val out = CloudSyncEngine.sync(b, 7) { merger()(it) }
        assertEquals(SyncErrorCode.NETWORK, (out as SyncOutcome.Failure).error.code)
        assertNull("must not overwrite the cloud", b.pushed)
    }

    @Test
    fun authFailureNeverPushes() = runBlocking {
        val b = FakeBackend(PullResult.Failed(SyncError(SyncErrorCode.AUTH, "HTTP 401")))
        CloudSyncEngine.sync(b, 7) { merger()(it) }
        assertNull(b.pushed)
    }

    @Test
    fun emptyRemoteIsFirstSyncAndPushesLocal() = runBlocking {
        val b = FakeBackend(PullResult.Empty)
        var seen: String? = "unset"
        val out = CloudSyncEngine.sync(b, 7) { seen = it; merger()(it) }
        assertNull(seen)
        assertEquals("MERGED", b.pushed)
        assertTrue((out as SyncOutcome.Success).firstSync)
        assertEquals(3, out.historyCount)
    }

    @Test
    fun foundRemoteIsMergedThenPushed() = runBlocking {
        val b = FakeBackend(PullResult.Found("REMOTE"))
        var seen: String? = null
        val out = CloudSyncEngine.sync(b, 7) { seen = it; merger(added = 2)(it) }
        assertEquals("REMOTE", seen)
        assertEquals("MERGED", b.pushed)
        out as SyncOutcome.Success
        assertEquals(false, out.firstSync)
        assertEquals(2, out.addedLocally)
        assertEquals(7, out.mergedTotal)
    }

    @Test
    fun notABackupIsNotOverwritten() = runBlocking {
        val b = FakeBackend(PullResult.Found("""{"something":"else"}"""))
        val out = CloudSyncEngine.sync(b, 7) { throw NotABackupException() }
        assertEquals(SyncErrorCode.NOT_A_BACKUP, (out as SyncOutcome.Failure).error.code)
        assertNull(b.pushed)
    }

    @Test
    fun pushFailureReportsWhatWasMergedLocally() = runBlocking {
        val b = FakeBackend(PullResult.Found("R"), PushResult.Failed(SyncError(SyncErrorCode.NETWORK)))
        val out = CloudSyncEngine.sync(b, 7) { merger(added = 4)(it) }
        out as SyncOutcome.Failure
        assertEquals(4, out.addedLocally)
    }
}
