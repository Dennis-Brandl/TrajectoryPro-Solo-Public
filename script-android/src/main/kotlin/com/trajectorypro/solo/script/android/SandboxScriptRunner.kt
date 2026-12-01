package com.trajectorypro.solo.script.android

import android.content.Context
import android.os.Looper
import androidx.javascriptengine.EvaluationFailedException
import androidx.javascriptengine.EvaluationResultSizeLimitExceededException
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.IsolateTerminatedException
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import androidx.javascriptengine.MemoryLimitExceededException
import androidx.javascriptengine.SandboxDeadException
import com.trajectorypro.solo.engine.script.EvalOutcome
import com.trajectorypro.solo.engine.script.ScriptMessages
import com.trajectorypro.solo.engine.script.ScriptWrappers
import com.trajectorypro.solo.engine.script.WrappedScriptRunner
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonPrimitive

/**
 * The script contract (spec D.3) on Jetpack JavaScriptSandbox: V8 isolates in the WebView sandbox process.
 *
 * A fresh isolate (fresh realm) per evaluation, closed afterwards. Each evaluation is one script:
 * [ScriptWrappers.SANITIZE], [ScriptWrappers.ENV_SHIM] (the sandbox follows the device zone / locale), the data
 * globals as JSON string literals, then the wrapper expression, whose string value is the result.
 *
 * The library allows one sandbox connection per process, so every runner shares one, created lazily and re-created
 * after it dies ([SandboxDeadException]) or is killed to stop a runaway script on a WebView without isolate
 * termination. [close] releases this runner's hold; the connection closes when no open runner remains.
 *
 * Blocking: [evaluate] blocks the caller on the sandbox and throws [IllegalStateException] on the main thread.
 */
class SandboxScriptRunner internal constructor(
    context: Context,
    val timeoutMs: Long,
    val maxHeapBytes: Long,
    private val applyEnvShim: Boolean,
) : WrappedScriptRunner(), AutoCloseable {

    constructor(context: Context, timeoutMs: Long = 5000, maxHeapBytes: Long = 64L * 1024 * 1024) :
        this(context, timeoutMs, maxHeapBytes, true)

    /** Test hook: a realm without the environment shim, to prove the probes are not vacuous. */
    internal constructor(context: Context, applyEnvShim: Boolean) :
        this(context, 5000, 64L * 1024 * 1024, applyEnvShim)

    private val appContext: Context = context.applicationContext ?: context
    private val closed = AtomicBoolean(false)
    private val prelude = if (applyEnvShim) "${ScriptWrappers.SANITIZE}\n${ScriptWrappers.ENV_SHIM}\n" else
        "${ScriptWrappers.SANITIZE}\n"

    init {
        Connection.acquire()
    }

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
        val (sandbox, isolate) = try {
            openIsolate()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
        } catch (e: Exception) {
            return EvalOutcome.Failed(if (closed.get()) ScriptMessages.SHUTDOWN else ScriptMessages.STOPPED)
        }
        var killSandbox = false
        try {
            val result = isolate.evaluateJavaScriptAsync(script).get(timeoutMs, TimeUnit.MILLISECONDS)
            return EvalOutcome.Text(result)
        } catch (e: TimeoutException) {
            // Closing the isolate terminates it when the WebView supports termination; otherwise only killing the
            // sandbox stops the runaway script.
            killSandbox = !sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION)
            return EvalOutcome.Failed("${ScriptMessages.TIMEOUT_PREFIX}${timeoutMs}ms")
        } catch (e: ExecutionException) {
            if (closed.get()) return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
            val cause = e.cause
            if (cause is SandboxDeadException) Connection.forget(sandbox)
            // A terminated isolate (out of memory, or another failure) can take the whole sandbox process with it.
            else if (cause is IsolateTerminatedException) Connection.forgetIfDead(sandbox)
            return EvalOutcome.Failed(
                when (cause) {
                    is MemoryLimitExceededException -> ScriptMessages.OOM
                    is IsolateTerminatedException -> ScriptMessages.STOPPED
                    is EvaluationResultSizeLimitExceededException -> ScriptMessages.RESULT_UNREADABLE
                    is EvaluationFailedException -> ScriptMessages.UNREADABLE_ERROR
                    else -> ScriptMessages.STOPPED
                },
            )
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
        } catch (e: RuntimeException) {
            // CancellationException from the result future, or a throw out of evaluateJavaScriptAsync itself:
            // a failed script, never an engine error thrown through the unit of work.
            return EvalOutcome.Failed(if (closed.get()) ScriptMessages.SHUTDOWN else ScriptMessages.STOPPED)
        } finally {
            try { isolate.close() } catch (_: Throwable) {}
            if (killSandbox) Connection.kill(sandbox)
        }
    }

    /** Evaluates [js] as-is (no sanitising, shim or wrapper) in a fresh isolate: diagnostics and tests only. */
    internal fun evaluateRaw(js: String): String {
        checkNotMainThread()
        val (_, isolate) = openIsolate()
        try {
            return isolate.evaluateJavaScriptAsync(js).get(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            isolate.close()
        }
    }

    /** Releases this runner's hold on the shared sandbox; later evaluations report [ScriptMessages.SHUTDOWN]. */
    override fun close() {
        if (closed.compareAndSet(false, true)) Connection.release()
    }

    private fun openIsolate(): Pair<JavaScriptSandbox, JavaScriptIsolate> {
        var attempt = 0
        while (true) {
            val sandbox = Connection.get(appContext)
            try {
                val params = IsolateStartupParameters()
                if (sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) {
                    params.setMaxHeapSizeBytes(maxHeapBytes)
                }
                return sandbox to sandbox.createIsolate(params)
            } catch (e: IllegalStateException) {
                // The shared sandbox was closed under us (killed after another runner's timeout): reconnect once.
                Connection.forget(sandbox)
                if (++attempt > 1) throw e
            }
        }
    }

    private fun checkNotMainThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) { "SandboxScriptRunner must not be called on the main thread" }
    }

    /** The process-wide sandbox connection (JavaScriptSandbox allows one bound instance per process). */
    internal object Connection {
        private const val CONNECT_TIMEOUT_S = 15L
        private const val LIVENESS_TIMEOUT_MS = 2000L
        private val lock = Any()
        private var sandbox: JavaScriptSandbox? = null
        private var holders = 0

        fun acquire() = synchronized(lock) { holders++ }

        fun release() {
            val toClose = synchronized(lock) {
                holders--
                if (holders > 0) return
                sandbox.also { sandbox = null }
            }
            closeQuietly(toClose)
        }

        /** The live connection, connecting first if needed. Blocks; never call on the main thread. */
        fun get(context: Context): JavaScriptSandbox = synchronized(lock) {
            sandbox ?: run {
                val pending = JavaScriptSandbox.createConnectedInstanceAsync(context)
                try {
                    pending.get(CONNECT_TIMEOUT_S, TimeUnit.SECONDS).also { sandbox = it }
                } catch (e: Exception) {
                    // Cancelling unbinds a late connection, so a later attempt is not refused as "already bound".
                    pending.cancel(true)
                    throw e
                }
            }
        }

        /** Drops [dead] so the next [get] reconnects. */
        fun forget(dead: JavaScriptSandbox) {
            val toClose = synchronized(lock) { if (sandbox === dead) dead.also { sandbox = null } else null }
            closeQuietly(toClose)
        }

        /** Evaluates a trivial script in a new isolate of [suspect]; drops [suspect] if that fails. */
        fun forgetIfDead(suspect: JavaScriptSandbox) {
            val alive = try {
                suspect.createIsolate().use { it.evaluateJavaScriptAsync("''").get(LIVENESS_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                true
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                true
            } catch (e: Exception) {
                false
            }
            if (!alive) forget(suspect)
        }

        /** Closes [runaway] (killing every isolate in it) and drops it. */
        fun kill(runaway: JavaScriptSandbox) {
            synchronized(lock) { if (sandbox === runaway) sandbox = null }
            closeQuietly(runaway)
        }

        private fun closeQuietly(s: JavaScriptSandbox?) {
            try { s?.close() } catch (_: Throwable) {}
        }
    }
}
