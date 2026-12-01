package com.trajectorypro.solo

import android.content.Context
import android.net.Uri
import com.trajectorypro.solo.data.library.RoomLibraryStore
import com.trajectorypro.solo.library.AndroidBlobStore
import com.trajectorypro.solo.library.LibraryRepository
import com.trajectorypro.solo.runtime.EngineRuntime
import java.io.File
import java.util.UUID

/** A runtime, repository and blob store on a throwaway database; [close] removes everything it made. */
class LibraryRig(private val ctx: Context) {
    val dbName = "library-${UUID.randomUUID()}.db"
    val runtime = EngineRuntime(ctx, dbName = dbName)
    val blobs = AndroidBlobStore(ctx)
    val store = RoomLibraryStore(runtime.database)
    val repo = newRepository()
    private val copies = File(ctx.cacheDir, "lib-test-${UUID.randomUUID()}").also { it.mkdirs() }

    /** A new repository over the same files and database: what the next process start sees. */
    fun newRepository() = LibraryRepository(ctx, runtime, store, blobs)

    val blobDir get() = File(ctx.filesDir, "library/blobs")
    val stagingDir get() = File(ctx.cacheDir, "library-staging")

    fun packageNames(): List<String> =
        resource("index.txt").bufferedReader().readLines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun resource(name: String) =
        LibraryRig::class.java.classLoader!!.getResourceAsStream("packages/$name") ?: error("missing test resource packages/$name")

    /** Copies a vendored package into the cache dir and returns its file Uri. */
    fun uriOf(name: String): Uri {
        val f = File(copies, name)
        resource(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return Uri.fromFile(f)
    }

    fun close() {
        runCatching { runtime.close() }
        ctx.deleteDatabase(dbName)
        copies.deleteRecursively()
        blobDir.deleteRecursively()
        stagingDir.deleteRecursively()
    }
}
