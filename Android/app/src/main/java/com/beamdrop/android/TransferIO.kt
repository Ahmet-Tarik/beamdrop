package com.beamdrop.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

internal fun formatTransferSpeed(bytesPerSec: Long): String = when {
    bytesPerSec >= 1_000_000_000 -> String.format(Locale.ROOT, "%.1f GB/s", bytesPerSec / 1e9)
    bytesPerSec >= 1_000_000 -> String.format(Locale.ROOT, "%.1f MB/s", bytesPerSec / 1e6)
    bytesPerSec >= 1_000 -> String.format(Locale.ROOT, "%.1f KB/s", bytesPerSec / 1e3)
    else -> "${bytesPerSec.coerceAtLeast(0)} B/s"
}

internal class TransferProgress(
    private val total: Int,
    private val clock: () -> Long = System::nanoTime,
    private val publish: (Float, Long) -> Unit,
) {
    private var startedAt = clock()
    private var sampleBytes = 0L
    private var completed = 0
    private var speed = 0L

    @Synchronized
    fun record(bytes: Int) {
        sampleBytes += bytes
        val now = clock()
        val elapsed = now - startedAt
        if (elapsed > 0 && (elapsed >= 500_000_000L || speed == 0L)) {
            speed = (sampleBytes * 1e9 / elapsed).toLong()
            if (elapsed >= 500_000_000L) {
                sampleBytes = 0
                startedAt = now
            }
        }
        completed++
        publish(completed.toFloat() / total, speed)
    }
}

internal fun writeChunkAt(channel: FileChannel, index: Int, chunkSize: Int, bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    var offset = index.toLong() * chunkSize
    while (buffer.hasRemaining()) {
        val written = channel.write(buffer, offset)
        if (written <= 0) throw IOException("Dosya yazılamadı")
        offset += written
    }
}

internal suspend fun downloadChunks(
    total: Int,
    parallelism: Int,
    fetch: suspend (Int) -> ByteArray,
    consume: (Int, ByteArray) -> Int,
) = coroutineScope {
    val slots = Semaphore(parallelism)
    repeat(total) { index ->
        slots.acquire()
        launch(Dispatchers.IO) {
            repeat(consume(index, fetch(index))) { slots.release() }
        }
    }
}

internal class OrderedChunkWriter(private val output: OutputStream) {
    private var next = 0
    private val pending = HashMap<Int, ByteArray>()

    // Each queued chunk retains its download permit until its bytes are written.
    @Synchronized
    fun write(index: Int, bytes: ByteArray): Int {
        pending[index] = bytes
        val start = next
        while (true) {
            val ready = pending.remove(next) ?: break
            output.write(ready)
            next++
        }
        return next - start
    }
}
