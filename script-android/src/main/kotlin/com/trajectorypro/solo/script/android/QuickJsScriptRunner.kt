package com.trajectorypro.solo.script.android

import android.os.Looper
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.trajectorypro.solo.engine.script.EvalOutcome
import com.trajectorypro.solo.engine.script.ScriptMessages
import com.trajectorypro.solo.engine.script.ScriptWrappers
import com.trajectorypro.solo.engine.script.WrappedScriptRunner
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The script contract (spec D.3) on an embedded QuickJS engine (quickjs-kt): the fallback for devices whose WebView
 * lacks JavaScriptSandbox (design §4). Error texts are QuickJS's, not V8's (D.3.2: no fixture compares them), and the
 * realm has no `Intl`, so locale formatting follows QuickJS's built-ins; [ScriptWrappers.ENV_SHIM] still makes every
 * `Date` API UTC.
 *
 * A fresh QuickJS runtime and context (fresh realm) per evaluation, created, used and freed on the calling thread
 * within one [evaluate]; runners share nothing, so concurrent callers do not wait for each other. Each evaluation is
 * one script, as in [SandboxScriptRunner]: [ScriptWrappers.SANITIZE], [ScriptWrappers.ENV_SHIM], the data globals as
 * JSON string literals, then the wrapper expression, whose string value is the result. The runtime's memory limit is
 * [maxHeapBytes]; its interrupt handler stops the script [timeoutMs] after it starts (an uncatchable interrupt).
 *
 * Out of memory is catchable in QuickJS: when it reaches the wrapper the envelope carries QuickJS's
 * `InternalError: out of memory`, which this runner reports as [ScriptMessages.OOM] (as it does a script that throws
 * that exact text itself). A script that catches it and carries on is not stopped.
 *
 * Blocking: [evaluate] runs on the caller's thread and throws [IllegalStateException] on the main thread.
 */
class QuickJsScriptRunner internal constructor(
    val timeoutMs: Long,
    val maxHeapBytes: Long,
    private val applyEnvShim: Boolean,
    private val newEngine: () -> QuickJs = ::newQuickJs,
) : WrappedScriptRunner(), AutoCloseable {

    constructor(timeoutMs: Long = 5000, maxHeapBytes: Long = 64L * 1024 * 1024) : this(timeoutMs, maxHeapBytes, true)

    /** Test hook: a realm without the environment shim, to prove the probes are not vacuous. */
    internal constructor(applyEnvShim: Boolean) : this(5000, 64L * 1024 * 1024, applyEnvShim)

    /** Test hook: [newEngine] stands in for creating the QuickJS runtime (e.g. to fail as a broken native library). */
    internal constructor(newEngine: () -> QuickJs) : this(5000, 64L * 1024 * 1024, true, newEngine)

    private val closed = AtomicBoolean(false)
    private val running: MutableSet<QuickJs> = Collections.synchronizedSet(HashSet())
    private val prelude = if (applyEnvShim) "${ScriptWrappers.SANITIZE}\n${ScriptWrappers.ENV_SHIM}\n" else
        "${ScriptWrappers.SANITIZE}\n"

    override fun evaluate(wrapper: String, data: Map<String, String>): EvalOutcome {
        checkNotMainThread()
        if (closed.get()) return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
        val script = buildString {
            append(prelude)
            for ((k, v) in data) {
                append("globalThis[").append(JsonPrimitive(k)).append("] = ").append(JsonPrimitive(v)).append(";\n")
            }
            append(wrapper)
        }
        val qjs = try {
            newEngine().apply {
                memoryLimit = maxHeapBytes
                maxStackSize = STACK_BYTES
                evaluationTimeoutMillis = timeoutMs
            }
        } catch (e: Exception) {
            return EvalOutcome.Failed(ScriptMessages.STOPPED)
        } catch (e: LinkageError) {
            // The binding loads libquickjs in a static initialiser: a missing or broken native library surfaces as
            // UnsatisfiedLinkError / ExceptionInInitializerError, then NoClassDefFoundError on every later call.
            // Report it as a failed script, not an Error thrown through the engine's unit of work.
            return EvalOutcome.Failed(ScriptMessages.STOPPED)
        }
        running += qjs
        try {
            // close() raced this evaluation's start: it may have missed this instance.
            if (closed.get()) return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
            val result = runBlocking { qjs.evaluate<Any?>(script, "script.js") }
            if (closed.get()) return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
            if (result !is String) return EvalOutcome.Failed(ScriptMessages.RESULT_UNREADABLE)
            return if (isOomEnvelope(result)) EvalOutcome.Failed(ScriptMessages.OOM) else EvalOutcome.Text(result)
        } catch (e: QuickJsInterruptedException) {
            return EvalOutcome.Failed(
                if (closed.get()) ScriptMessages.SHUTDOWN else "${ScriptMessages.TIMEOUT_PREFIX}${timeoutMs}ms",
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
        } catch (e: QuickJsException) {
            if (closed.get()) return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
            return EvalOutcome.Failed(
                if (e.message?.startsWith(OOM_TEXT) == true) ScriptMessages.OOM else ScriptMessages.STOPPED,
            )
        } catch (e: Exception) {
            // Includes CancellationException, which the binding throws when the instance is closed mid-evaluation.
            return EvalOutcome.Failed(if (closed.get()) ScriptMessages.SHUTDOWN else ScriptMessages.STOPPED)
        } finally {
            running -= qjs
            try { qjs.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Later evaluations report [ScriptMessages.SHUTDOWN]; evaluations in flight are interrupted and report it too (one
     * caught between creating its context and starting to run misses the interrupt and stops at its timeout).
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val inFlight = synchronized(running) { running.toList() }
        for (q in inFlight) {
            try { q.interruptEvaluation() } catch (_: Throwable) {}
        }
    }

    private fun checkNotMainThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "QuickJsScriptRunner must not be called on the main thread" }
    }

    companion object {
        /**
         * QuickJS's own stack limit. Set explicitly: the binding's default is not applied to the native runtime, and
         * QuickJS's 1 MB default can exceed what is left of a 1 MB thread stack, overflowing it natively (a crash)
         * before QuickJS throws.
         */
        private const val STACK_BYTES = 256L * 1024
        private const val OOM_TEXT = "InternalError: out of memory"

        private fun newQuickJs(): QuickJs = QuickJs.create(Dispatchers.Unconfined)

        /**
         * The embedded QuickJS release (for [ScriptRunners.describe]). Loads the native library: throws a
         * [LinkageError] when it is missing or broken.
         */
        fun engineVersion(): String {
            val qjs = newQuickJs()
            try {
                return qjs.version
            } finally {
                qjs.close()
            }
        }

        private fun isOomEnvelope(text: String): Boolean {
            if (!text.contains(OOM_TEXT)) return false
            val error = (try { Json.parseToJsonElement(text) } catch (_: Exception) { null } as? JsonObject)?.get("error")
            return error is JsonPrimitive && error.isString && error.content == OOM_TEXT
        }
    }
}
