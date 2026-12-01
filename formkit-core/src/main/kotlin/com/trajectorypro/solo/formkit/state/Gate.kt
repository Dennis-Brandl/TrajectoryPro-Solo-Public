package com.trajectorypro.solo.formkit.state

import com.trajectorypro.solo.formkit.model.CheckboxBlock
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.FormDocument
import com.trajectorypro.solo.formkit.model.RadioBlock
import com.trajectorypro.solo.formkit.model.TextInputBlock
import com.trajectorypro.solo.formkit.model.TextInputMode
import com.trajectorypro.solo.formkit.model.TextareaBlock
import com.trajectorypro.solo.formkit.model.TimerBlock

/** The latest validation result: may the step go on, and which required fields are missing. */
data class Gate(val ok: Boolean, val missing: List<String>)

/** Host-owned credential draft (reference esignature.ts). Never part of the values, never stored. */
class SignatureDraft(val loginName: String, val password: String) {
    // Not a data class: the generated toString would print the password into logs (spec P.4).
    override fun toString(): String = "SignatureDraft(loginName=<redacted>, password=<redacted>)"

    override fun equals(other: Any?): Boolean =
        other is SignatureDraft && other.loginName == loginName && other.password == password

    override fun hashCode(): Int = 31 * loginName.hashCode() + password.hashCode()
}

/** Both fields non-blank after trimming (reference `isSignatureDraftComplete`). */
fun isSignatureDraftComplete(draft: SignatureDraft?): Boolean =
    draft != null && draft.loginName.jsTrim().isNotEmpty() && draft.password.jsTrim().isNotEmpty()

/**
 * Exact port of the reference `computeValidation` (spec V.3). Walks the desktop `rows` of every
 * section in document order, whatever the screen type and whatever is visible. `missing` lists
 * required inputs with no answer, number-mode text inputs (required or not) holding text that is
 * not a number, `blockDone` timers not in [settled], and an e-signature block while [signature]
 * is incomplete. A field name is listed once.
 */
fun computeValidation(
    doc: FormDocument,
    values: FormValues,
    settled: Set<String>,
    signature: SignatureDraft?,
): Gate {
    val missing = ArrayList<String>()
    fun add(name: String) {
        if (name !in missing) missing.add(name)
    }
    for (section in doc.sections) for (row in section.rows) for (block in row.blocks) {
        when (block) {
            is TextInputBlock -> {
                val v = values[block.fieldName]
                val notANumber = block.inputMode == TextInputMode.NUMBER && v is FieldValue.Text &&
                    v.v.jsTrim().isNotEmpty() && !NumberText.isComplete(v.v)
                if ((block.required == true && isEmpty(v)) || notANumber) add(block.fieldName)
            }
            is TextareaBlock -> if (block.required == true && isEmpty(values[block.fieldName])) add(block.fieldName)
            is CheckboxBlock -> if (block.required == true && isEmpty(values[block.fieldName])) add(block.fieldName)
            is RadioBlock -> if (block.required == true && isEmpty(values[block.fieldName])) add(block.fieldName)
            is TimerBlock -> if (block.blockDone == true && block.fieldName !in settled) add(block.fieldName)
            is ESignatureBlock -> if (!isSignatureDraftComplete(signature)) add(block.fieldName)
            else -> {}
        }
    }
    return Gate(missing.isEmpty(), missing)
}

/** No answer: absent, blank text, or an empty selection. A number is an answer. */
private fun isEmpty(v: FieldValue?): Boolean = when (v) {
    null -> true
    is FieldValue.Text -> v.v.jsTrim().isEmpty()
    is FieldValue.Choices -> v.v.isEmpty()
    is FieldValue.Num -> false
}
