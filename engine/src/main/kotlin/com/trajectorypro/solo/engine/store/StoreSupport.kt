package com.trajectorypro.solo.engine.store

import com.trajectorypro.solo.engine.js.JsonbOrder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * [EngineStore.read]'s view for any store: every write (including [deleteInstance]) throws
 * [UnsupportedOperationException]; reads go to [inner].
 */
class ReadOnlyStoreTx(inner: StoreTx) : StoreTx by inner {
    private fun refuse(): Nothing = throw UnsupportedOperationException("write inside EngineStore.read")
    override fun insertInstance(row: InstanceRow): String = refuse()
    override fun updateInstance(row: InstanceRow) = refuse()
    override fun deleteInstance(id: String) = refuse()
    override fun upsertStep(row: StepRow) = refuse()
    override fun deleteStep(id: String) = refuse()
    override fun appendTrace(row: TraceRow): Long = refuse()
    override fun insertHistory(row: HistoryRow) = refuse()
    override fun deleteHistory(historyId: String): Boolean = refuse()
    override fun upsertStepRun(row: StepRunRow) = refuse()
    override fun insertSignature(row: SignatureRow) = refuse()
    override fun supersedeSignatures(instanceId: String, stepOid: String, atMs: Long): Int = refuse()
    override fun appendControlEvent(row: ControlEventRow) = refuse()
    override fun saveEnvResources(reg: EnvResourceRegistry) = refuse()
    override fun saveRuntimeCounters(c: RuntimeCounters) = refuse()
}

/**
 * The jsonb normalisation every store applies to a row's JSON columns before storing it: object
 * keys in PostgreSQL jsonb storage order ([JsonbOrder.reorder], recursively), so a reload sees the
 * reference's key order (C.11.4).
 */
object JsonbRows {
    private fun jsonb(o: JsonObject?): JsonObject? = o?.let { JsonbOrder.reorder(it) }
    private fun jsonb(a: JsonArray?): JsonArray? =
        a?.let { JsonbOrder.reorder(JsonObject(mapOf("a" to it)))["a"] as JsonArray }

    fun instance(r: InstanceRow): InstanceRow = r.copy(
        specJson = jsonb(r.specJson)!!, startingParams = jsonb(r.startingParams),
        propertyStore = jsonb(r.propertyStore)!!, engineState = jsonb(r.engineState)!!,
    )

    fun step(r: StepRow): StepRow = r.copy(stepParams = jsonb(r.stepParams)!!)

    fun history(r: HistoryRow): HistoryRow = r.copy(
        startingParams = jsonb(r.startingParams), outputs = jsonb(r.outputs), trace = jsonb(r.trace)!!,
        properties = jsonb(r.properties), stepParams = jsonb(r.stepParams), stepNames = jsonb(r.stepNames),
    )

    fun stepRun(r: StepRunRow): StepRunRow = r.copy(
        inputParameters = jsonb(r.inputParameters), outputParameters = jsonb(r.outputParameters),
        nodePath = jsonb(r.nodePath)!!,
    )
}
