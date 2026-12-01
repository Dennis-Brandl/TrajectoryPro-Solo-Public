package com.trajectorypro.solo.history

import com.trajectorypro.solo.engine.core.HistoryRecord
import com.trajectorypro.solo.engine.store.SignatureRow
import com.trajectorypro.solo.engine.store.StepRunRow
import com.trajectorypro.solo.running.statusWord
import java.time.ZoneId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One Step log entry: a step run (with its signatures), a control event, or a signature no step run holds. */
data class LogEntry(
    val key: String,
    val time: String,
    val text: String,
    val result: String? = null,
    val inLine: String? = null,
    val outLine: String? = null,
    /** What the operator entered on the step's form (labels and values), bound to an output or not. */
    val enteredLine: String? = null,
    /** `(signature id, line)`. */
    val signatures: List<Pair<String, String>> = emptyList(),
)

/** The History record, already formatted. [header] holds the label/value pairs in display order. */
data class RecordView(
    val title: String,
    val header: List<Pair<String, String>>,
    val zoneLine: String,
    val startingParams: String,
    val log: List<LogEntry>,
    val outputs: String,
)

private const val NONE = "None"

/** The end of the engine's marker text `{k} trace entries left out to keep this record readable`. */
private const val LEFT_OUT_SUFFIX = " trace entries left out to keep this record readable"

/**
 * The oids of the steps in [spec] whose form holds an e-signature block that authored `requireDifferentUser: true`
 * (sub-workflows included: every object with a string `oid` and a `form_document` is a step).
 */
fun stepsRequiringDifferentUser(spec: JsonObject?): Set<String> {
    val out = HashSet<String>()
    fun walk(e: JsonElement) {
        when (e) {
            is JsonObject -> {
                val oid = (e["oid"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val form = e["form_document"] as? JsonObject
                if (oid != null && form != null && esignatureRequiresDifferentUser(form)) out += oid
                e.values.forEach(::walk)
            }
            is JsonArray -> e.forEach(::walk)
            else -> Unit
        }
    }
    spec?.let(::walk)
    return out
}

/** The engine's `findESignatureBlock` walk (the first esignature block), reading its `requireDifferentUser`. */
private fun esignatureRequiresDifferentUser(form: JsonObject): Boolean {
    for (section in form["sections"] as? JsonArray ?: return false) {
        for (row in (section as? JsonObject)?.get("rows") as? JsonArray ?: continue) {
            for (b in (row as? JsonObject)?.get("blocks") as? JsonArray ?: continue) {
                val o = b as? JsonObject ?: continue
                if ((o["type"] as? JsonPrimitive)?.let { it.isString && it.content == "esignature" } != true) continue
                return (o["requireDifferentUser"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true
            }
        }
    }
    return false
}

/**
 * `Signed by {name} · "{meaning}" · {decision} · {time} · {method word}`; the meaning and decision only when stored.
 * ` · rules not checked` is added when the step authored a rule Solo does not enforce: `requireDifferentUser`
 * ([differentUserSteps], from the authored spec) or a role (the stored `roleName`).
 */
fun signatureLine(sig: SignatureRow, differentUserSteps: Set<String>, zone: ZoneId): String = buildList {
    add("Signed by ${sig.signerDisplayName ?: sig.signerLoginName}")
    sig.meaning?.takeIf { it.isNotBlank() }?.let { add("\"$it\"") }
    sig.decision?.takeIf { it.isNotBlank() }?.let { add(decisionWord(it)) }
    add(hhmmss(sig.signedAt, zone))
    methodWord(sig.method)?.let(::add)
    val differentUserUnchecked = !sig.differentUserEnforced && sig.stepOid in differentUserSteps
    val roleUnchecked = !sig.roleEnforced && sig.roleName != null
    if (differentUserUnchecked || roleUnchecked) add("rules not checked")
}.joinToString(" · ")

private fun timeRange(run: StepRunRow, zone: ZoneId): String {
    val end = hhmmss(run.finishedAt, zone)
    val start = run.startedAt ?: return end
    return "${hhmmss(start, zone)}–$end"
}

/** [rec] as the record screen shows it; [spec] is the run's authored spec when it can still be found. */
fun recordView(rec: HistoryRecord, spec: JsonObject?, zone: ZoneId): RecordView {
    val row = rec.row
    val differentUser = stepsRequiringDifferentUser(spec)
    val signed = rec.signatures.filter { it.outcome == "signed" }
    val passes = rec.stepRuns.groupingBy { it.stepOid }.eachCount()
    val claimed = HashSet<String>()

    data class Timed(val at: Long, val entry: LogEntry)
    val timed = ArrayList<Timed>()
    for (run in rec.stepRuns) {
        val from = run.startedAt ?: run.finishedAt
        val sigs = signed.filter {
            it.id !in claimed && it.stepInstanceId == run.stepInstanceId && it.stepOid == run.stepOid && it.signedAt in from..run.finishedAt
        }
        sigs.forEach { claimed += it.id }
        val n = passes[run.stepOid] ?: 1
        timed += Timed(
            from,
            LogEntry(
                key = run.id,
                time = timeRange(run, zone),
                text = if (n > 1) "${run.stepName} (${run.runNumber} of $n)" else run.stepName,
                result = stepResultWord(run.result),
                inLine = pairsText(run.inputParameters)?.let { "In: $it" },
                outLine = pairsText(run.outputParameters)?.let { "Out: $it" },
                enteredLine = pairsText(run.formValues)?.let { "Entered: $it" },
                signatures = sigs.map { it.id to signatureLine(it, differentUser, zone) },
            ),
        )
    }
    for (ev in rec.controlEvents) {
        timed += Timed(ev.atMs, LogEntry("event-${ev.id}", hhmmss(ev.atMs, zone), controlEventText(ev.verb, ev.effect, ev.reason)))
    }
    // The engine's size guard (HistoryLimits) puts one WARNING entry where it left trace entries out; say so in the log.
    for ((i, e) in row.trace.withIndex()) {
        val o = e as? JsonObject ?: continue
        val text = (o["error"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        if ((o["step_oid"] as? JsonPrimitive)?.content != "" || !text.endsWith(LEFT_OUT_SUFFIX)) continue
        val ts = (o["timestamp"] as? JsonPrimitive)?.content?.toLongOrNull() ?: continue
        timed += Timed(ts, LogEntry("trace-gap-$i", hhmmss(ts, zone), text))
    }
    for (sig in signed.filter { it.id !in claimed }) {
        timed += Timed(sig.signedAt, LogEntry("sig-${sig.id}", hhmmss(sig.signedAt, zone), sig.stepName, signatures = listOf(sig.id to signatureLine(sig, differentUser, zone))))
    }

    val outputs = (row.outputs ?: JsonArray(emptyList())).mapNotNull { o ->
        val obj = o as? JsonObject ?: return@mapNotNull null
        val name = valueText(obj["name"]).ifEmpty { return@mapNotNull null }
        "$name = ${valueText(obj["value"])}"
    }

    return RecordView(
        title = "${row.runtimeLabel} · ${row.masterName} v${row.masterVersion}",
        header = listOf(
            "Final state" to statusWord(row.finalState),
            "Started" to (row.startedAt?.let { dateTime(it, zone) } ?: "—"),
            "Finished" to dateTime(row.finishedAt, zone),
            "Duration" to durationText(row.startedAt, row.finishedAt),
        ),
        zoneLine = zoneLine(zone, row.finishedAt),
        startingParams = pairsText(row.startingParams) ?: NONE,
        log = timed.sortedBy { it.at }.map { it.entry },
        outputs = outputs.joinToString(" · ").ifEmpty { NONE },
    )
}
