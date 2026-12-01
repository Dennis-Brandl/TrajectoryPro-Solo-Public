package com.trajectorypro.solo.library.blob

import com.trajectorypro.solo.library.zip.StagedBlob
import com.trajectorypro.solo.library.zip.Staging

/**
 * Content-addressed image storage. Images are staged while a package is read ([Staging.stage]),
 * then either committed under their SHA-256 or discarded. No ZIP path ever becomes a file path.
 * Every method is blocking: call it off the main thread.
 */
interface BlobStore : Staging {
    /**
     * Makes [staged] durable under its `sha256`. Idempotent: when that blob already exists the
     * staged copy is just dropped, and committing a handle that was already committed is a no-op.
     */
    fun commit(staged: StagedBlob)

    /** Drops a staged copy that will not be committed (no-op when it is already gone). */
    fun discard(staged: StagedBlob)

    /** A model an image loader can open (for example a `File`), or null when the blob is missing. */
    fun file(sha256: String): Any?

    fun delete(sha256: String)

    /** Every committed blob's sha256. */
    fun all(): Set<String>

    /** Deletes every staged copy. Only safe when no import is in flight (at start-up). */
    fun sweepStaging()
}
