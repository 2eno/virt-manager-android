package dev.virtmanager.android.ssh

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Reads a private key file picked by the user, without loading a wrong, large file into memory. */
object PrivateKeyFile {
    /** Private keys take a few KiB; anything larger is not one. */
    const val MAX_BYTES = 64 * 1024

    /** The file is not a private key; the message tells the user why. */
    class NotAKeyException(message: String) : IllegalArgumentException(message)

    private val marker = Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")

    /**
     * Reads at most [MAX_BYTES] + 1 bytes of [input] and returns the key text, trimmed and ending
     * with a newline. Does not close [input].
     *
     * @throws NotAKeyException when the file is larger than [MAX_BYTES], is not UTF-8 text, or has
     *   no `-----BEGIN … PRIVATE KEY-----` line.
     * @throws java.io.IOException when reading fails.
     */
    fun read(input: InputStream): String {
        val bytes = readAtMost(input, MAX_BYTES + 1)
        if (bytes.size > MAX_BYTES) throw NotAKeyException("This file is larger than ${MAX_BYTES / 1024} KiB, so it is not a private key")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            throw NotAKeyException("This file is not a text file, so it is not a private key")
        }
        if (!marker.containsMatchIn(text)) throw NotAKeyException("This file has no \"-----BEGIN … PRIVATE KEY-----\" line")
        return text.trim() + "\n"
    }

    // InputStream.readNBytes needs API 33; minSdk is 26.
    private fun readAtMost(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < limit) {
            val n = input.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
}
