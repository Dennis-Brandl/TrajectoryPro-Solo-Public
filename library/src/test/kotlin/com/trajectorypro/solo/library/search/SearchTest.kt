package com.trajectorypro.solo.library.search

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SearchTest {
    @Test fun accentsFold() = assertTrue(matches("creme brulee", listOf("Crème Brûlée")))
    @Test fun caseFolds() = assertTrue(matches("PIZZA", listOf("pizza")))
    @Test fun allTermsNeeded() {
        assertTrue(matches("pizza dinner", listOf("Pizza night", "Dinner")))
        assertFalse(matches("pizza dinner", listOf("Pizza night")))
    }
    @Test fun categoryNameMatches() = assertTrue(matches("bakery", listOf("Bread", "Lib", "Bakery Items")))
    @Test fun blankQueryMatchesAll() {
        assertTrue(matches("", listOf("x")))
        assertTrue(matches("   ", emptyList()))
    }
    /** Documented: no expansion, so 'ß' stays 'ß' and does not match "ss". */
    @Test fun sharpSIsNotExpanded() {
        assertEquals("ß", fold("ß"))
        assertTrue(matches("ß", listOf("Straße")))
        assertFalse(matches("ss", listOf("Straße")))
    }
}
