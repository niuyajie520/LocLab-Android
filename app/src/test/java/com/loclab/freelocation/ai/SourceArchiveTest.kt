package com.loclab.freelocation.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SourceArchiveTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun archive(): SourceArchive {
        val f = tmp.newFile()
        ZipOutputStream(f.outputStream()).use { z ->
            for ((p, t) in mapOf(
                "AGENTS.md" to "说明", "app/a/Geo.kt" to "package a\nfun Distance() = 1\n// distance", "app/b/Geo.kt" to "x",
                "app/b/One.kt" to "one\ntwo\nthree", "app/logo.png" to "distance",
            )) {
                z.putNextEntry(ZipEntry("Repo-main/$p")); z.write(t.toByteArray()); z.closeEntry()
            }
        }
        return SourceArchive(f, "main")
    }

    @Test
    fun listsSearchesAndReads() {
        val a = archive()
        assertEquals(listOf("AGENTS.md", "app/"), a.list(""))
        assertEquals(listOf("Geo.kt", "One.kt"), a.list("/app/b/"))
        assertEquals(listOf("app/a/Geo.kt:2", "app/a/Geo.kt:3"), a.search("distance", "", 9).map { "${it.path}:${it.line}" })
        assertEquals(1, a.search("distance", "", 1).size)
        assertEquals(Triple("app/b/One.kt", "2\ttwo\n", 3), a.read("One.kt", 2, 1))
        assertNull("同名文件要给完整路径", a.read("Geo.kt", 1, 10))
        assertNull(a.read("app/logo.png", 1, 10))
    }
}
