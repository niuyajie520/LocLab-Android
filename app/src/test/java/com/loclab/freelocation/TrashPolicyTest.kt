package com.loclab.freelocation

import com.loclab.freelocation.data.store.LocLabSchema
import com.loclab.freelocation.trash.TrashPolicy
import com.loclab.freelocation.trash.TrashTable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashPolicyTest {

    private val dayMs = 24L * 60L * 60L * 1000L

    @Test
    fun sevenDayExpiryBoundaryAndRemainingDays() {
        val deletedAt = 1_700_000_000_000L
        assertFalse(TrashPolicy.isExpired(0L, deletedAt + 30 * dayMs))
        assertFalse(TrashPolicy.isExpired(deletedAt, deletedAt + 6 * dayMs))
        assertEquals(1, TrashPolicy.remainingDays(deletedAt, deletedAt + 6 * dayMs))
        assertEquals(7, TrashPolicy.remainingDays(deletedAt, deletedAt + 1000L))
        assertTrue(TrashPolicy.isExpired(deletedAt, deletedAt + 7 * dayMs))
        assertEquals(0, TrashPolicy.remainingDays(deletedAt, deletedAt + 7 * dayMs))
        assertEquals(0, TrashPolicy.remainingDays(deletedAt, deletedAt + 10 * dayMs))
        assertEquals(deletedAt + 7 * dayMs, TrashPolicy.expiresAt(deletedAt))
        assertEquals(1_000_000L * dayMs - 7 * dayMs, TrashPolicy.expiryCutoff(1_000_000L * dayMs))
    }

    @Test
    fun schemaCoversEveryTrashTable() {
        val sql = LocLabSchema.v3SoftDelete()
        TrashTable.entries.forEach { t ->
            assertTrue(t.tableName in LocLabSchema.SOFT_DELETE_TABLES)
            assertTrue(sql.any { it == "ALTER TABLE ${t.tableName} ADD COLUMN deleted_at INTEGER NOT NULL DEFAULT 0" })
            assertTrue(sql.any { it.contains("ON ${t.tableName}(deleted_at)") })
        }
        assertEquals(TrashTable.entries.size, LocLabSchema.SOFT_DELETE_TABLES.size)
    }
}
