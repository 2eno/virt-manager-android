package dev.virtmanager.android.ui.console

import dev.virtmanager.android.vnc.RfbClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.util.concurrent.CountDownLatch

/** A display that completes the handshake, records what the client sends and then stays silent. */
internal class ConnectedDisplay : RfbClient.Transport {
    private val closed = CountDownLatch(1)
    private val sent = ByteArrayOutputStream()

    private val greeting = ByteArrayOutputStream().also {
        DataOutputStream(it).apply {
            writeBytes("RFB 003.008\n")
            writeByte(1); writeByte(1)            // one security type: None
            writeInt(0)                           // SecurityResult OK
            writeShort(4); writeShort(2); write(ByteArray(16))
            writeInt(0)                           // no desktop name
        }
    }.toByteArray()

    override val input: InputStream = SequenceInputStream(
        ByteArrayInputStream(greeting),
        object : InputStream() {
            override fun read(): Int {
                closed.await()
                return -1
            }
        },
    )
    override val output: OutputStream = sent

    /** Bytes the client has sent so far. */
    val bytesSent get() = sent.size()

    override fun close() = closed.countDown()
}
