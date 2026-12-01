package com.trajectorypro.solo.library.pkg

import com.trajectorypro.solo.library.zip.StagedBlob

/**
 * Resolves each referenced filename: bare `filename`, then `{imageOid}-{filename}`, then the first
 * entry (in [byPath] order) ending `-{filename}`. The first resolution of a filename wins and
 * unresolved references are dropped. [byPath] is keyed by the path after `images/`.
 */
fun resolveImages(refs: List<ImageRef>, byPath: Map<String, StagedBlob>): Map<String, StagedBlob> {
    val out = LinkedHashMap<String, StagedBlob>()
    for (ref in refs) {
        if (ref.filename in out) continue
        var blob = byPath[ref.filename]
        if (blob == null && ref.imageOid != null) blob = byPath["${ref.imageOid}-${ref.filename}"]
        if (blob == null) {
            val suffix = "-${ref.filename}"
            blob = byPath.entries.firstOrNull { it.key.endsWith(suffix) }?.value
        }
        if (blob != null) out[ref.filename] = blob
    }
    return out
}
