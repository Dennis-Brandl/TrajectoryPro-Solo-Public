package com.trajectorypro.solo.library.importing

import com.trajectorypro.solo.library.pkg.EntryKey
import com.trajectorypro.solo.library.pkg.ParsedWorkflow
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.StagedBlob
import java.io.InputStream

/** One picked file. [open] may be called more than once; each call returns a fresh stream. */
data class ImportFile(val displayName: String?, val open: () -> InputStream)

/** What [ImportService.commit] would do with one workflow, decided by [ImportService.plan]. */
sealed interface Decision {
    /** The key is not stored: it will be loaded. */
    data object New : Decision

    /** The key is stored with the same canonical content (or an earlier file of this plan holds the same workflow). */
    data object Identical : Decision

    /** A reloadable state (Draft, InTest, InReview) with different content; replacing needs [liveRuns] == 0. */
    data class ReplaceOffered(val liveRuns: Int) : Decision

    /** A released state with different content: the version must be raised (L2). */
    data object RefusedReleased : Decision

    /** A.8 validation failed; [message] is the validator's first error. */
    data class Invalid(val message: String) : Decision

    /** The stored `specJson` would exceed `ZipLimits.maxSpecJsonBytes`. */
    data object TooLarge : Decision

    /** An earlier workflow of the same file has this key (or, from another file, the same key with other content). */
    data object DuplicateInPackage : Decision

    /** The whole file was refused; the item stands for the file and carries no workflow. */
    data class FileRefused(val reason: Refusal) : Decision
}

/**
 * One workflow of the plan (or one refused file). [file] is the file's display name, [fileIndex]
 * its position in the planned list. [workflow] is the parsed data (null for [Decision.FileRefused]);
 * [specJson] is the root JSON as it will be stored and [contentHash] its canonical hash (both null
 * for a refused file). [warnings] are the package's parse warnings plus the validator's warnings.
 */
data class PlanItem(
    val file: String?,
    val fileIndex: Int,
    val workflowName: String,
    val key: EntryKey?,
    val decision: Decision,
    val workflow: ParsedWorkflow?,
    val specJson: String?,
    val contentHash: String?,
    val needsV2Reasons: List<String>,
    val warnings: List<String>,
)

/**
 * The result of [ImportService.plan]: show it for confirmation, then pass it to
 * [ImportService.commit] or [ImportService.cancel] exactly once. [unusedStaged] are staged images
 * no workflow references; they are discarded by either call.
 */
data class ImportPlan(val items: List<PlanItem>, val unusedStaged: List<StagedBlob> = emptyList()) {
    /** The items the operator may choose to replace (Review dialog). */
    val replaceOffers: List<PlanItem> get() = items.filter { it.decision is Decision.ReplaceOffered }

    /** Every staged blob this plan holds (images of every item plus [unusedStaged]), each once. */
    internal fun stagedBlobs(): Set<StagedBlob> =
        LinkedHashSet<StagedBlob>().apply {
            items.forEach { i -> i.workflow?.images?.values?.let { addAll(it) } }
            addAll(unusedStaged)
        }
}
