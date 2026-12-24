package dev.virtmanager.android.ui.console

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Records each chunk after a short delay, and how many threads were writing at the same time. */
internal class SlowOutputStream : OutputStream() {
    private val chunks = LinkedBlockingQueue<String>()
    private val writing = AtomicInteger()
    val maxConcurrent = AtomicInteger()

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        val now = writing.incrementAndGet()
        maxConcurrent.updateAndGet { maxOf(it, now) }
        Thread.sleep(1)
        chunks.add(String(b, off, len, Charsets.UTF_8))
        writing.decrementAndGet()
    }

    /** The first [count] chunks, or fewer if the next one takes longer than 5 seconds. */
    fun awaitChunks(count: Int): List<String> =
        generateSequence { chunks.poll(5, TimeUnit.SECONDS) }.take(count).toList()
}

class SerialWriterTest {

    @Test fun aThousandChunksArriveCompleteAndInOrder() = runBlocking {
        val output = SlowOutputStream()
        val writer = SerialWriter(output)
        val job = launch(Dispatchers.IO) { writer.run { throw AssertionError(it) } }

        val chunks = (0 until 1000).map { "$it;" }
        chunks.forEach { writer.write(it.toByteArray()) }

        assertEquals(chunks, output.awaitChunks(chunks.size))
        assertEquals("concurrent writers", 1, output.maxConcurrent.get())
        writer.close()
        withTimeout(5_000) { job.join() }
    }

    @Test fun theFirstFailureIsReportedOnceAndEndsTheWriter() = runBlocking {
        val attempts = AtomicInteger()
        val writer = SerialWriter(object : OutputStream() {
            override fun write(b: Int) {
                attempts.incrementAndGet()
                throw IOException("boom")
            }
        })
        writer.write(byteArrayOf(1))
        writer.write(byteArrayOf(2))

        val errors = mutableListOf<String?>()
        withTimeout(5_000) { writer.run { errors += it.message } }

        assertEquals(listOf<String?>("boom"), errors)
        assertEquals(1, attempts.get())
    }
}
