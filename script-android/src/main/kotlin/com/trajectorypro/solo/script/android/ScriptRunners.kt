package com.trajectorypro.solo.script.android

import android.content.Context
import android.webkit.WebView
import androidx.javascriptengine.JavaScriptSandbox
import com.trajectorypro.solo.engine.script.WrappedScriptRunner

/** Picks the device's script runner (spec D.3). */
object ScriptRunners {
    /** JavaScriptSandbox feature flags, in the order [describe] lists them. */
    private val FEATURES = listOf(
        JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION,
        JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE,
        JavaScriptSandbox.JS_FEATURE_PROMISE_RETURN,
        JavaScriptSandbox.JS_FEATURE_PROVIDE_CONSUME_ARRAY_BUFFER,
        JavaScriptSandbox.JS_FEATURE_WASM_COMPILATION,
        JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT,
        JavaScriptSandbox.JS_FEATURE_CONSOLE_MESSAGING,
        JavaScriptSandbox.JS_FEATURE_EVALUATE_FROM_FD,
        JavaScriptSandbox.JS_FEATURE_MESSAGE_PORTS,
    )

    /**
     * [SandboxScriptRunner] when the WebView provides JavaScriptSandbox, else the [QuickJsScriptRunner] fallback;
     * the caller closes it when done.
     *
     * @throws IllegalStateException when the fallback is picked and its native library cannot be loaded (probed
     *   here, so the failure shows at creation rather than on every script).
     */
    fun create(context: Context): WrappedScriptRunner = create(context, forceQuickJs = false)

    /** As [create]; [forceQuickJs] picks the QuickJS fallback even where JavaScriptSandbox is supported. */
    fun create(context: Context, forceQuickJs: Boolean): WrappedScriptRunner =
        if (!forceQuickJs && JavaScriptSandbox.isSupported()) SandboxScriptRunner(context)
        else createQuickJs { QuickJsScriptRunner.engineVersion() }

    /** The QuickJS fallback after [probe] loads its native library; a [LinkageError] becomes [IllegalStateException]. */
    internal fun createQuickJs(probe: () -> Unit): QuickJsScriptRunner {
        try {
            probe()
        } catch (e: LinkageError) {
            throw IllegalStateException("QuickJS script engine unavailable: its native library could not be loaded", e)
        }
        return QuickJsScriptRunner()
    }

    /**
     * One line naming the runner [create] picks: for JavaScriptSandbox the WebView providing it and the sandbox
     * features it reports, for QuickJS its engine version (Settings -> About). May connect to the sandbox: call off
     * the main thread.
     */
    fun describe(context: Context): String = describe(context, forceQuickJs = false)

    /** As [describe], for the runner `create(context, forceQuickJs)` picks. */
    fun describe(context: Context, forceQuickJs: Boolean): String {
        if (forceQuickJs || !JavaScriptSandbox.isSupported()) {
            val why = if (forceQuickJs) "forced" else "JavaScriptSandbox not supported"
            val version = try { QuickJsScriptRunner.engineVersion() } catch (e: Throwable) {
                "unavailable (${e.javaClass.simpleName})"
            }
            return "QuickJS $version (fallback: $why)"
        }
        val webView = WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } ?: "unknown WebView"
        val features = try {
            SandboxScriptRunner.Connection.acquire()
            try {
                val sandbox = SandboxScriptRunner.Connection.get(context.applicationContext ?: context)
                FEATURES.filter { sandbox.isFeatureSupported(it) }.joinToString(", ")
            } finally {
                SandboxScriptRunner.Connection.release()
            }
        } catch (e: Exception) {
            "unavailable (${e.javaClass.simpleName})"
        }
        return "JavaScriptSandbox (V8, $webView); features: $features"
    }
}
