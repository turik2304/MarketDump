package com.marketdump.core.coroutines

import kotlinx.coroutines.CancellationException

/**
 * Rethrow [cause] when it is a coroutine [CancellationException] so cooperative cancellation ALWAYS
 * propagates; return normally otherwise so the caller's `catch` can handle a genuine failure.
 *
 * Kotlin's `catch (e: Exception)` (and `runCatching`) also catch `CancellationException` — swallowing it
 * breaks structured concurrency (a cancelled coroutine keeps running and logs spurious failures on
 * `stop()`/shutdown). Call this as the FIRST line of any broad catch inside suspend/coroutine code:
 *
 * ```
 * try { ... } catch (e: Exception) {
 *     rethrowIfCancellation(e)
 *     // ... handle the genuine failure ...
 * }
 * ```
 */
fun rethrowIfCancellation(cause: Throwable) {
    if (cause is CancellationException) throw cause
}

/**
 * Cancellation-safe AND fatal-safe [runCatching]. Unlike the stdlib version (which catches every
 * [Throwable]) this:
 *  - rethrows a coroutine [CancellationException] so structured-concurrency cancellation still works, and
 *  - does NOT catch [Error] (e.g. `OutOfMemoryError`, `StackOverflowError`) — those propagate to the
 *    supervision boundary / JVM instead of being silently turned into a `Result.failure` and "handled".
 *
 * It only converts a genuine non-cancellation [Exception] into [Result.failure]. Use this instead of
 * `runCatching { … }` for any block that contains suspend calls.
 *
 * It is `inline`, so the non-suspend `() -> T` lambda type still permits suspend calls inside the block
 * when the call site is itself suspend (exactly like the stdlib `runCatching`), while remaining usable
 * from non-suspend code.
 */
inline fun <T> runSuspendCatching(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
