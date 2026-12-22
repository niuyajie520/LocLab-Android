package com.loclab.freelocation.sync

import com.loclab.freelocation.data.store.BackupBundle
import com.loclab.freelocation.data.store.BackupJsonCodec

/**
 * 云同步的合并规则，纯 JVM。不另造 JSON 格式：两边都走 [BackupJsonCodec]，判重也用它的
 * [BackupJsonCodec.newItemsOnly]，所以和“导入备份”的结果完全一致。
 */
object BackupMerger {

    /** [toInsert] 是云端有、本机（含回收站）没有的条目。 */
    data class Plan(val remoteTotal: Int, val toInsert: BackupBundle)

    /**
     * @param existing 本机全部数据，**包括回收站**：删掉的条目不会被云端副本加回来。
     * @param remoteJson 云端备份；null/空白表示云端还没有（首次同步）。
     * @throws NotABackupException 云端文件不是 LocLab 备份（防止把选错的文件当空备份覆盖掉）。
     */
    fun plan(existing: BackupBundle, remoteJson: String?): Plan {
        if (remoteJson.isNullOrBlank()) return Plan(0, BackupBundle())
        if (!BackupJsonCodec.looksLikeBackup(remoteJson)) throw NotABackupException()
        val incoming = BackupJsonCodec.decode(remoteJson)
        return Plan(incoming.size, BackupJsonCodec.newItemsOnly(existing, incoming))
    }
}
