package com.trajectorypro.solo.engine.validation

import com.trajectorypro.solo.engine.testkit.SampleWorkflows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Review Focus 1 (final review item 3): every vendored sample `.WFmaster` validates, with its
 * warnings pinned, and its v1 capability verdict pinned. The pins live in the shared
 * [SampleWorkflows] test kit (the device runs the same checks); a new sample must be added there.
 */
class SampleWorkflowsTest {
    @Test
    fun theSampleSetIsTheOnePinnedHere() {
        assertEquals(12, SampleWorkflows.files().size)
        assertEquals(SampleWorkflows.pinnedFiles, SampleWorkflows.files().toSet())
    }

    @Test
    fun everySampleValidatesWithItsPinnedWarnings() {
        for (c in SampleWorkflows.all()) SampleWorkflows.checkValidation(c)
    }

    @Test
    fun everySampleHasItsPinnedCapabilityVerdict() {
        for (c in SampleWorkflows.all()) SampleWorkflows.checkCapability(c)
    }
}
