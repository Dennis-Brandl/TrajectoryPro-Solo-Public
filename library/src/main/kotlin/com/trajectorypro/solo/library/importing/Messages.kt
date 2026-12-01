package com.trajectorypro.solo.library.importing

import com.trajectorypro.solo.library.zip.Refusal

/** The import screens' copy, verbatim from the plan's Global Constraints (`{x}` substituted). */
object Messages {
    const val V2_PACKAGE = "Environment and action packages need Mission Solo version 2."
    const val NOT_A_PACKAGE = "This is not a workflow package. Mission Solo imports .WFmasterX, .WFmaster and .WFlibX files."
    const val UNSAFE_PATH = "The package contains an unsafe file path."
    const val PACKAGE_TOO_LARGE = "The package is too large to import."
    const val DAMAGED = "The package could not be read. It may be damaged."
    const val NO_ROOT = "No workflow was found in the package."
    const val BAD_JSON = "The workflow file is not valid JSON."
    const val SPEC_TOO_LARGE = "This workflow is too large to run on this device."
    const val IDENTICAL = "No changes since the last load."
    const val DELETE_BLOCKED = "This version has live runs. Finish or stop them first."
    /** Plan 6 delete guard; `{label}` is the first live Runtime Schedule's label ([deleteScheduled]). */
    const val DELETE_SCHEDULED = "Schedule {label} uses this version. Cancel it before deleting this version."
    const val DUPLICATE_IN_PACKAGE = "Duplicate of an earlier workflow in this package."
    const val NEEDS_V2_BADGE = "Needs v2"
    const val NEEDS_V2_RUN = "This workflow needs Mission Solo version 2 to run."

    /**
     * Not in the Global Constraints table (it has no FAILED copy): shown when saving one workflow
     * failed unexpectedly (storage error). Nothing of that workflow was stored.
     */
    const val SAVE_FAILED = "The workflow could not be saved. Try importing it again."

    fun invalid(errorMessage: String) = "The workflow is not valid: $errorMessage"
    fun released(version: String, state: String) = "Version $version $state is already loaded; raise the version to load changes."
    fun deleteScheduled(label: String) = DELETE_SCHEDULED.replace("{label}", label)
    fun replaceBlocked(n: Int) = "Finish or stop its $n live run(s) before replacing it."

    fun refusal(r: Refusal): String = when (r) {
        Refusal.V2_PACKAGE -> V2_PACKAGE
        Refusal.NOT_A_PACKAGE -> NOT_A_PACKAGE
        Refusal.UNSAFE_PATH -> UNSAFE_PATH
        Refusal.TOO_LARGE -> PACKAGE_TOO_LARGE
        Refusal.DAMAGED -> DAMAGED
        Refusal.NO_ROOT -> NO_ROOT
        Refusal.BAD_JSON -> BAD_JSON
    }
}
