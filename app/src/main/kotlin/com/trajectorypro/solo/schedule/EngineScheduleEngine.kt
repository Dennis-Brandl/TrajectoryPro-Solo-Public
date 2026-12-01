package com.trajectorypro.solo.schedule

import com.trajectorypro.solo.engine.core.MissionEngine
import com.trajectorypro.solo.engine.core.RunEnding
import com.trajectorypro.solo.scheduling.ports.CreatedRun
import com.trajectorypro.solo.scheduling.ports.ScheduleEngine
import com.trajectorypro.solo.scheduling.ports.ScheduleRunEnding
import kotlinx.serialization.json.JsonObject

/**
 * The scheduler's [ScheduleEngine] over the app's [MissionEngine], called directly: the tick and the
 * schedule units already run on the engine thread (EngineRuntime). [createRun] joins the open
 * schedule transaction (S4) and only inserts; [created] counts its calls so the runtime knows when a
 * tick created runs and must pump again (S6). A rolled-back unit still counts: one extra pump, no harm.
 */
class EngineScheduleEngine(private val engine: MissionEngine) : ScheduleEngine {
    /** Engine thread only. */
    var created = 0L
        private set

    override fun createRun(spec: JsonObject, params: Map<String, String>, itemRunId: String, scheduleLabel: String): CreatedRun {
        val id = engine.createInstance(spec, params, triggeredBy = TRIGGERED_BY, scheduleItemRunId = itemRunId, scheduleLabel = scheduleLabel)
        created++
        val label = engine.instance(id)?.runtimeLabel ?: error("run $id was created but cannot be read")
        return CreatedRun(id, label)
    }

    override fun ending(instanceId: String): ScheduleRunEnding? = engine.runEnding(instanceId)?.toScheduleEnding()

    override fun exists(instanceId: String): Boolean = engine.instanceExists(instanceId)

    companion object {
        /** S9. */
        const val TRIGGERED_BY = "schedule"
    }
}

/** The engine's [RunEnding] as the scheduler's port type. */
fun RunEnding.toScheduleEnding() = ScheduleRunEnding(finalState, startingParams, outputs, finishedAt, runtimeLabel, startedAt)
