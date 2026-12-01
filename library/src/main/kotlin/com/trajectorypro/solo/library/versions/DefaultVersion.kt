package com.trajectorypro.solo.library.versions

import com.trajectorypro.solo.library.pkg.EntryKey

/** One stored version of a lineage. */
data class VersionInfo(val id: Long, val key: EntryKey, val importedAt: Long)

/**
 * State rank, higher wins. Effective > Approved > InReview > InTest > Draft; an UNKNOWN state
 * ranks below Draft but above Superseded/Obsolete (so it never hides a live version, yet is
 * still preferred over retired ones). Superseded and Obsolete share the lowest rank.
 */
private fun stateRank(state: String): Int = when (state) {
    "Effective" -> 6
    "Approved" -> 5
    "InReview" -> 4
    "InTest" -> 3
    "Draft" -> 2
    "Superseded", "Obsolete" -> 0
    else -> 1
}

/**
 * L3: the version a lineage shows. Highest state rank, then highest version
 * ([compareVersions]), then latest import. A lineage with only Superseded/Obsolete versions
 * yields the highest of those. Null for an empty list.
 */
fun defaultVersion(versions: List<VersionInfo>): VersionInfo? =
    versions.maxWithOrNull(
        Comparator<VersionInfo> { x, y -> stateRank(x.key.state).compareTo(stateRank(y.key.state)) }
            .thenComparator { x, y -> compareVersions(x.key.version, y.key.version) }
            .thenComparator { x, y -> x.importedAt.compareTo(y.importedAt) },
    )
