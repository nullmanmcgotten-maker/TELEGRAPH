package com.example

import com.example.data.TelegramDataRepository
import com.example.model.formatBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TeleGrabUnitTest {

    @Test
    fun testFormatBytes() {
        assertEquals("0 B", formatBytes(0L))
        assertEquals("500 B", formatBytes(500L))
        assertEquals("1.00 KB", formatBytes(1024L))
        assertEquals("1.00 MB", formatBytes(1024L * 1024L))
        assertEquals("1.50 GB", formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun testRepositoryStartsEmpty() {
        val repo = TelegramDataRepository()
        assertTrue("No demo groups", repo.groups.value.isEmpty())
        assertTrue(repo.getGroupMedia("tg_1").isEmpty())
    }

    @Test
    fun testRepositoryStartsSignedOut() {
        val repo = TelegramDataRepository()
        assertEquals(null, repo.currentUser.value)
    }
}
