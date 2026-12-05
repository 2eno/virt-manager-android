package dev.virtmanager.android.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What [TargetUserInfo] lets JSch do with the secrets of a target.
 */
class TargetUserInfoTest {
    private fun target(password: String?, passphrase: String? = null) =
        SshTarget("kvm.lan", 22, "zeno", password, null, passphrase, false)

    @Test fun aPasswordIsNeverRetried() {
        // JSch asks only after the password set on the session was refused.
        assertFalse(TargetUserInfo(target("secret")).promptPassword("Password for zeno@kvm.lan"))
        assertFalse(TargetUserInfo(target(null)).promptPassword("Password for zeno@kvm.lan"))
    }

    @Test fun theKeyPassphraseIsGivenWhenThereIsOne() {
        val info = TargetUserInfo(target(null, passphrase = "phrase"))
        assertTrue(info.promptPassphrase("Passphrase for key"))
        assertEquals("phrase", info.getPassphrase())
        assertFalse(TargetUserInfo(target(null)).promptPassphrase("Passphrase for key"))
    }
}
