package com.trajectorypro.solo.formkit.ui.blocks

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.trajectorypro.solo.formkit.model.ESignatureBlock
import com.trajectorypro.solo.formkit.model.TypeToken
import com.trajectorypro.solo.formkit.ui.BlockSizing
import com.trajectorypro.solo.formkit.ui.FormMetrics
import com.trajectorypro.solo.formkit.ui.LocalFormEnv
import com.trajectorypro.solo.formkit.ui.sp

internal const val ESIGNATURE_HEADING = "E-signature"
internal const val SIGN_ACTION = "Sign"

/**
 * The e-signature block in Solo (D4): a bordered box with the heading, the meaning, the host's
 * hint and the host's error. No credential fields and no role line. With [FormHost.onSign] a tap on
 * the box collects the screen lock (phone pass); otherwise it is collected when the button is pressed.
 * [FormHost.signatureDone] puts a check before the hint.
 */
@Composable
internal fun ESignatureBlockView(block: ESignatureBlock, sizing: BlockSizing) {
    val env = LocalFormEnv.current
    val c = env.colors
    val small = env.bodyStyle.copy(fontSize = TypeToken.SM.sp())
    Column(
        Modifier
            .fillMaxWidth()
            .capWidth(sizing)
            .floor(sizing)
            .testTag("content:${block.id}")
            .border(1.dp, if (env.host.signatureDone) c.accent else c.border, RoundedCornerShape(FormMetrics.ControlRadius))
            .then(
                env.host.onSign?.let { sign ->
                    Modifier.clip(RoundedCornerShape(FormMetrics.ControlRadius)).clickable(onClickLabel = SIGN_ACTION, role = Role.Button, onClick = sign)
                } ?: Modifier,
            )
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            block.label?.takeIf { it.isNotEmpty() } ?: ESIGNATURE_HEADING,
            style = env.bodyStyle.copy(fontWeight = FontWeight.SemiBold),
        )
        block.meaning?.takeIf { it.isNotEmpty() }?.let { Text(it, style = env.bodyStyle) }
        env.host.signatureHint?.takeIf { it.isNotEmpty() }?.let { hint ->
            if (env.host.signatureDone) {
                Text("✓ $hint", style = small.copy(color = c.accent, fontWeight = FontWeight.SemiBold), modifier = Modifier.testTag("signature-done:${block.id}"))
            } else {
                Text(hint, style = small.copy(color = c.textMuted))
            }
        }
        env.host.signatureError?.takeIf { it.isNotEmpty() }?.let {
            Text(it, style = small.copy(color = c.danger), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        }
    }
}
