package com.loclab.freelocation

import com.loclab.freelocation.util.CacheManager
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class CacheManagerTest {

    @Test
    fun formatBytesHandlesUnits() {
        assertEquals("0 B", CacheManager.formatBytes(-5L))
        assertEquals("512 B", CacheManager.formatBytes(512L))
        assertEquals("1.5 KB", CacheManager.formatBytes(1536L))
        assertEquals("2.0 MB", CacheManager.formatBytes(2L * 1024L * 1024L))
        assertEquals("1.50 GB", CacheManager.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun dirSizeSumsNestedFiles() {
        val root = createTempDirectory("loclab_cache_test").toFile()
        try {
            val sub = File(root, "sub").apply { mkdirs() }
            File(root, "a.bin").writeBytes(ByteArray(100))
            File(sub, "b.bin").writeBytes(ByteArray(250))
            assertEquals(350L, CacheManager.dirSize(root))
            assertEquals(0L, CacheManager.dirSize(File(root, "missing")))
        } finally {
            root.deleteRecursively()
        }
    }
}
