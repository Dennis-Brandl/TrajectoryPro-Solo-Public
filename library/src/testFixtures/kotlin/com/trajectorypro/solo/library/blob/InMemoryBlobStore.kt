package com.trajectorypro.solo.library.blob

import com.trajectorypro.solo.library.zip.MemoryStaging
import com.trajectorypro.solo.library.zip.StagedBlob
import java.io.InputStream
import java.util.Collections
import java.util.IdentityHashMap

/**
 * [BlobStore] in memory: staging is [MemoryStaging] (the handle is the bytes), committed blobs are
 * kept by sha256. [staged] exposes the staged copies still held, so tests can check nothing leaks.
 */
class InMemoryBlobStore : BlobStore {
    private val staging = MemoryStaging()
    private val stagedHandles: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))
    private val committed = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /** Number of staged copies neither committed nor discarded yet. */
    val staged: Int get() = stagedHandles.size

    override fun stage(input: InputStream, maxBytes: Long): StagedBlob =
        staging.stage(input, maxBytes).also { stagedHandles += it.handle }

    override fun commit(staged: StagedBlob) {
        if (!stagedHandles.remove(staged.handle)) return // already committed or discarded
        committed.putIfAbsent(staged.sha256, staged.handle as ByteArray)
    }

    override fun discard(staged: StagedBlob) {
        stagedHandles.remove(staged.handle)
    }

    override fun file(sha256: String): ByteArray? = committed[sha256]

    override fun delete(sha256: String) {
        committed.remove(sha256)
    }

    override fun all(): Set<String> = committed.keys.toSet()

    override fun sweepStaging() = stagedHandles.clear()
}
