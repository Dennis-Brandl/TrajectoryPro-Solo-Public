package com.trajectorypro.solo.library.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/** The picker (L7): unfiltered, multiple, opening in Downloads (minSdk is 26, so the extra always exists). */
class OpenWorkflowFiles : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildRootUri("com.android.providers.downloads.documents", "downloads"),
        )
}

/** The Uris an incoming VIEW intent points at: its data plus any ClipData items. */
fun Intent.importUris(): List<Uri> {
    if (action != Intent.ACTION_VIEW) return emptyList()
    val out = LinkedHashSet<Uri>()
    data?.let { out += it }
    clipData?.let { c -> for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { out += it } }
    return out.toList()
}

/** An Import button that opens the picker, plus the review/summary dialog. Task 10 embeds this in the Library screen. */
@Composable
fun ImportScreen(flow: ImportFlow, modifier: Modifier = Modifier) {
    val picker = rememberLauncherForActivityResult(OpenWorkflowFiles()) { uris -> flow.start(uris) }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Button(onClick = { picker.launch(arrayOf("*/*")) }) { Text("Import") }
    }
    ImportSummaryDialog(flow)
}
