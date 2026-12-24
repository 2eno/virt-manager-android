package dev.virtmanager.android.data

import android.util.Base64
import dev.virtmanager.android.screenshots.FakeAndroidKeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyStore

/** Secrets are stored encrypted; anything unreadable must come back as null (the user is asked again), never throw. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecretCipherTest {
    @Before fun setUp() {
        FakeAndroidKeyStore.install()
        FakeAndroidKeyStore.reset()
    }

    private fun flip(encoded: String, index: Int): String {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        bytes[index] = (bytes[index].toInt() xor 1).toByte()
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    @Test fun roundtrip() {
        for (secret in listOf("hunter2", "päss wörd ✓ 🔑", "-----BEGIN KEY-----\nabc\n", "x".repeat(10_000))) {
            val enc = SecretCipher.encrypt(secret)
            assertNotNull(enc)
            assertNotEquals(secret, enc)
            assertEquals(secret, SecretCipher.decrypt(enc))
        }
    }

    @Test fun eachEncryptionUsesAFreshIv() {
        assertNotEquals(SecretCipher.encrypt("same"), SecretCipher.encrypt("same"))
    }

    @Test fun emptyAndNullFieldsStayNull() {
        assertNull(SecretCipher.encrypt(null))
        assertNull(SecretCipher.encrypt(""))
        assertNull(SecretCipher.decrypt(null))
        assertNull(SecretCipher.decrypt(""))
    }

    @Test fun tamperedCiphertextIsRejected() {
        val enc = SecretCipher.encrypt("secret")!!
        assertNull(SecretCipher.decrypt(flip(enc, 12))) // ciphertext
        assertNull(SecretCipher.decrypt(flip(enc, 0))) // iv
        assertNull(SecretCipher.decrypt(flip(enc, Base64.decode(enc, Base64.NO_WRAP).size - 1))) // tag
    }

    @Test fun truncatedOrGarbageCiphertextIsRejected() {
        val enc = SecretCipher.encrypt("secret")!!
        val raw = Base64.decode(enc, Base64.NO_WRAP)
        for (n in listOf(1, 5, 12, 13, 20, raw.size - 1)) {
            val cut = Base64.encodeToString(raw.copyOf(n), Base64.NO_WRAP)
            assertNull("length $n", SecretCipher.decrypt(cut))
        }
        assertNull(SecretCipher.decrypt("not base64 !!!"))
        assertNull(SecretCipher.decrypt("   "))
        assertNull(SecretCipher.decrypt("AAAA"))
    }

    @Test fun missingKeyAfterResetGivesNullAndTheNextSaveWorks() {
        val enc = SecretCipher.encrypt("secret")
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("virt-manager-secrets")
        assertNull(SecretCipher.decrypt(enc))
        assertEquals("new", SecretCipher.decrypt(SecretCipher.encrypt("new")))
    }

    @Test fun replacedKeyGivesNull() {
        val enc = SecretCipher.encrypt("secret")
        FakeAndroidKeyStore.reset()
        SecretCipher.encrypt("other") // creates a different key
        assertNull(SecretCipher.decrypt(enc))
    }

    @Test fun invalidatedKeyIsReplacedInsteadOfCrashing() {
        val enc = SecretCipher.encrypt("secret")
        FakeAndroidKeyStore.failGets = 1
        assertNull(SecretCipher.decrypt(enc))
        assertEquals("again", SecretCipher.decrypt(SecretCipher.encrypt("again")))
    }

    @Test fun encryptNeverThrowsWhenTheKeystoreIsBroken() {
        FakeAndroidKeyStore.failGets = Int.MAX_VALUE
        val result = runCatching { SecretCipher.encrypt("secret") }
        FakeAndroidKeyStore.failGets = 0
        assertNull(result.exceptionOrNull())
    }
}
