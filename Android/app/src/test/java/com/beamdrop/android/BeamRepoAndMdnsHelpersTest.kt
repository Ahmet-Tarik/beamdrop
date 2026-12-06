package com.beamdrop.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

class BeamRepoAndMdnsHelpersTest {
    @Test
    fun backoffDelaysClampAt30Seconds() {
        assertEquals(2_000L, computeBackoffDelayMs(0))
        assertEquals(4_000L, computeBackoffDelayMs(1))
        assertEquals(8_000L, computeBackoffDelayMs(2))
        assertEquals(16_000L, computeBackoffDelayMs(3))
        assertEquals(30_000L, computeBackoffDelayMs(4))
        assertEquals(30_000L, computeBackoffDelayMs(20))
    }

    @Test
    fun clipboardEchoWindowExpiresAfter15Seconds() {
        val sent = "hello" to 10_000L
        assertTrue(isClipboardEcho(sent, "hello", 10_500L))
        assertTrue(isClipboardEcho(sent, "hello", 25_000L))
        assertFalse(isClipboardEcho(sent, "hello", 25_001L))
        assertFalse(isClipboardEcho(sent, "other", 10_500L))
        assertFalse(isClipboardEcho(null, "hello", 10_500L))
    }

    @Test
    fun mdnsAttributeMatchingRequiresNonBlankExact16CharPrefixOrFullDigest() {
        val fullCa = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-12345"
        val prefix16 = fullCa.take(16)

        assertTrue(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to prefix16), "ABCD-EF01", fullCa))
        assertTrue(matchesMdnsAttributes(mapOf("fp" to "abcd-ef01", "ca" to fullCa), "ABCD-EF01", fullCa))

        // Reject missing or blank ca when expectedCaFull is known
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01"), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to ""), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to "   "), "ABCD-EF01", fullCa))

        // Reject partial 1-char, 15-char, 17-char, or trailing-garbage CA strings
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to "A"), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to fullCa.take(15)), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to fullCa.take(17)), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to fullCa + "x"), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "9999-0000", "ca" to prefix16), "ABCD-EF01", fullCa))
        assertFalse(matchesMdnsAttributes(mapOf("fp" to "ABCD-EF01", "ca" to "WRONG_CA_PREFIX_"), "ABCD-EF01", fullCa))
    }

    @Test
    fun pairingBootstrapUrlBracketsIpv6Hosts() {
        val ipv6Link = parsePairingLink("https://[2001:db8::1]:8443/#key=abc&ca=def")
        assertEquals("https://[2001:db8::1]:8443", pairingBootstrapUrl(ipv6Link))

        val ipv4Link = parsePairingLink("https://192.168.1.42:8443/#key=abc&ca=def")
        assertEquals("https://192.168.1.42:8443", pairingBootstrapUrl(ipv4Link))
    }

    @Test
    fun selectPreferredHostPrefersIpv4ThenGlobalIpv6() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val globalV6 = InetAddress.getByName("2001:db8::42")
        val lanV4 = InetAddress.getByName("192.168.1.55")

        assertEquals("192.168.1.55", selectPreferredHost(listOf(loopback, linkLocalV6, globalV6, lanV4)))
        assertEquals("2001:db8:0:0:0:0:0:42", selectPreferredHost(listOf(loopback, linkLocalV6, globalV6)))
    }

    @Test
    fun reconcileOffersPreservesCompletedDownloadsAndPrunesStalePendingOffers() {
        val pendingKept = OfferItem("o1", "a.txt", "text/plain", 10, 1, 1.0, phase = Phase.Pending)
        val pendingRemoved = OfferItem("o2", "b.txt", "text/plain", 10, 1, 2.0, phase = Phase.Pending)
        val failedRemoved = OfferItem("o3", "c.txt", "text/plain", 10, 1, 3.0, phase = Phase.Failed)
        val donePreserved = OfferItem("o4", "d.png", "image/png", 10, 1, 4.0, phase = Phase.Done)

        val reconciled = reconcileOffersWithSnapshot(
            listOf(pendingKept, pendingRemoved, failedRemoved, donePreserved),
            snapshotIds = setOf("o1"),
        )
        assertEquals(listOf("o1", "o4"), reconciled.map { it.id })
    }

    @Test
    fun snapshotSyncTrackerProtectsInFlightSseOffersAndRemovals() {
        val tracker = SnapshotSyncTracker()
        val token = tracker.beginFetch()

        // While /api/state is in flight:
        // - "o_new" arrives via SSE file_offer (not in older snapshot)
        // - "o_withdrawn" is cancelled via SSE offer_removed (still in older snapshot)
        // - "o_flash" arrives via SSE then is removed via SSE before snapshot returns
        tracker.recordSseOffer("o_new")
        tracker.recordSseRemoved("o_withdrawn")
        tracker.recordSseOffer("o_flash")
        tracker.recordSseRemoved("o_flash")

        val rawSnapshot = setOf("o_keep", "o_withdrawn")
        val (effectiveSnapshotIds, skipInsertingIds) = tracker.finishFetch(token, rawSnapshot)

        assertTrue("o_new" in effectiveSnapshotIds)
        assertTrue("o_keep" in effectiveSnapshotIds)
        assertFalse("o_withdrawn" in effectiveSnapshotIds)
        assertFalse("o_flash" in effectiveSnapshotIds)
        assertTrue("o_withdrawn" in skipInsertingIds)
        assertTrue("o_flash" in skipInsertingIds)

        val runningNew = OfferItem("o_new", "new.png", "image/png", 10, 1, 5.0, phase = Phase.Running)
        val doneWithdrawn = OfferItem("o_withdrawn", "old.png", "image/png", 10, 1, 2.0, phase = Phase.Done)
        val kept = OfferItem("o_keep", "keep.txt", "text/plain", 10, 1, 1.0, phase = Phase.Pending)
        val reconciled = reconcileOffersWithSnapshot(listOf(runningNew, doneWithdrawn, kept), effectiveSnapshotIds)
        assertEquals(listOf("o_new", "o_withdrawn", "o_keep"), reconciled.map { it.id })
    }

    @Test
    fun incomingMediaNeverAutoDownloadsEvenWithAutoDownloadOrClipboard() {
        val clipboardPhoto = OfferItem("m1", "Pano.png", "image/png", 1024, 1, 1.0, fromClipboard = true)
        val photo = OfferItem("m2", "IMG_001.HEIC", "application/octet-stream", 2048, 1, 2.0, fromClipboard = false)
        val video = OfferItem("m3", "clip.mp4", "video/mp4", 4096, 1, 3.0, fromClipboard = false)
        val pdf = OfferItem("d1", "report.pdf", "application/pdf", 512, 1, 4.0, fromClipboard = false)
        val zip = OfferItem("d2", "bundle.zip", "application/zip", 1024, 1, 5.0, fromClipboard = false)

        assertFalse(shouldAutoDownloadOffer(clipboardPhoto, autoDownload = true))
        assertFalse(shouldAutoDownloadOffer(photo, autoDownload = true))
        assertFalse(shouldAutoDownloadOffer(video, autoDownload = true))
        assertTrue(shouldAutoDownloadOffer(pdf, autoDownload = true))
        assertTrue(shouldAutoDownloadOffer(zip, autoDownload = true))
        assertFalse(shouldAutoDownloadOffer(pdf, autoDownload = false))
    }

    @Test
    fun previewCachePruningRemovesTmpExpiredAndExcessBytesOldestFirst() {
        val dir = Files.createTempDirectory("beamdrop-preview-test").toFile()
        try {
            val now = 1_000_000_000L
            val tmpFile = File(dir, "p_1.jpg.tmp").apply { writeBytes(ByteArray(10)); setLastModified(now) }
            val expiredFile = File(dir, "p_2.jpg").apply { writeBytes(ByteArray(10)); setLastModified(now - 25L * 3600L * 1000L) }
            val oldValid = File(dir, "p_3.mp4").apply { writeBytes(ByteArray(60)); setLastModified(now - 10_000L) }
            val newValid = File(dir, "p_4.mp4").apply { writeBytes(ByteArray(60)); setLastModified(now - 1_000L) }

            prunePreviewCache(dir, nowMs = now, maxAgeMs = 24L * 3600L * 1000L, maxBytes = 100L)

            assertFalse(tmpFile.exists())
            assertFalse(expiredFile.exists())
            assertFalse(oldValid.exists()) // evicted oldest first so total (60) <= 100
            assertTrue(newValid.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun offerItemPreviewVsGalleryStateRemainsDistinctAcrossReconcile() {
        val previewOnly = OfferItem(
            id = "p1",
            name = "photo.jpg",
            mime = "image/jpeg",
            size = 500,
            totalChunks = 1,
            timestamp = 1.0,
            phase = Phase.Done,
            savedUri = null, // placeholder in JVM test
            galleryUri = null,
        )
        assertNull(previewOnly.galleryUri)
        val reconciled = reconcileOffersWithSnapshot(listOf(previewOnly), snapshotIds = emptySet())
        assertEquals(listOf("p1"), reconciled.map { it.id })
    }

    @Test
    fun headerAndUrlHelpersHandleNonAsciiSafely() {
        assertEquals("Galaxy S24", sanitizeHeaderAscii("Galaxy\n S24\r"))
        assertEquals("Android", sanitizeHeaderAscii("ıığğ"))
        assertEquals("My%20Phone", encodeUrlSegment("My Phone"))
        assertEquals(listOf(1, 3), parseMissingChunks("""{"error":"incomplete","missingChunks":[1,3]}"""))
        assertEquals(emptyList<Int>(), parseMissingChunks("not json"))
    }
}
