package com.trajectorypro.solo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.trajectorypro.solo.run.DraftStore
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Plan 5 Task 9: the encrypted draft files (design call P9). */
@RunWith(AndroidJUnit4::class)
class DraftStoreTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = DraftStore(ctx, "solo-drafts-test")
    private val rows = ArrayList<String>()

    private fun row(): String = "row-${UUID.randomUUID()}".also { rows += it }
    private fun typed(v: String): Map<String, JsonElement> = mapOf("name" to JsonPrimitive(v))

    @After fun tearDown() = runBlocking { rows.forEach { store.delete(it) } }

    @Test
    fun aRoundTripWorks() = runBlocking {
        val r = row()
        store.save(r, 100L, mapOf("name" to JsonPrimitive("half done"), "n" to JsonPrimitive(3)))
        assertEquals(mapOf("name" to JsonPrimitive("half done"), "n" to JsonPrimitive(3)), store.load(r, 100L))
        assertNull(store.load(row(), 100L))
    }

    @Test
    fun aDifferentStartedAtGivesNull() = runBlocking {
        val r = row()
        store.save(r, 100L, typed("x"))
        assertNull(store.load(r, 101L))
        assertNull(store.load(r, null))
        assertEquals(typed("x"), store.load(r, 100L)) // the other activation's read does not delete it
    }

    @Test
    fun aNullStartedAtMatchesANullStartedAt() = runBlocking {
        val r = row()
        store.save(r, null, typed("x"))
        assertEquals(typed("x"), store.load(r, null))
        assertNull(store.load(r, 1L))
    }

    @Test
    fun anEmptySaveDeletes() = runBlocking {
        val r = row()
        store.save(r, 1L, typed("x"))
        store.save(r, 1L, emptyMap())
        assertFalse(fileOf(r).exists())
        assertNull(store.load(r, 1L))
    }

    @Test
    fun aCorruptedFileGivesNullAndIsDeleted() = runBlocking {
        val r = row()
        store.save(r, 1L, typed("x"))
        val f = fileOf(r)
        val bytes = f.readBytes()
        bytes[bytes.size - 1] = (bytes.last().toInt() xor 0x55).toByte()
        f.writeBytes(bytes)
        assertNull(store.load(r, 1L))
        assertFalse(f.exists())
        f.writeBytes(byteArrayOf(1, 2, 3)) // too short to hold an IV and a tag
        assertNull(store.load(r, 1L))
        assertFalse(f.exists())
    }

    @Test
    fun theFileBytesDoNotContainThePlaintext() = runBlocking {
        val r = row()
        store.save(r, 1L, typed("PLAINTEXT-SECRET-VALUE"))
        val bytes = fileOf(r).readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("PLAINTEXT-SECRET-VALUE"))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains(r))
        assertFalse(File(ctx.filesDir, "drafts").listFiles().orEmpty().any { it.name.contains(r) })
    }

    @Test
    fun sweepKeepsOnlyTheListedRows() = runBlocking {
        val a = row(); val b = row(); val c = row()
        for (r in listOf(a, b, c)) store.save(r, 1L, typed(r))
        store.sweep(setOf(b))
        assertNull(store.load(a, 1L))
        assertEquals(typed(b), store.load(b, 1L))
        assertNull(store.load(c, 1L))
    }

    @Test
    fun sweepSparesAFileYoungerThanTheMinimumAge() = runBlocking {
        val a = row(); val b = row()
        store.save(a, 1L, typed("a")); store.save(b, 1L, typed("b"))
        fileOf(b).setLastModified(System.currentTimeMillis() - 60_000)
        store.sweep(emptySet(), minAgeMs = 10_000)
        assertEquals(typed("a"), store.load(a, 1L))
        assertNull(store.load(b, 1L))
    }

    @Test
    fun aLostKeyDeletesTheDraftAndTheNextSaveWorks() = runBlocking {
        val r = row()
        store.save(r, 1L, typed("x"))
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        ks.deleteEntry("solo-drafts-test")
        assertNull(store.load(r, 1L))
        assertFalse(fileOf(r).exists())
        store.save(r, 1L, typed("y"))
        assertEquals(typed("y"), store.load(r, 1L))
        assertTrue(fileOf(r).exists())
    }

    private fun fileOf(row: String) = File(
        File(ctx.filesDir, "drafts"),
        MessageDigest.getInstance("SHA-256").digest(row.toByteArray()).joinToString("") { "%02x".format(it) },
    )
}
