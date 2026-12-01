package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.sp

/**
 * The field label (spec R.2): `sm`, weight 500, above the control, with ` *` in `danger` when
 * required. The star is decorative: assistive tech learns required-ness from the control (R.13).
 * No label draws nothing.
 */
@Composable
internal fun FieldLabel(label: String?, required: Boolean?, modifier: Modifier = Modifier) {
    if (label.isNullOrEmpty()) return
    val env = LocalFormEnv.current
    val style = env.bodyStyle.copy(fontSize = TypeToken.SM.sp(), fontWeight = FontWeight.Medium)
    Row(modifier) {
        Text(label, style = style, modifier = Modifier.weight(1f, fill = false))
        if (required == true) {
            Text(" *", style = style.copy(color = env.colors.danger), modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

/** A single control's accessibility label: the field label, with `, required` appended (spec R.13). */
internal fun controlDescription(label: String?, required: Boolean?): String? {
    val base = label?.takeIf { it.isNotEmpty() }
    return when {
        required != true -> base
        base == null -> "Required"
        else -> "$base, required"
    }
}

/** A group's accessibility name: `<label> (required)`, or `Required` with no label (spec R.13). */
internal fun groupDescription(label: String?, required: Boolean?): String? {
    val base = label?.takeIf { it.isNotEmpty() }
    return when {
        required != true -> base
        base == null -> "Required"
        else -> "$base (required)"
    }
}
