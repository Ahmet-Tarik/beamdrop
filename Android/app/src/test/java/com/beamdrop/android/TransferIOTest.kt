package com.beamdrop.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile

class TransferIOTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun positionalDownloadReusesSlotBeforeFirstChunkFinishes() = runBlocking {
        val thirdWritten = CompletableDeferred<Unit>()
        val destination = temp.newFile()
        RandomAccessFile(destination, "rw").use { file ->
            withTimeout(5_000) {
                downloadChunks(3, 2, { index ->
                    if (index == 0) thirdWritten.await()
                    listOf("abc", "def", "g")[index].toByteArray()
                }) { index, bytes ->
                    writeChunkAt(file.channel, index, 3, bytes)
                    if (index == 2) thirdWritten.complete(Unit)
                    1
                }
            }
        }
        assertEquals("abcdefg", destination.readText())
    }

    @Test
    fun sequentialWriterBuffersAndFlushesInOrder() {
        val output = ByteArrayOutputStream()
        val writer = OrderedChunkWriter(output)
        assertEquals(0, writer.write(2, "g".toByteArray()))
        assertEquals(0, writer.write(1, "def".toByteArray()))
        assertEquals(0, output.size())
        assertEquals(3, writer.write(0, "abc".toByteArray()))
        assertEquals("abcdefg", output.toString("UTF-8"))
    }

    @Test
    fun progressTracksActualBytesAndFormatsSpeed() {
        var now = 0L
        val samples = mutableListOf<Pair<Float, Long>>()
        val progress = TransferProgress(2, { now }) { fraction, speed -> samples += fraction to speed }
        now = 500_000_000L
        progress.record(22_600_000)
        now = 1_000_000_000L
        progress.record(200)
        assertEquals(listOf(0.5f to 45_200_000L, 1f to 400L), samples)
        assertEquals("45.2 MB/s", formatTransferSpeed(samples.first().second))
        assertEquals("1.5 KB/s", formatTransferSpeed(1_500))
        assertEquals("400 B/s", formatTransferSpeed(samples.last().second))
        assertEquals("0 B/s", formatTransferSpeed(0))
    }
}
