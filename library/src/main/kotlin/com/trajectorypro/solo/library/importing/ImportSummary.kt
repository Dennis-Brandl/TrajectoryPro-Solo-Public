package com.trajectorypro.solo.library.importing

import com.trajectorypro.solo.engine.core.EnvDefinitionConflict
import com.trajectorypro.solo.library.pkg.EntryKey

enum class ImportStatus { LOADED, ALREADY_PRESENT, REPLACED, REFUSED, FAILED }

/**
 * One line of the import summary, in plan order. [name] is the workflow's display name (the file's
 * name for a refused file, whose [key] is null). [message] is the Global Constraints copy, or null
 * for LOADED, REPLACED and an ALREADY_PRESENT the operator chose not to replace.
 * [envWarnings] / [envConflicts] come from importing this workflow's environments (L8): empty
 * unless the workflow was loaded or replaced.
 */
data class SummaryItem(
    val name: String,
    val key: EntryKey?,
    val status: ImportStatus,
    val message: String?,
    val needsV2Reasons: List<String>,
    val warnings: List<String>,
    val envWarnings: List<String>,
    val envConflicts: List<EnvDefinitionConflict>,
)

data class ImportSummary(val items: List<SummaryItem>)

sealed interface DeleteOutcome {
    data object Deleted : DeleteOutcome
    data class Refused(val message: String) : DeleteOutcome
}
