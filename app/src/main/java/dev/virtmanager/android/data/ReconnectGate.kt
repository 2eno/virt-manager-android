package dev.virtmanager.android.data

import java.util.concurrent.ConcurrentHashMap

/**
 * Decides whether a connection that failed may be opened again without the user asking. Screens
 * poll every 2 s: unchecked, a wrong password or a revoked key would be sent over and over
 * (fail2ban, account lockout), a rejected host key would be asked about again at once, and an
 * unreachable host would be hammered.
 *
 * @param now a monotonic clock in milliseconds.
 */
internal class ReconnectGate(private val now: () -> Long) {
    private companion object {
        const val FIRST_DELAY_MS = 2_000L
        const val MAX_DELAY_MS = 60_000L
    }

    /** [delayMs] is null if only the user may try again. */
    private class Failure(val error: Throwable, val count: Int, val at: Long, val delayMs: Long?)

    private val failures = ConcurrentHashMap<String, Failure>()

    /** The error of the last attempt at [id] if it is too early, or not allowed, to make another. */
    fun blocking(id: String): Throwable? = failures[id]?.let { f ->
        f.error.takeIf { f.delayMs == null || now() - f.at < f.delayMs }
    }

    /**
     * Records a failed attempt. With [needsUser] there is no automatic retry; otherwise the next
     * one waits 2 s, doubling with every further failure up to 60 s.
     */
    fun failed(id: String, error: Throwable, needsUser: Boolean) {
        val count = (failures[id]?.count ?: 0) + 1
        // The shift is capped so that it can't overflow.
        val delay = (FIRST_DELAY_MS shl minOf(count - 1, 5)).coerceAtMost(MAX_DELAY_MS)
        failures[id] = Failure(error, count, now(), delay.takeUnless { needsUser })
    }

    fun reset(id: String) {
        failures.remove(id)
    }
}
