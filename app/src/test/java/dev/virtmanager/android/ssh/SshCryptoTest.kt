package dev.virtmanager.android.ssh

import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The key the connection form's *Generate* button makes: an unencrypted Ed25519 key in the
 * OpenSSH format, which a connection loads as its identity and signs with, and whose public key
 * line is the one shown to append to authorized_keys.
 */
class SshCryptoTest {
    private val comment = "virt-manager-android"

    /** Loads [privateKey] as SshSession.connect does and returns the identity a login uses. */
    private fun identityOf(privateKey: String): Identity {
        val jsch = JSch()
        jsch.addIdentity("key", privateKey.toByteArray(), null, null)
        return jsch.identityRepository.identities.single()
    }

    /** The next SSH string (length-prefixed) of this buffer. */
    private fun ByteBuffer.sshString() = ByteArray(int).also { get(it) }

    /** The SSH strings packed in [bytes], e.g. a key blob or a signature. */
    private fun sshStrings(bytes: ByteArray): List<ByteArray> {
        val buf = ByteBuffer.wrap(bytes)
        val out = mutableListOf<ByteArray>()
        while (buf.hasRemaining()) out += buf.sshString()
        return out
    }

    /** The key blob of an authorized_keys line ("type base64 comment"). */
    private fun blobOf(publicKeyLine: String) = Base64.getDecoder().decode(publicKeyLine.split(" ")[1])

    @Test fun theKeyIsAnOpenSshEd25519Key() {
        val key = SshCrypto.generateEd25519(comment)
        // Only the armour lines in failure messages: the rest is the private key.
        val lines = key.privateKeyPem.trimEnd().lines()
        assertEquals("-----BEGIN OPENSSH PRIVATE KEY-----", lines.first())
        assertEquals("-----END OPENSSH PRIVATE KEY-----", lines.last())
        val (type, _, lineComment) = key.publicKeyLine.split(" ")
        assertEquals("ssh-ed25519", type)
        assertEquals(comment, lineComment)
        val (blobType, publicKey) = sshStrings(blobOf(key.publicKeyLine))
        assertEquals("ssh-ed25519", String(blobType))
        assertEquals(32, publicKey.size)
        // JSch 2.x prints the fingerprint like "ssh-keygen -l": SHA256 of the key blob, in
        // unpadded base64.
        val sha256 = MessageDigest.getInstance("SHA-256").digest(blobOf(key.publicKeyLine))
        assertEquals("SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha256), key.fingerprint)
    }

    /**
     * The layout OpenSSH checks ("openssh-key-v1" in its PROTOCOL.key), which JSch's loader
     * doesn't all read: it ignores the padding and the public half of the 64-byte private key.
     */
    @Test fun thePrivateKeyIsLaidOutAsOpenSshReadsIt() {
        val key = SshCrypto.generateEd25519(comment)
        assertFalse(key.privateKeyPem.contains('\r'))
        val lines = key.privateKeyPem.removeSuffix("\n").split("\n")
        val body = lines.subList(1, lines.size - 1)
        assertTrue(body.dropLast(1).all { it.length == 70 } && body.last().length in 1..70)

        val file = ByteBuffer.wrap(Base64.getDecoder().decode(body.joinToString("")))
        assertEquals("openssh-key-v1\u0000", String(ByteArray(15).also { file.get(it) }))
        assertEquals("none", String(file.sshString()))   // cipher
        assertEquals("none", String(file.sshString()))   // key derivation
        assertEquals(0, file.sshString().size)           // key derivation options
        assertEquals(1, file.int)                        // number of keys
        val publicBlob = file.sshString()
        assertArrayEquals(blobOf(key.publicKeyLine), publicBlob)
        val keys = ByteBuffer.wrap(file.sshString())    // the private key list, unencrypted
        assertFalse(file.hasRemaining())

        assertEquals(0, keys.remaining() % 8)
        val check = keys.int
        assertEquals(check, keys.int)
        assertEquals("ssh-ed25519", String(keys.sshString()))
        val publicKey = keys.sshString()
        assertArrayEquals(sshStrings(publicBlob)[1], publicKey)
        // The seed, then the public key again.
        val seedAndPublic = keys.sshString()
        assertEquals(64, seedAndPublic.size)
        assertArrayEquals(publicKey, seedAndPublic.copyOfRange(32, 64))
        assertEquals(0, keys.sshString().size)           // comment
        val padding = ByteArray(keys.remaining()).also { keys.get(it) }
        assertTrue(padding.size < 8)
        assertArrayEquals(ByteArray(padding.size) { (it + 1).toByte() }, padding)
    }

    @Test fun aConnectionLoadsTheKeyAsAnUnencryptedEd25519Identity() {
        val key = SshCrypto.generateEd25519(comment)
        val identity = identityOf(key.privateKeyPem)
        assertEquals("ssh-ed25519", identity.algName)
        assertFalse(identity.isEncrypted)
        assertArrayEquals(blobOf(key.publicKeyLine), identity.publicKeyBlob)
    }

    @Test fun whatTheIdentitySignsVerifiesWithThePublicKeyShown() {
        val key = SshCrypto.generateEd25519(comment)
        val data = "session id and userauth request".toByteArray()
        val (algorithm, signature) = sshStrings(identityOf(key.privateKeyPem).getSignature(data, "ssh-ed25519"))
        assertEquals("ssh-ed25519", String(algorithm))
        // Checked by the JDK's own Ed25519: an X.509 Ed25519 key is a fixed prefix and the 32 bytes.
        val spki = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) +
            sshStrings(blobOf(key.publicKeyLine))[1]
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(spki)))
        verifier.update(data)
        assertTrue(verifier.verify(signature))
    }

    @Test fun thePublicKeyButtonShowsTheSameLine() {
        val key = SshCrypto.generateEd25519(comment)
        assertEquals(key.publicKeyLine, SshCrypto.publicKeyFor(key.privateKeyPem, "", comment))
    }

    @Test fun eachKeyIsNew() {
        // The public lines tell: the private keys also differ by a random check number.
        val first = SshCrypto.generateEd25519(comment)
        val second = SshCrypto.generateEd25519(comment)
        assertNotEquals(first.publicKeyLine, second.publicKeyLine)
    }
}
