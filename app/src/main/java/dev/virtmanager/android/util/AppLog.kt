package dev.virtmanager.android.util

import java.util.concurrent.CopyOnWriteArraySet

/**
 * Diagnostic logging to logcat, for connection and libvirt errors.
 *
 * Rules for callers: log events, host names, exit codes and error classes, never secrets (passwords,
 * passphrases, private keys, VNC passwords) and never whole command outputs. As a second line of
 * defence, secrets registered with [registerSecret] are masked in every message before it is
 * written; use [safeError] to describe a throwable.
 *
 * Without Android (plain unit tests) android.util.Log is not available and nothing is written.
 * [minLevel] is raised to WARN by the app in release builds.
 */
object AppLog {
    enum class Level(val priority: Int) { DEBUG(3), INFO(4), WARN(5), ERROR(6) }

    /** Where messages end up; replaced in tests. */
    fun interface Sink {
        fun log(level: Level, tag: String, message: String)
    }

    internal val logcat = Sink { level, tag, message ->
        try {
            android.util.Log.println(level.priority, tag, message)
        } catch (_: Throwable) {
            // Not on Android (unit tests): no logging.
        }
    }

    @Volatile var sink: Sink = logcat

    /** Messages below this level are dropped. Release builds use [Level.WARN]. */
    @Volatile var minLevel: Level = Level.DEBUG

    private const val PREFIX = "VMA/"
    private const val MIN_SECRET_LENGTH = 3
    private val secrets = CopyOnWriteArraySet<String>()

    /** Masks [secret] in all later messages. Short values are ignored: they would mask ordinary text. */
    fun registerSecret(secret: String?) {
        if (secret != null && secret.length >= MIN_SECRET_LENGTH) secrets.add(secret)
    }

    fun d(tag: String, message: String) = log(Level.DEBUG, tag, message)
    fun i(tag: String, message: String) = log(Level.INFO, tag, message)
    fun w(tag: String, message: String, error: Throwable? = null) = log(Level.WARN, tag, withError(message, error))
    fun e(tag: String, message: String, error: Throwable? = null) = log(Level.ERROR, tag, withError(message, error))

    private fun withError(message: String, error: Throwable?) =
        if (error == null) message else "$message: ${safeError(error)}"

    /** The class of [t] and of its causes; no message, which may quote what was sent or received. */
    fun safeError(t: Throwable): String =
        generateSequence(t) { it.cause?.takeIf { c -> c !== it } }.take(4).joinToString(" <- ") { it.javaClass.simpleName }

    /** At most [max] characters of the first line of [text], for errors that are known to be short. */
    fun firstLine(text: String, max: Int = 120): String = text.lineSequence().firstOrNull().orEmpty().take(max)

    private fun log(level: Level, tag: String, message: String) {
        if (level.priority < minLevel.priority) return
        var text = message
        for (s in secrets) text = text.replace(s, "***")
        sink.log(level, PREFIX + tag, text)
    }

    internal fun clearSecretsForTest() = secrets.clear()
}
