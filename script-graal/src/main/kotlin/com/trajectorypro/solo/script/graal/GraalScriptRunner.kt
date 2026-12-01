package com.trajectorypro.solo.script.graal

import com.trajectorypro.solo.engine.script.EvalOutcome
import com.trajectorypro.solo.engine.script.ScriptMessages
import com.trajectorypro.solo.engine.script.ScriptWrappers
import com.trajectorypro.solo.engine.script.WrappedScriptRunner
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import org.graalvm.polyglot.Context
import org.graalvm.polyglot.HostAccess
import org.graalvm.polyglot.PolyglotAccess
import org.graalvm.polyglot.PolyglotException
import org.graalvm.polyglot.io.IOAccess

/**
 * JVM GraalJS implementation of the script contract (spec D.3). A fresh [Context] per run; no host access.
 * Everything except realm evaluation lives in [WrappedScriptRunner].
 *
 * The realm is pinned to [timeZone] / [locale] (UTC / `en-US` by default, as the reference realm, D.3.1.6).
 * [applyEnvShim] evaluates [ScriptWrappers.ENV_SHIM] after sanitising, as host-zoned sandboxes must; tests use a
 * non-UTC [timeZone] with the shim to prove it.
 */
class GraalScriptRunner(
    val timeoutMs: Long = 5000,
    val timeZone: String = "UTC",
    val locale: String = "en-US",
    val applyEnvShim: Boolean = false,
) : WrappedScriptRunner() {

    override fun evaluate(wrapper: String, data: Map<String, String>): EvalOutcome {
        val timedOut = AtomicBoolean(false)
        val timeoutText = "${ScriptMessages.TIMEOUT_PREFIX}${timeoutMs}ms"
        val ctx = Context.newBuilder("js")
            .allowAllAccess(false)
            .allowHostAccess(HostAccess.NONE)
            .allowHostClassLookup { false }
            .allowIO(IOAccess.NONE)
            .allowCreateThread(false)
            .allowNativeAccess(false)
            .allowPolyglotAccess(PolyglotAccess.NONE)
            .allowExperimentalOptions(true)
            .option("engine.WarnInterpreterOnly", "false")
            .option("js.ecmascript-version", "2024")
            .option("js.timezone", timeZone)
            .option("js.locale", locale)
            .option("js.print", "false")
            .option("js.load", "false")
            .option("js.polyglot-builtin", "false")
            .option("js.graal-builtin", "false")
            .build()
        val timer = Timer("script-watchdog", true)
        try {
            timer.schedule(object : TimerTask() {
                override fun run() {
                    timedOut.set(true)
                    try { ctx.close(true) } catch (_: Throwable) {}
                }
            }, timeoutMs)
            ctx.eval("js", ScriptWrappers.SANITIZE)
            if (applyEnvShim) ctx.eval("js", ScriptWrappers.ENV_SHIM)
            val globals = ctx.getBindings("js")
            for ((k, v) in data) globals.putMember(k, v)
            val v = ctx.eval("js", wrapper)
            return if (v.isString) EvalOutcome.Text(v.asString()) else EvalOutcome.Failed(ScriptMessages.RESULT_UNREADABLE)
        } catch (e: PolyglotException) {
            return when {
                timedOut.get() || e.isCancelled -> EvalOutcome.Failed(timeoutText)
                e.isResourceExhausted -> EvalOutcome.Failed(ScriptMessages.OOM)
                e.isInternalError -> EvalOutcome.Failed(ScriptMessages.STOPPED)
                e.isInterrupted -> EvalOutcome.Failed(ScriptMessages.SHUTDOWN)
                else -> EvalOutcome.Failed(ScriptMessages.UNREADABLE_ERROR)
            }
        } catch (e: IllegalStateException) {
            return EvalOutcome.Failed(if (timedOut.get()) timeoutText else ScriptMessages.STOPPED)
        } catch (e: OutOfMemoryError) {
            return EvalOutcome.Failed(ScriptMessages.OOM)
        } finally {
            timer.cancel()
            try { ctx.close(true) } catch (_: Throwable) {}
        }
    }
}
