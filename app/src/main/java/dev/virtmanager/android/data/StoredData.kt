package dev.virtmanager.android.data

/** What [ConnectionRepository] keeps as JSON under [key]. */
enum class StoredData(internal val key: String) {
    CONNECTIONS("connections"),
    KNOWN_HOSTS("known_hosts"),
}

/**
 * The value saved for [data] exists but can't be decoded. It is left as it is until the user
 * confirms a reset, see [ConnectionRepository.reset]. The message names the problem to the user.
 */
class UnreadableDataException(val data: StoredData, cause: Throwable) : IllegalStateException(
    when (data) {
        StoredData.CONNECTIONS -> "The saved connections can't be read. Reset them on the Connections screen to continue."
        StoredData.KNOWN_HOSTS ->
            "The saved host keys can't be read, so no host can be verified. Reset them on the Connections screen to continue."
    },
    cause,
)
