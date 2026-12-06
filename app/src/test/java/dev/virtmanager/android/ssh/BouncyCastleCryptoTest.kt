package dev.virtmanager.android.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KEM
import com.jcraft.jsch.KeyPairGenEdDSA
import com.jcraft.jsch.SignatureEdDSA
import com.jcraft.jsch.XDH
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.pqc.crypto.ntruprime.SNTRUPrimeKEMGenerator
import org.bouncycastle.pqc.crypto.ntruprime.SNTRUPrimeParameters
import org.bouncycastle.pqc.crypto.ntruprime.SNTRUPrimePublicKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * The Bouncy Castle algorithms that JSch uses for key exchanges, host and user key signatures and
 * Ed25519 keys, against the Bouncy Castle version the app ships. JSch loads these classes by name
 * and the R8 rules don't warn about Bouncy Castle, so an update that breaks one still builds. At
 * each connection JSch first checks the key exchanges it offers and its Ed25519 and Ed448
 * signatures, and quietly leaves out one whose class or method is missing (it catches
 * LinkageError); a method that breaks after that check makes the connections that negotiate the
 * algorithm fail. Nothing else notices: these tests fail first.
 */
class BouncyCastleCryptoTest {
    init {
        SshCrypto.configure()
    }

    // On a JVM, JSch would pick its JCE classes for some of these; the tests below rely on this.
    @Test fun jschUsesBouncyCastleForTheseAlgorithms() {
        val expected = mapOf(
            "xdh" to "com.jcraft.jsch.bc.XDH",
            "keypairgen.eddsa" to "com.jcraft.jsch.bc.KeyPairGenEdDSA",
            "keypairgen_fromprivate.eddsa" to "com.jcraft.jsch.bc.KeyPairGenEdDSA",
            "ssh-ed25519" to "com.jcraft.jsch.bc.SignatureEd25519",
            "ssh-ed448" to "com.jcraft.jsch.bc.SignatureEd448",
            "sntrup761" to "com.jcraft.jsch.bc.SNTRUP761",
        )
        assertEquals(expected, expected.keys.associateWith { JSch.getConfig(it) })
    }

    // curve25519-sha256 comes right after mlkem768x25519-sha256 in JSch's default key exchange
    // list, and X25519 is the other half of mlkem768x25519-sha256.
    @Test fun x25519AgreesWithTheJdk() = checkXdh("X25519", 32)

    // curve448-sha512 is in JSch's CheckKexes list but not in its default key exchange list, so it
    // doesn't run at connections; this keeps X448 checked in case it is ever offered.
    @Test fun x448AgreesWithTheJdk() = checkXdh("X448", 56)

    // RFC 8032, section 7.1, TEST 1 (empty message).
    @Test fun ed25519MatchesTheRfc8032Vector() {
        checkEdDsa(
            "ssh-ed25519", "Ed25519",
            secretKey = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
            publicKey = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            signature = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
        )
    }

    // RFC 8032, section 7.4, "Blank" (empty message, empty context).
    @Test fun ed448MatchesTheRfc8032Vector() {
        checkEdDsa(
            "ssh-ed448", "Ed448",
            secretKey = "6c82a562cb808d10d632be89c8513ebf6c929f34ddfa8c9f63c9960ef6e348a3" +
                "528c8a3fcc2f044e39a3fc5b94492f8f032e7549a20098f95b",
            publicKey = "5fd7449b59b461fd2ce787ec616ad46a1da1342485a70e1f8a0ea75d80e96778" +
                "edf124769b46c7061bd6783df1e50f6cd1fa1abeafe8256180",
            signature = "533a37f6bbe457251f023c0d88f976ae2dfb504a843e34d2074fd823d41a591f" +
                "2b233f034f628281f2fd7a22ddd47d7828c59bd0a21bfd3980ff0d2028d4b18a" +
                "9df63e006c5d1c2d345b925d8dc00b4104852db99ac5c7cdda8530a113a0f4db" +
                "b61149f05a7363268c71d95808ff2e652600",
        )
    }

    // A new key pair signs for its public key.
    @Test fun aGeneratedEd25519KeySignsForItsPublicKey() {
        val generated = jschAlgorithm<KeyPairGenEdDSA>("keypairgen.eddsa").apply { init("Ed25519", 32) }
        val message = "virt-manager-android".toByteArray()
        val signer = jschAlgorithm<SignatureEdDSA>("ssh-ed25519").apply {
            init(); setPrvKey(generated.prv); update(message)
        }
        val verifier = jschAlgorithm<SignatureEdDSA>("ssh-ed25519").apply {
            init(); setPubKey(generated.pub); update(message)
        }
        assertTrue(verifier.verify(sshSignature("ssh-ed25519", signer.sign())))
    }

    // mlkem768x25519-sha256 is the first key exchange in JSch's default list: JSch generates an
    // ML-KEM-768 key pair at every connection to check that it is available, and uses it with
    // OpenSSH 9.9 or later. Android always gets JSch's Bouncy Castle class for it (a Java 24 JVM
    // would get the JDK's), so the test names that class.
    @Test fun mlkem768DecapsulatesWhatTheServerEncapsulates() {
        val client = (Class.forName("com.jcraft.jsch.bc.MLKEM768").getDeclaredConstructor().newInstance() as KEM)
            .apply { init() }
        val server = MLKEMGenerator(SecureRandom()).generateEncapsulated(
            MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, client.publicKey),
        )
        // The lengths that JSch's mlkem768x25519-sha256 key exchange expects.
        assertEquals(1184, client.publicKey.size)
        assertEquals(1088, server.encapsulation.size)
        assertEquals(32, server.secret.size)
        assertArrayEquals(server.secret, client.decapsulate(server.encapsulation))
    }

    // sntrup761x25519-sha512@openssh.com is not in JSch's default key exchange list. Before 2.27.9
    // JSch still generated a key pair with it at every connection, through its CheckKexes list.
    @Test fun sntrup761DecapsulatesWhatTheServerEncapsulates() {
        val client = jschAlgorithm<KEM>("sntrup761").apply { init() }
        val server = SNTRUPrimeKEMGenerator(SecureRandom()).generateEncapsulated(
            SNTRUPrimePublicKeyParameters(SNTRUPrimeParameters.sntrup761, client.publicKey),
        )
        assertEquals(32, server.secret.size)
        assertArrayEquals(server.secret, client.decapsulate(server.encapsulation))
    }

    /**
     * Agreement between the Bouncy Castle class and JSch's JCE one, which comes from the JDK's own
     * implementation (Java 11 classes of JSch's multi-release jar, which a JVM loads and Android doesn't).
     */
    private fun checkXdh(curve: String, keyLength: Int) {
        val client = jschAlgorithm<XDH>("xdh").apply { init(curve, keyLength) }
        val server = (Class.forName("com.jcraft.jsch.jce.XDH").getDeclaredConstructor().newInstance() as XDH)
            .apply { init(curve, keyLength) }
        val secret = client.getSecret(server.q)
        assertEquals(keyLength, secret.size)
        assertArrayEquals(secret, server.getSecret(client.q))
    }

    private fun checkEdDsa(algorithm: String, curve: String, secretKey: String, publicKey: String, signature: String) {
        // The public key JSch derives from the private key alone, when it reads a PKCS#8 key file.
        val derived = jschAlgorithm<KeyPairGenEdDSA>("keypairgen_fromprivate.eddsa").apply {
            init(curve, hex(secretKey))
        }
        assertArrayEquals(hex(publicKey), derived.pub)

        val signer = jschAlgorithm<SignatureEdDSA>(algorithm).apply {
            init(); setPrvKey(hex(secretKey)); update(ByteArray(0))
        }
        assertArrayEquals(hex(signature), signer.sign())

        val verifier = jschAlgorithm<SignatureEdDSA>(algorithm).apply {
            init(); setPubKey(hex(publicKey)); update(ByteArray(0))
        }
        assertTrue(verifier.verify(sshSignature(algorithm, hex(signature))))

        val tampered = hex(signature).also { it[0] = (it[0].toInt() xor 1).toByte() }
        val rejecter = jschAlgorithm<SignatureEdDSA>(algorithm).apply {
            init(); setPubKey(hex(publicKey)); update(ByteArray(0))
        }
        assertFalse(rejecter.verify(sshSignature(algorithm, tampered)))
    }

    /** Creates the class JSch is configured to use for [name], the way JSch does. */
    private inline fun <reified T> jschAlgorithm(name: String): T =
        Class.forName(JSch.getConfig(name)).getDeclaredConstructor().newInstance() as T

    /** A signature as the server sends it in the key exchange: the algorithm name, then the signature. */
    private fun sshSignature(algorithm: String, signature: ByteArray): ByteArray {
        val name = algorithm.toByteArray()
        return ByteBuffer.allocate(8 + name.size + signature.size)
            .putInt(name.size).put(name).putInt(signature.size).put(signature).array()
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}
