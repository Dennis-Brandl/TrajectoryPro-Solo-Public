package com.trajectorypro.solo.run

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.trajectorypro.solo.engine.core.isUserWaiting
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Encrypted step drafts (design call P9). One file per step row, `filesDir/drafts/<sha256(stepRowId) hex>`, holding
 * the 12-byte IV followed by the AES-256-GCM ciphertext of `{stepRowId, startedAt, values}`. The key lives in the
 * Android Keystore under [keyAlias], needs no user authentication (a draft loads without a prompt) and is created
 * again when it is gone. A draft that cannot be decrypted or read is deleted and reads as absent.
 *
 * [load] answers null unless both the step row and its activation ([startedAt]) match, so a loop's next pass never
 * sees the previous pass's typing. Every method runs on IO; file operations are serialized.
 *
 * [delete] removes by step row only (the engine reuses a loop step's row for each pass): a delete racing a newer
 * pass's first save inside the same few milliseconds could remove that draft. The cost is one lost draft of text the
 * operator typed in that instant; it is accepted rather than widening [Drafts].
 */
class DraftStore(context: Context, private val keyAlias: String = "solo-drafts") : Drafts {
    private val dir = File(context.applicationContext.filesDir, "drafts")
    private val lock = Mutex()

    override suspend fun save(stepRowId: String, startedAt: Long?, typed: Map<String, JsonElement>) {
        if (typed.isEmpty()) return delete(stepRowId)
        withContext(Dispatchers.IO) {
            lock.withLock {
                val plain = Json.encodeToString(
                    JsonObject.serializer(),
                    JsonObject(
                        mapOf(
                            "stepRowId" to JsonPrimitive(stepRowId),
                            "startedAt" to (startedAt?.let { JsonPrimitive(it) } ?: JsonNull),
                            "values" to JsonObject(typed),
                        ),
                    ),
                ).toByteArray(Charsets.UTF_8)
                val bytes = try {
                    encrypt(plain)
                } catch (e: Exception) { // an invalidated or lost key: start over with a new one
                    Log.w(TAG, "draft key unusable, recreating", e)
                    runCatching { KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(keyAlias) }
                    encrypt(plain)
                }
                dir.mkdirs()
                val target = fileOf(stepRowId)
                val tmp = File(dir, target.name + ".tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(target)) {
                    target.delete()
                    check(tmp.renameTo(target)) { "draft rename failed" }
                }
            }
        }
    }

    override suspend fun load(stepRowId: String, startedAt: Long?): Map<String, JsonElement>? = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = fileOf(stepRowId)
            if (!file.isFile) return@withLock null
            try {
                val o = Json.parseToJsonElement(String(decrypt(file.readBytes()), Charsets.UTF_8)).jsonObject
                val row = (o["stepRowId"] as? JsonPrimitive)?.contentOrNull
                val at = (o["startedAt"] as? JsonPrimitive)?.longOrNull
                if (row == stepRowId && at == startedAt) o["values"]?.jsonObject?.toMap() else null
            } catch (e: Exception) {
                Log.w(TAG, "draft unreadable, deleting", e)
                file.delete()
                null
            }
        }
    }

    override suspend fun delete(stepRowId: String) {
        withContext(Dispatchers.IO) { lock.withLock { fileOf(stepRowId).delete() } }
    }

    /**
     * Deletes every draft whose row is not in [keep] (the steps still waiting for a user). A file changed less than
     * [minAgeMs] ago stays: it may belong to a step the caller's list was read just before.
     */
    suspend fun sweep(keep: Set<String>, minAgeMs: Long = 0L) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                val kept = keep.mapTo(HashSet()) { nameOf(it) }
                val now = System.currentTimeMillis()
                dir.listFiles()?.forEach { f ->
                    val stale = f.name.endsWith(".tmp") || f.name !in kept
                    if (stale && now - f.lastModified() >= minAgeMs) f.delete()
                }
            }
        }
    }

    private fun nameOf(stepRowId: String): String =
        MessageDigest.getInstance("SHA-256").digest(stepRowId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun fileOf(stepRowId: String) = File(dir, nameOf(stepRowId))

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (runCatching { ks.getKey(keyAlias, null) }.getOrNull() as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key())
        return c.iv + c.doFinal(plain)
    }

    private fun decrypt(bytes: ByteArray): ByteArray {
        require(bytes.size > IV_BYTES) { "draft too short" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
        return c.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
    }

    private companion object {
        const val TAG = "DraftStore"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/** A draft file younger than this survives a sweep (its step may have arrived after the run list was read). */
internal const val SWEEP_MIN_AGE_MS = 10_000L

/** Deletes the drafts of every step that no longer waits for a user (P9), using [runs]'s live runs. */
suspend fun sweepDrafts(runs: RunGateway, drafts: DraftStore, minAgeMs: Long = SWEEP_MIN_AGE_MS) {
    val keep = runs.liveRuns().flatMapTo(HashSet()) { r -> r.activeSteps.filter { it.isUserWaiting }.map { it.stepRowId } }
    drafts.sweep(keep, minAgeMs)
}
