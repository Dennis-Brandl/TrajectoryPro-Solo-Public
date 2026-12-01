package com.trajectorypro.solo.library.pkg

import com.trajectorypro.solo.library.zip.PackageKind
import com.trajectorypro.solo.library.zip.StagedBlob
import kotlinx.serialization.json.JsonObject

/** The identity of one stored workflow version (design call: `(oid, version, state)`). */
data class EntryKey(val oid: String, val version: String, val state: String)

/** One workflow found in a package. [images] is keyed by bare filename and holds only the resolved ones. */
data class ParsedWorkflow(
    val root: JsonObject,
    val key: EntryKey,
    val name: String,
    val libraryName: String?,
    val description: String?,
    val environments: List<JsonObject>,
    val images: Map<String, StagedBlob>,
    val warnings: List<String>,
)

/** [unusedStaged] holds every staged image copy no workflow resolved to (by handle), for the caller to discard. */
data class ParsedPackage(
    val kind: PackageKind.Kind,
    val workflows: List<ParsedWorkflow>,
    val warnings: List<String>,
    val unusedStaged: List<StagedBlob>,
)
