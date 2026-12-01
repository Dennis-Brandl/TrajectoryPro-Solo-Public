package com.trajectorypro.solo.library.versions

import com.trajectorypro.solo.library.pkg.EntryKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DefaultVersionTest {
    private fun v(id: Long, version: String, state: String, at: Long = 0) =
        VersionInfo(id, EntryKey("o", version, state), at)

    @Test fun effectiveBeatsHigherDraft() {
        val e = v(1, "1.0", "Effective")
        assertEquals(e, defaultVersion(listOf(v(2, "2.0", "Draft"), e)))
    }

    @Test fun approvedBeatsInTest() {
        val a = v(1, "1.0", "Approved")
        assertEquals(a, defaultVersion(listOf(v(2, "9.0", "InTest"), a)))
    }

    @Test fun fullStateOrder() {
        val states = listOf("Draft", "InTest", "InReview", "Approved", "Effective")
        val vs = states.mapIndexed { i, s -> v(i.toLong(), "1.0", s) }
        assertEquals("Effective", defaultVersion(vs.shuffled())!!.key.state)
        assertEquals("InReview", defaultVersion(vs.filter { it.key.state in setOf("Draft", "InTest", "InReview") })!!.key.state)
    }

    @Test fun twoDraftsHigherVersionWins() {
        val hi = v(1, "1.10", "Draft")
        assertEquals(hi, defaultVersion(listOf(v(2, "1.9", "Draft"), hi)))
    }

    @Test fun equalVersionLaterImportWins() {
        val late = v(1, "1.0", "Draft", at = 200)
        assertEquals(late, defaultVersion(listOf(v(2, "1.0", "Draft", at = 100), late)))
    }

    @Test fun onlySupersededAndObsoleteGivesHighestOfThose() {
        val o = v(2, "2.0", "Obsolete")
        assertEquals(o, defaultVersion(listOf(v(1, "1.0", "Superseded"), o)))
    }

    @Test fun anyLiveStateBeatsRetiredOnes() {
        val d = v(1, "0.1", "Draft")
        assertEquals(d, defaultVersion(listOf(v(2, "9.0", "Superseded"), d, v(3, "9.0", "Obsolete"))))
    }

    /** Unknown states rank below Draft but above Superseded/Obsolete. */
    @Test fun unknownStateRanksBelowDraftAboveRetired() {
        val unknown = v(1, "1.0", "Weird")
        val draft = v(2, "0.1", "Draft")
        val sup = v(3, "9.0", "Superseded")
        assertEquals(draft, defaultVersion(listOf(unknown, draft, sup)))
        assertEquals(unknown, defaultVersion(listOf(unknown, sup)))
    }

    @Test fun emptyIsNull() = assertNull(defaultVersion(emptyList()))
}
