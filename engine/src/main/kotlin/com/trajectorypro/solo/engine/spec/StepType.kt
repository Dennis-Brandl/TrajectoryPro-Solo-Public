package com.trajectorypro.solo.engine.spec

/** Step type literals, engine spec A.3.1. [wire] is the exact string stored in `step_type`. */
enum class StepType(val wire: String) {
    START("START"),
    END("END"),
    ACTION_PROXY("ACTION PROXY"),
    WORKFLOW_PROXY("WORKFLOW PROXY"),
    SELECT_1("SELECT 1"),
    WAIT_ANY("WAIT ANY"),
    PARALLEL("PARALLEL"),
    WAIT_ALL("WAIT ALL"),
    MATH("MATH"),
    SCRIPT("SCRIPT"),
    GATE("GATE"),
    YES_NO("YES_NO"),
    USER_INTERACTION("USER_INTERACTION"),
    CATCH("CATCH"),
    RETURN("RETURN");

    companion object {
        private val byWire: Map<String, StepType> = entries.associateBy { it.wire }
        fun fromWire(s: String): StepType? = byWire[s]
    }
}

/**
 * Port of `canonicalStepType` (core/step-handlers.ts): the only rewrite is `SELECT_1` -> `SELECT 1`;
 * every other string must match a wire literal exactly (case/whitespace sensitive). Unknown -> null.
 */
fun canonicalStepType(raw: String?): StepType? {
    if (raw == null) return null
    if (raw == "SELECT_1") return StepType.SELECT_1
    return StepType.fromWire(raw)
}

private val AUTO_COMPLETING = setOf(
    StepType.START, StepType.END, StepType.PARALLEL, StepType.WAIT_ANY, StepType.SELECT_1,
    StepType.SCRIPT, StepType.MATH, StepType.CATCH, StepType.RETURN,
)

/** Port of `isAutoCompleting` (core/step-handlers.ts). */
fun isAutoCompleting(type: StepType): Boolean = type in AUTO_COMPLETING

/** Port of `needsUserAction` (core/step-handlers.ts). */
fun needsUserAction(type: StepType): Boolean =
    type == StepType.USER_INTERACTION || type == StepType.YES_NO || type == StepType.ACTION_PROXY
