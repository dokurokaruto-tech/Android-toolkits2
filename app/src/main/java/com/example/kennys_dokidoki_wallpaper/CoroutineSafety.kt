package com.example.kennys_dokidoki_wallpaper

import kotlinx.coroutines.CancellationException

/**
 * Cancellation-safe equivalent of Kotlin's [runCatching].
 * Always rethrows [CancellationException] so structured coroutine cancellation
 * is never silently swallowed.
 */
inline fun <R> runCatchingCancellable(block: () -> R): Result<R> {
    return try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
}
