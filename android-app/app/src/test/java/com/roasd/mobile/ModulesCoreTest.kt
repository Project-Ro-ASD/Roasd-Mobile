package com.roasd.mobile

import com.roasd.mobile.core.SyncEntry
import com.roasd.mobile.modules.ClipboardHistoryBuffer
import com.roasd.mobile.modules.ClipboardHistoryItem
import com.roasd.mobile.modules.ClipboardPrivacyFilter
import com.roasd.mobile.modules.M02ResumableTransfer
import com.roasd.mobile.modules.M03DropZoneSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ModulesCoreTest {

    @Test
    fun clipboardPrivacyFilterBlocksSensitiveItemsAndAllowsNormalText() {
        assertTrue(ClipboardPrivacyFilter.isSensitive("anything", androidMarkedSensitive = true))
        assertTrue(ClipboardPrivacyFilter.isSensitive("normal text", false, sourcePackage = "com.x8bit.bitwarden"))
        assertTrue(ClipboardPrivacyFilter.isSensitive("ghp_1234567890abcdefghij1234567890", false))
        assertTrue(ClipboardPrivacyFilter.isSensitive("-----BEGIN OPENSSH PRIVATE KEY-----", false))
        assertTrue(ClipboardPrivacyFilter.isSensitive("P@ssw0rd!SuperStr0ng#99", false))

        assertFalse(ClipboardPrivacyFilter.isSensitive("Merhaba Fedora, notlar hazır!", false))
        assertFalse(ClipboardPrivacyFilter.isSensitive("https://fedoraproject.org/workstation/", false))
    }

    @Test
    fun clipboardHistoryBufferCapsAtTwentyAndDeduplicates() {
        val buf = ClipboardHistoryBuffer(20)
        for (i in 1..25) {
            buf.add(ClipboardHistoryItem(mimeType = "text/plain", text = "item-$i"))
        }
        val snap = buf.snapshot()
        assertEquals(20, snap.size)
        assertEquals("item-25", snap.first().text)
        assertEquals("item-6", snap.last().text)

        // Adding duplicate moves it to top without growing size
        buf.add(ClipboardHistoryItem(mimeType = "text/plain", text = "item-10"))
        val deduped = buf.snapshot()
        assertEquals(20, deduped.size)
        assertEquals("item-10", deduped.first().text)
    }

    @Test
    fun dropZoneManifestDiffDetectsPushPullAndUnchanged() {
        val local = listOf(
            SyncEntry("same.png", "aaa", 100, 1000),
            SyncEntry("only_local.txt", "bbb", 50, 2000),
            SyncEntry("newer_local.md", "ccc2", 75, 3000),
            SyncEntry("older_local.md", "ddd1", 40, 1500)
        )
        val remote = listOf(
            SyncEntry("same.png", "aaa", 100, 1000),
            SyncEntry("only_remote.pdf", "eee", 500, 2500),
            SyncEntry("newer_local.md", "ccc1", 70, 2000),
            SyncEntry("older_local.md", "ddd2", 45, 4000)
        )

        val diff = M03DropZoneSync.diffManifests(local, remote)
        assertEquals(listOf("same.png"), diff.unchanged.map { it.relativePath })
        assertEquals(setOf("only_local.txt", "newer_local.md"), diff.toPush.map { it.relativePath }.toSet())
        assertEquals(setOf("only_remote.pdf", "older_local.md"), diff.toPull.map { it.relativePath }.toSet())
    }

    @Test
    fun resumableTransferSha256MatchesStandardVector() {
        val (hex, size) = M02ResumableTransfer.computeStreamSha256(
            ByteArrayInputStream("abc".toByteArray(Charsets.UTF_8))
        )
        assertEquals(3L, size)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex)
    }
}
