package com.trajectorypro.solo.background

import com.trajectorypro.solo.engine.core.LiveRun
import com.trajectorypro.solo.engine.core.StepState
import com.trajectorypro.solo.engine.core.isUserWaiting

/** One step notification: [key] is `"$stepRowId@$startedAt"` (B7); the texts are workflow, step and runtime. */
data class StepNote(
    val key: String,
    val instanceId: String,
    val stepRowId: String,
    val title: String,
    val text: String,
    val subtext: String,
    val startedAt: Long,
)

/**
 * What to change on screen: [post] these, [cancel] those keys, show the group summary for [summaryCount] steps
 * (0 = none). [attention]: null leaves the attention notice as it is, 0 cancels it, n posts or updates it for n
schedules (the notice reflects the current count; it alerts only when the count rises).
 */
data class NoticeDiff(
    val post: List<StepNote>,
    val cancel: Set<String>,
    val summaryCount: Int,
    val attention: Int?,
)

/**
 * The pure notification diff (B7). Holds the keys seen while the app was visible (pruned on each pass to the keys
 * still waiting), the keys posted, and the last attention count, all in memory. A still-waiting step may be notified once more after a process death.
 */
class StepNotices {
    private val seen = HashSet<String>()
    private var posted = LinkedHashSet<String>()
    private var lastAttention = 0
    private var attentionShown = false

    /** How many keys are recorded as seen (test seam). */
    internal fun seenCountForTest(): Int = seen.size

    fun next(runs: List<LiveRun>, attention: Int, visible: Boolean): NoticeDiff {
        val waiting = LinkedHashMap<String, StepNote>()
        for (run in runs) for (s in run.activeSteps) {
            val at = s.startedAt
            if (s.isUserWaiting && s.state == StepState.WAITING_USER && at != null) {
                val key = "${s.stepRowId}@$at"
                waiting[key] = StepNote(key, run.instanceId, s.stepRowId, run.masterName, s.stepName, run.runtimeLabel, at)
            }
        }
        seen.retainAll(waiting.keys) // M10: forget steps that stopped waiting; a still-waiting seen key stays seen
        if (visible) {
            seen += waiting.keys
            val cancel = posted.toSet()
            posted = LinkedHashSet()
            lastAttention = attention
            val clear = attentionShown
            attentionShown = false
            return NoticeDiff(emptyList(), cancel, 0, if (clear) 0 else null)
        }
        val cancel = posted.filter { it !in waiting }.toSet()
        val kept = posted.filter { it in waiting }
        val fresh = waiting.values.filter { it.key !in seen && it.key !in posted }
            .sortedByDescending { it.startedAt }
            .take((MAX_POSTED - kept.size).coerceAtLeast(0))
        posted = LinkedHashSet(kept + fresh.map { it.key })
        val unseen = waiting.keys.count { it !in seen }
        val attentionOut = when {
            attention > lastAttention -> attention
            attention > 0 && attention != lastAttention && attentionShown -> attention // falls: update silently
            attention == 0 && attentionShown -> 0
            else -> null
        }
        attentionShown = attention > 0
        lastAttention = attention
        return NoticeDiff(fresh, cancel, if (unseen >= 2) unseen else 0, attentionOut)
    }

    companion object {
        const val MAX_POSTED = 20
    }
}
