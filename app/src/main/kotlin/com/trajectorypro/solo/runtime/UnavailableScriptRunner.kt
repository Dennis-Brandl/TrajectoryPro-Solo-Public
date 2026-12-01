package com.trajectorypro.solo.runtime

import com.trajectorypro.solo.engine.script.RepeatingRun
import com.trajectorypro.solo.engine.script.ScriptResult
import com.trajectorypro.solo.engine.script.ScriptRunner

/**
 * The runner [EngineRuntime] uses when no real one could be created (design call P11): every script fails with
 * [message], which the engine turns into an ordinary step error (catchable by a try/catch block), never a crash.
 * An empty source needs no JavaScript and keeps the [ScriptRunner] contract (a no-op / an open gate / done).
 */
class UnavailableScriptRunner(val reason: String) : ScriptRunner {
    val message: String = "Scripts can't run on this device: $reason"

    override fun runOneShot(
        source: String,
        inputs: LinkedHashMap<String, String>,
        outputSpecIds: List<String>?,
    ): ScriptResult<Map<String, String?>> =
        if (source.isEmpty()) ScriptResult.Ok(emptyMap()) else ScriptResult.Failed(message)

    override fun runRepeating(
        source: String,
        inputs: LinkedHashMap<String, String>,
        outputSpecIds: List<String>?,
        stateJson: String,
    ): ScriptResult<RepeatingRun> =
        if (source.isEmpty()) ScriptResult.Ok(RepeatingRun(done = true, stateJson = stateJson.ifEmpty { "{}" }, outputs = emptyMap()))
        else ScriptResult.Failed(message)

    override fun runGate(source: String, inputs: LinkedHashMap<String, String>): ScriptResult<Boolean> =
        if (source.isEmpty()) ScriptResult.Ok(true) else ScriptResult.Failed(message)
}
