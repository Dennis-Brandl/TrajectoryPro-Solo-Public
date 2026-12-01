package com.trajectorypro.solo.library

import android.content.Context
import com.trajectorypro.solo.library.blob.BlobStore
import com.trajectorypro.solo.library.zip.PackageRefused
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.StagedBlob
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * [BlobStore] on app-private files: committed blobs live in `filesDir/library/blobs/<sha256>`
 * (backup-excluded), staged copies in `cacheDir/library-staging/`. Every method blocks: call it off
 * the main thread. No ZIP path ever becomes a file path; names are hashes or random temp names.
 */
class AndroidBlobStore(context: Context) : BlobStore {
    private val blobDir = File(context.filesDir, "library/blobs")
    private val stagingDir = File(context.cacheDir, "library-staging")

    /** Each call gets its own temp file (StagedBlob equality is by handle). Hashes while copying. */
    override fun stage(input: InputStream, maxBytes: Long): StagedBlob {
        stagingDir.mkdirs()
        val tmp = File.createTempFile("stg", ".part", stagingDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            tmp.outputStream().use { out ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw PackageRefused(Refusal.TOO_LARGE)
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
            return StagedBlob(digest.digest().joinToString("") { "%02x".format(it) }, total, tmp)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /**
     * Idempotent and never leaves a partial file under `blobs/`: an existing target just drops the
     * staged copy; otherwise the staged file is renamed in, or (when the rename fails) copied to a
     * temp name inside `blobs/` and renamed from there.
     */
    override fun commit(staged: StagedBlob) {
        val src = staged.handle as File
        val target = File(blobDir, staged.sha256)
        blobDir.mkdirs()
        if (target.exists()) { src.delete(); return }
        if (!src.exists()) throw IOException("staged blob ${staged.sha256} is gone (cache cleared?)")
        if (src.renameTo(target)) return
        val part = File.createTempFile(TMP_PREFIX, ".part", blobDir)
        try {
            src.copyTo(part, overwrite = true)
            if (!part.renameTo(target) && !target.exists()) throw IOException("could not move blob into place")
        } finally {
            part.delete()
        }
        src.delete()
    }

    override fun discard(staged: StagedBlob) {
        (staged.handle as File).delete()
    }

    override fun file(sha256: String): File? = File(blobDir, sha256).takeIf { it.isFile }

    override fun delete(sha256: String) {
        File(blobDir, sha256).delete()
    }

    override fun all(): Set<String> =
        blobDir.list()?.filterTo(HashSet()) { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } } ?: emptySet()

    override fun sweepStaging() {
        stagingDir.listFiles()?.forEach { it.delete() }
        blobDir.listFiles()?.forEach { if (it.name.startsWith(TMP_PREFIX)) it.delete() }
    }

    private companion object {
        const val BUFFER = 64 * 1024
        const val TMP_PREFIX = "tmp-"
    }
}
