package com.trajectorypro.solo.engine.validation

/** One validation finding. `stepOid` is set when the finding is attached to a step. */
data class ValidationIssue(val code: String, val message: String, val stepOid: String? = null)

/**
 * Result of [Validator.validate] (engine spec A.8.1). Only the FIRST fatal error is reported:
 * [errorCode] is its code and [errors] holds exactly that one issue. [warnings] is non-empty only
 * on a valid result.
 */
data class ValidationResult(
    val valid: Boolean,
    val errorCode: String? = null,
    val errors: List<ValidationIssue> = emptyList(),
    val warnings: List<ValidationIssue> = emptyList(),
) {
    /** The first error's message (reference `error_message`). */
    val errorMessage: String? get() = errors.firstOrNull()?.message
}

/** Internal: build the reference's `{ valid:false, error_code, error_message }` result. */
internal fun failure(code: String, message: String, stepOid: String? = null) =
    ValidationResult(valid = false, errorCode = code, errors = listOf(ValidationIssue(code, message, stepOid)))

/** Internal: reference `fail(code, msg, oid?)` — appends ` (step <oid>)` when oid is non-empty. */
internal fun failStep(code: String, msg: String, oid: String? = null) =
    failure(code, if (!oid.isNullOrEmpty()) "$msg (step $oid)" else msg, oid?.takeIf { it.isNotEmpty() })
