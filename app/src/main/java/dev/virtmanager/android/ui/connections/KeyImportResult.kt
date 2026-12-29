package dev.virtmanager.android.ui.connections

import java.io.InputStream
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Result of importing a private key file. */
sealed interface KeyImportResult {
    /** Import succeeded with the key material (already trimmed). */
    data class Success(val text: String) : KeyImportResult
    /** File exceeds the maximum allowed size. */
    data class FileTooLarge(val maxSize: Long) : KeyImportResult
    /** File content is not valid UTF-8 text. */
    object NotUtf8 : KeyImportResult
    /** Content does not look like a PEM/OpenSSH private key. */
    object MissingPrivateKeyMarker : KeyImportResult
}

/** Maximum number of bytes to read from an imported key file. */
private const val MaxKeySize = 64 * 1024 // 64 KiB

/**
 * Read and validate an imported private key file.
 *
 * Returns a [KeyImportResult] summarising success or the specific reason for rejection.
 * At most [MaxKeySize] + 1 bytes are read from the stream. The caller is responsible
 * for closing the stream.
 */
fun readPrivateKeyFile(inputStream: InputStream): KeyImportResult {
    // Read up to MaxKeySize + 1 to detect overshoot.
    val buffer = ByteArray(MaxKeySize + 1)
    var total = 0
    while (total < buffer.size) {
        val n = inputStream.read(buffer, total, buffer.size - total)
        if (n < 0) break
        total += n
    }

    if (total > MaxKeySize) {
        return KeyImportResult.FileTooLarge(MaxKeySize.toLong())
    }

    val bytes = buffer.copyOf(total)
    if (!isValidUtf8(bytes)) {
        return KeyImportResult.NotUtf8
    }

    val text = String(bytes, Charsets.UTF_8).trim()

    // Validate that it looks like a PEM / OpenSSH private key.
    if (!text.contains("-----BEGIN")) {
        return KeyImportResult.MissingPrivateKeyMarker
    }

    return KeyImportResult.Success(text)
}

/** Returns `true` when [bytes] can be decoded as valid UTF-8. */
private fun isValidUtf8(bytes: ByteArray): Boolean = try {
    StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(java.nio.ByteBuffer.wrap(bytes))
    true
} catch (_: java.nio.charset.CharacterCodingException) {
    false
}
