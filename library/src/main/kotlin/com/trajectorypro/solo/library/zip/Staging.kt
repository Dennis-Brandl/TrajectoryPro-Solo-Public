package com.trajectorypro.solo.library.zip

import java.io.InputStream

/** Why a package was refused. Each maps to one plain message in the UI. */
enum class Refusal { V2_PACKAGE, NOT_A_PACKAGE, UNSAFE_PATH, TOO_LARGE, DAMAGED, NO_ROOT, BAD_JSON }

/** Thrown when a whole package is refused; nothing from it is imported. */
class PackageRefused(val reason: Refusal, val detail: String? = null) :
    Exception(if (detail == null) reason.name else "${reason.name}: $detail")

/** An image entry staged outside the ZIP; [handle] is opaque to `:library` (for example a temp File). */
data class StagedBlob(val sha256: String, val size: Long, val handle: Any)

/** Copies [input] somewhere durable while hashing it. Throws [PackageRefused] (TOO_LARGE) past [maxBytes]. */
fun interface Staging {
    fun stage(input: InputStream, maxBytes: Long): StagedBlob
}
