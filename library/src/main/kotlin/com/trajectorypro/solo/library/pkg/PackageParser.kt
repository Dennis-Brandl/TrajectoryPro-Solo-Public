package com.trajectorypro.solo.library.pkg

import com.trajectorypro.solo.library.zip.EntryUse
import com.trajectorypro.solo.library.zip.PackageKind
import com.trajectorypro.solo.library.zip.PackageRefused
import com.trajectorypro.solo.library.zip.Refusal
import com.trajectorypro.solo.library.zip.SafeZipReader
import com.trajectorypro.solo.library.zip.StagedBlob
import com.trajectorypro.solo.library.zip.Staging
import com.trajectorypro.solo.library.zip.ZipEntryData
import com.trajectorypro.solo.library.zip.ZipLimits
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Turns a picked file into [ParsedPackage]. Throws [PackageRefused]; nothing is partially returned. */
object PackageParser {
    fun parse(displayName: String?, open: () -> InputStream, limits: ZipLimits, staging: Staging): ParsedPackage {
        val head = open().use { it.readNBytes(HEAD_BYTES) }
        val kind = PackageKind.of(displayName, head)
        return when (kind) {
            PackageKind.Kind.REFUSED_V2 -> throw PackageRefused(Refusal.V2_PACKAGE, displayName)
            PackageKind.Kind.UNKNOWN -> throw PackageRefused(Refusal.NOT_A_PACKAGE, displayName)
            PackageKind.Kind.MASTER -> parseBare(open, limits)
            else -> open().use { parseZip(kind, it, limits, staging) }
        }
    }

    private fun parseBare(open: () -> InputStream, limits: ZipLimits): ParsedPackage {
        val bytes = open().use { readBounded(it, limits.maxJsonEntryBytes) }
        val root = parseObject(bytes, limits)
        return ParsedPackage(PackageKind.Kind.MASTER, listOf(workflow(root, environmentSpecs(root), emptyMap())), emptyList(), emptyList())
    }

    private fun parseZip(kind: PackageKind.Kind, input: InputStream, limits: ZipLimits, staging: Staging): ParsedPackage {
        val sniff = kind == PackageKind.Kind.UNKNOWN_ZIP
        val wantMaster = sniff || kind == PackageKind.Kind.MASTER_X
        val wantLib = sniff || kind == PackageKind.Kind.LIBRARY_X
        var masterTaken = false
        var libTaken = false
        val read = SafeZipReader.read(input, limits, staging) { name ->
            val lower = name.lowercase(java.util.Locale.ROOT)
            when {
                '/' !in name && lower.endsWith(".wfmaster") && wantMaster ->
                    if (masterTaken) EntryUse.IGNORE_WARN else { masterTaken = true; EntryUse.JSON }
                '/' !in name && lower.endsWith(".wflib") && wantLib ->
                    if (libTaken) EntryUse.IGNORE_WARN else { libTaken = true; EntryUse.JSON }
                name.startsWith("environments/") && lower.endsWith(".wfenvir") -> EntryUse.JSON
                name.startsWith("images/") -> EntryUse.IMAGE
                name.startsWith("actions/") || name.startsWith("steps/") || name == "manifest.json" -> EntryUse.IGNORE_SILENT
                else -> EntryUse.IGNORE_WARN
            }
        }

        val warnings = ArrayList(read.warnings)
        val envObjects = ArrayList<JsonObject>()
        val byPath = LinkedHashMap<String, StagedBlob>()
        var masterRoot: ZipEntryData.Json? = null
        var libRoot: ZipEntryData.Json? = null
        for (e in read.entries) when (e) {
            is ZipEntryData.Image -> byPath[e.name.removePrefix("images/")] = e.staged
            is ZipEntryData.Json -> when {
                e.name.startsWith("environments/") -> {
                    val parsed = tryParse(e.bytes, limits)
                    if (parsed == null) warnings += "Skipped environment file ${e.name}: not valid JSON."
                    else (parsed as? JsonObject)?.let { envObjects += environmentSpecs(it) }
                }
                e.name.lowercase(java.util.Locale.ROOT).endsWith(".wfmaster") -> masterRoot = masterRoot ?: e
                else -> libRoot = libRoot ?: e
            }
        }

        val workflows: List<ParsedWorkflow>
        val resolvedKind: PackageKind.Kind
        if (wantMaster && masterRoot != null) {
            resolvedKind = PackageKind.Kind.MASTER_X
            val root = parseObject(masterRoot.bytes, limits)
            workflows = listOf(workflow(root, mergeEnvironments(environmentSpecs(root), envObjects), resolveImages(imageRefs(root), byPath)))
        } else if (wantLib && libRoot != null) {
            resolvedKind = PackageKind.Kind.LIBRARY_X
            val specs = (parseObject(libRoot.bytes, limits)["workflow_specifications"] as? JsonArray) ?: JsonArray(emptyList())
            if (specs.isEmpty()) throw PackageRefused(Refusal.NO_ROOT, "no workflow_specifications")
            workflows = specs.map { spec ->
                val root = spec as? JsonObject ?: throw PackageRefused(Refusal.BAD_JSON, "workflow_specifications entry")
                workflow(root, mergeEnvironments(environmentSpecs(root), envObjects), resolveImages(imageRefs(root), byPath))
            }
        } else {
            throw PackageRefused(Refusal.NO_ROOT, "no root workflow entry")
        }

        // Unused means no workflow resolved to that staged copy (compared by identity): every staged
        // handle is either some workflow's image or listed here, so the caller can discard each one.
        // A same-content copy of a used image is listed too; discarding a staged handle never touches
        // a committed blob, and each stage() call returns an independent handle.
        val used = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<StagedBlob, Boolean>())
        workflows.forEach { used.addAll(it.images.values) }
        val unused = read.entries.filterIsInstance<ZipEntryData.Image>().map { it.staged }.filter { it !in used }
        return ParsedPackage(resolvedKind, workflows, warnings, unused)
    }

    private fun workflow(root: JsonObject, envs: List<JsonObject>, images: Map<String, StagedBlob>): ParsedWorkflow {
        fun str(k: String) = (root[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return ParsedWorkflow(root, keyOf(root), str("local_id") ?: "", str("library_name"), str("description"), envs, images, emptyList())
    }

    /** Null when [bytes] are not valid JSON or nest deeper than [ZipLimits.maxJsonDepth] (checked before parsing). */
    private fun tryParse(bytes: ByteArray, limits: ZipLimits): JsonElement? {
        val text = bytes.toString(Charsets.UTF_8).removePrefix("﻿")
        if (nestingDepth(text) > limits.maxJsonDepth) return null
        return try {
            Json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun parseObject(bytes: ByteArray, limits: ZipLimits): JsonObject =
        tryParse(bytes, limits) as? JsonObject ?: throw PackageRefused(Refusal.BAD_JSON)

    /**
     * The deepest nesting of `[` and `{` outside strings, scanned without recursion. Malformed text
     * gives some number; the parser refuses it afterwards anyway.
     */
    internal fun nestingDepth(text: String): Int {
        var depth = 0
        var max = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '[', '{' -> if (++depth > max) max = depth
                ']', '}' -> if (depth > 0) depth--
            }
        }
        return max
    }

    private fun readBounded(input: InputStream, max: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > max) throw PackageRefused(Refusal.TOO_LARGE, "bare workflow file")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private const val HEAD_BYTES = 64
}
