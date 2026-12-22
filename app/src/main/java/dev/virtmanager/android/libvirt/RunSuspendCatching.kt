package dev.virtmanager.android.libvirt

import kotlin.coroutines.cancellation.CancellationException

/**
 * [runCatching] for blocks that suspend: a [CancellationException] is rethrown rather than turned
 * into a failure, so that a cancelled caller stops instead of going on with a fallback value.
 */
inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
    runCatching(block).onFailure { if (it is CancellationException) throw it }
