package com.trajectorypro.solo.resources

import com.trajectorypro.solo.engine.core.ResourceVerbException
import com.trajectorypro.solo.run.RegistryVerb
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A refused untracked release reads in the screen's words, not the engine's. */
class VerbFailureTextTest {
    private val untracked = RegistryVerb.ReleaseUntracked("env:Slots", 2, null)

    @Test
    fun aRefusedUntrackedReleaseSaysNothingIsLeftToRelease() {
        val e = ResourceVerbException("NOTHING_TO_RELEASE", "\"env:Slots\" has only 0 unaccounted unit(s); … use release-holder")
        assertEquals("Nothing to release on “Slots”: it changed since the screen was shown", verbFailureText(untracked, "Slots", e))
    }

    @Test
    fun otherFailuresKeepTheirMessageOrTheVerbWord() {
        assertEquals("boom", verbFailureText(untracked, "Slots", ResourceVerbException("OTHER", "boom")))
        assertEquals("Release failed", verbFailureText(untracked, "Slots", RuntimeException()))
        val reset = RegistryVerb.Reset("env:Slots")
        assertEquals("Reset failed", verbFailureText(reset, "Slots", ResourceVerbException("NOTHING_TO_RELEASE", "")))
    }
}
