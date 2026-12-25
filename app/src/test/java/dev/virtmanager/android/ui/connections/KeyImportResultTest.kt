package dev.virtmanager.android.ui.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** Tests for [readPrivateKeyFile]. */
class KeyImportResultTest {

    @Test fun validOpenSshKey() {
        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAA\n-----END OPENSSH PRIVATE KEY-----\n"
        val result = readPrivateKeyFile(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8)))
        assertTrue(result is KeyImportResult.Success)
        if (result is KeyImportResult.Success) {
            assertEquals(pem.trim(), result.text)
        }
    }

    @Test fun validPemKey() {
        val pem = "-----BEGIN PRIVATE KEY-----\nMIIEvgIBADANBg...\n-----END PRIVATE KEY-----\n"
        val result = readPrivateKeyFile(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8)))
        assertTrue(result is KeyImportResult.Success)
        if (result is KeyImportResult.Success) {
            assertEquals(pem.trim(), result.text)
        }
    }

    @Test fun validSshPrivateKey() {
        val pem = "-----BEGIN SSH PRIVATE KEY-----\nsomekeydata\n-----END SSH PRIVATE KEY-----\n"
        val result = readPrivateKeyFile(ByteArrayInputStream(pem.toByteArray(Charsets.UTF_8)))
        assertTrue(result is KeyImportResult.Success)
    }

    @Test fun oversizedFileRejected() {
        val stream = ByteArrayInputStream("x".repeat(128 * 1024).toByteArray(Charsets.UTF_8))
        val result = readPrivateKeyFile(stream)
        assertEquals(KeyImportResult.FileTooLarge(64 * 1024L), result)
        // Only one byte past the limit is read, the rest stays in the stream.
        assertEquals(64 * 1024 - 1, stream.available())
    }

    @Test fun binaryInputRejected() {
        // Byte sequence 0xFF 0xFE is invalid UTF-8.
        val binary = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00)
        val result = readPrivateKeyFile(ByteArrayInputStream(binary))
        assertEquals(KeyImportResult.NotUtf8, result)
    }

    @Test fun multipleBinaryBytesRejected() {
        // Repeated invalid UTF-8 continuation bytes.
        val binary = ByteArray(128) { 0xFF.toByte() }
        val result = readPrivateKeyFile(ByteArrayInputStream(binary))
        assertEquals(KeyImportResult.NotUtf8, result)
    }

    @Test fun noPrivateKeyMarker() {
        val text = "this is a plain text file with no crypto\n"
        val result = readPrivateKeyFile(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        assertEquals(KeyImportResult.MissingPrivateKeyMarker, result)
    }

    @Test fun isoContentRejected() {
        // Simulate a small ISO file header (no key marker).
        val isoHeader = ByteArray(512) { it.toByte() }
        val result = readPrivateKeyFile(ByteArrayInputStream(isoHeader))
        assertTrue(
            when (result) {
                is KeyImportResult.NotUtf8 -> true
                is KeyImportResult.MissingPrivateKeyMarker -> true
                else -> false
            },
        )
    }

    @Test fun emptyFileRejected() {
        val result = readPrivateKeyFile(ByteArrayInputStream(ByteArray(0)))
        assertEquals(KeyImportResult.MissingPrivateKeyMarker, result)
    }

    @Test fun exactlyMaxSizeWithKeyMarker() {
        // Exactly 64 KiB containing a key marker near the start.
        val marker = "-----BEGIN OPENSSH PRIVATE KEY-----\n"
        val padding = " ".repeat((64 * 1024) - marker.length)
        val data = marker + padding
        val result = readPrivateKeyFile(ByteArrayInputStream(data.toByteArray(Charsets.UTF_8)))
        assertTrue(result is KeyImportResult.Success)
    }

    @Test fun oneByteOverMaxSize() {
        val marker = "-----BEGIN OPENSSH PRIVATE KEY-----\n"
        val padding = " ".repeat((64 * 1024) - marker.length + 1)
        val data = marker + padding
        val result = readPrivateKeyFile(ByteArrayInputStream(data.toByteArray(Charsets.UTF_8)))
        assertTrue(result is KeyImportResult.FileTooLarge)
    }

    @Test fun utf8MultiByteCharsInKey() {
        // Valid UTF-8 multi-byte characters (emoji + CJK).
        val text = "-----BEGIN OPENSSH PRIVATE KEY-----\näöü 日本語 🎉\n-----END OPENSSH PRIVATE KEY-----\n"
        val result = readPrivateKeyFile(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        assertTrue(result is KeyImportResult.Success)
    }
}
