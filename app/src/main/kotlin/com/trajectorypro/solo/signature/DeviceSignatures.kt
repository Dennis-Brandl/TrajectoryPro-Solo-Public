package com.trajectorypro.solo.signature

import com.trajectorypro.solo.engine.core.EngineClock
import com.trajectorypro.solo.engine.core.SignatureCheck
import com.trajectorypro.solo.engine.core.SignatureCodes
import com.trajectorypro.solo.engine.core.SignatureVerifier
import com.trajectorypro.solo.engine.core.SystemClock

/**
 * The app's one e-signature holder (design call P8): a device-lock signature collected by [SignaturePrompt] waits
 * here, keyed by `(instanceId, stepRowId)`, until the engine's submit reads it through [verify].
 *
 * - [verify] peeks (it never consumes), so the gateway's busy retries (P3) all find the same signature and the
 *   operator is not asked again.
 * - The run screen [clear]s the entry on `Accepted` and on a non-busy rejection; an entry older than [TTL_MS]
 *   counts as absent and is dropped when next touched.
 * - Thread-safe: [verify] runs on the engine thread, [put] / [clear] on the main thread.
 */
class DeviceSignatures(private val clock: EngineClock = SystemClock) : SignatureVerifier {
    private data class Held(val verified: SignatureCheck.Verified, val atMs: Long)

    private val held = HashMap<Pair<String, String>, Held>()

    fun put(instanceId: String, stepRowId: String, verified: SignatureCheck.Verified) {
        synchronized(held) { held[instanceId to stepRowId] = Held(verified, clock.nowMs()) }
    }

    fun clear(instanceId: String, stepRowId: String) {
        synchronized(held) { held.remove(instanceId to stepRowId) }
    }

    /** The held signature for the step, or null (none, or expired). */
    fun peek(instanceId: String, stepRowId: String): SignatureCheck.Verified? = synchronized(held) {
        val key = instanceId to stepRowId
        val h = held[key] ?: return null
        val age = clock.nowMs() - h.atMs
        if (age < 0 || age >= TTL_MS) { // a clock set back counts as expired too
            held.remove(key)
            null
        } else {
            h.verified
        }
    }

    override fun verify(instanceId: String, stepRowId: String): SignatureCheck =
        peek(instanceId, stepRowId) ?: SignatureCheck.Refused(SignatureCodes.REQUIRED)

    companion object {
        /** How long a collected signature waits for its submit (P8: 2 minutes). */
        const val TTL_MS = 120_000L
    }
}
