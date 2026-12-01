package com.trajectorypro.solo.library.zip

/**
 * Hard limits for one picked file. The JSON caps bound the parse: a JSON tree costs far more heap
 * than its bytes (an 8 MiB array of single digits is millions of elements), so the per-entry cap
 * is well under the total and every JSON entry of one package shares [maxTotalJsonBytes].
 */
data class ZipLimits(
    val maxEntries: Int = 10_000,
    val maxTotalBytes: Long = 200L shl 20,
    /** One JSON entry (root `.WFmaster`, `.WFlib`, each `.WFenvir` under `environments/`) or a bare `.WFmaster` file. */
    val maxJsonEntryBytes: Long = 8L shl 20,
    /** Every JSON entry of one package together, inflated. */
    val maxTotalJsonBytes: Long = 32L shl 20,
    val maxImageEntryBytes: Long = 25L shl 20,
    /** The stored `specJson` of one workflow, UTF-8 bytes. */
    val maxSpecJsonBytes: Long = 768L shl 10,
    /**
     * Deepest nesting of arrays and objects in one JSON document (the outermost container is level 1).
     * Deeper JSON is refused as not valid JSON before it is parsed, because hashing, validation and
     * the image walk recurse over the tree.
     */
    val maxJsonDepth: Int = 256,
)
