package com.trajectorypro.solo.library.ui

import android.util.Log
import kotlinx.coroutines.CancellationException

/** Shown when a library change (delete, categories) failed; nothing is assumed saved. */
const val SAVE_ERROR = "Could not save. Try again."

/** Shown when reading the library (list, versions, categories) failed. */
const val LOAD_ERROR = "Could not load the library."

/**
 * Runs [block] from a UI coroutine. A failure (a storage error, never a cancellation) is logged and
 * reported through [onError] instead of reaching the coroutine's handler, which would end the process.
 */
suspend fun guarded(onError: () -> Unit, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("Library", "library call failed", e)
        onError()
    }
}
