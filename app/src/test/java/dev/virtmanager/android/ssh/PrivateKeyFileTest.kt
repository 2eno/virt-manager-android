package dev.virtmanager.android.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class PrivateKeyFileTest {
    private val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----"

    /** An endless file that counts how many bytes were read from it. */
    private class Endless : InputStream() {
        var read = 0L
        override fun read(): Int { read++; return 'A'.code }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            b.fill('A'.code.toByte(), off, off + len)
            read += len
            return len
        }
    }

    private fun read(text: String) = PrivateKeyFile.read(ByteArrayInputStream(text.toByteArray()))

    @Test fun readsAKeyTrimmedWithOneTrailingNewline() {
        assertEquals("$key\n", read("\r\n  $key\r\n\r\n"))
    }

    @Test fun acceptsPemKeysToo() {
        val rsa = "-----BEGIN RSA PRIVATE KEY-----\nMIIEow==\n-----END RSA PRIVATE KEY-----"
        val pkcs8 = "-----BEGIN ENCRYPTED PRIVATE KEY-----\nMIIFHz==\n-----END ENCRYPTED PRIVATE KEY-----"
        assertEquals("$rsa\n", read(rsa))
        assertEquals("$pkcs8\n", read(pkcs8))
    }

    @Test fun acceptsAKeyOfExactlyTheLimit() {
        val padded = key + "\n" + " ".repeat(PrivateKeyFile.MAX_BYTES - key.length - 2) + "\n"
        assertEquals(PrivateKeyFile.MAX_BYTES, padded.toByteArray().size)
        assertEquals("$key\n", read(padded))
    }

    @Test fun rejectsALargerFileWithoutReadingAllOfIt() {
        val file = Endless()
        val e = assertThrows(PrivateKeyFile.NotAKeyException::class.java) { PrivateKeyFile.read(file) }
        assertTrue(e.message, e.message!!.contains("larger than 64 KiB"))
        assertEquals(PrivateKeyFile.MAX_BYTES + 1L, file.read)
    }

    @Test fun rejectsAFileOneByteOverTheLimit() {
        val padded = key + "\n" + " ".repeat(PrivateKeyFile.MAX_BYTES - key.length - 1) + "\n"
        assertEquals(PrivateKeyFile.MAX_BYTES + 1, padded.toByteArray().size)
        assertThrows(PrivateKeyFile.NotAKeyException::class.java) { read(padded) }
    }

    @Test fun rejectsBinaryContentEvenWithAKeyMarker() {
        val binary = byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 0xff.toByte(), 0xfe.toByte(), 0x00) + key.toByteArray()
        val e = assertThrows(PrivateKeyFile.NotAKeyException::class.java) { PrivateKeyFile.read(ByteArrayInputStream(binary)) }
        assertTrue(e.message, e.message!!.contains("not a text file"))
    }

    @Test fun rejectsTextWithoutAPrivateKey() {
        val publicKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl user@host"
        val certificate = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
        for (text in listOf(publicKey, certificate, "")) {
            val e = assertThrows(PrivateKeyFile.NotAKeyException::class.java) { read(text) }
            assertTrue(e.message, e.message!!.contains("PRIVATE KEY"))
        }
    }
}
