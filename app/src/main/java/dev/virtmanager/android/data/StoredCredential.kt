package dev.virtmanager.android.data

/**
 * Whether [encrypted] is a stored credential that [decrypt] can no longer read, e.g. because the
 * Keystore key was lost. False if nothing is stored.
 */
internal fun isUnreadable(encrypted: String?, decrypt: (String?) -> String? = SecretCipher::decrypt): Boolean =
    !encrypted.isNullOrEmpty() && decrypt(encrypted) == null

/** A saved credential ([what], e.g. "private key") of the profile [profileName] can't be decrypted. */
class UnreadableCredentialException(what: String, profileName: String) :
    Exception("The saved $what of $profileName can't be read any more. Edit the connection and enter it again.")
