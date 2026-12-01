package com.trajectorypro.solo.library.pkg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class IdentityTest {
    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject

    @Test fun defaultsApply() {
        assertEquals(EntryKey("o1", "1.0.0", "Draft"), keyOf(obj("""{"oid":"o1"}""")))
    }

    @Test fun runKeyDefaultsToApprovedLikeTheEngine() {
        assertEquals(EntryKey("o1", "1.0.0", "Approved"), runKeyOf(obj("""{"oid":"o1"}""")))
        assertEquals(EntryKey("o1", "2.0.0", "In Test"), runKeyOf(obj("""{"oid":"o1","version":"2.0.0","state":"In Test"}""")))
    }

    @Test fun stateSpacesAreRemoved() {
        assertEquals(EntryKey("o1", "2.1.0", "InTest"), keyOf(obj("""{"oid":"o1","version":"2.1.0","state":"In Test"}""")))
        assertEquals("InReview", keyOf(obj("""{"oid":"o","state":"In Review"}""")).state)
    }

    @Test fun reorderedKeysGiveTheSameHash() {
        val a = obj("""{"a":1,"b":{"x":[1,{"q":1,"p":2}],"y":"s"},"c":null}""")
        val b = obj("""{"c":null,"b":{"y":"s","x":[1,{"p":2,"q":1}]},"a":1}""")
        assertEquals(canonicalJson(a), canonicalJson(b))
        assertEquals("""{"a":1,"b":{"x":[1,{"p":2,"q":1}],"y":"s"},"c":null}""", canonicalJson(a))
        assertEquals(contentHash(a), contentHash(b))
        assertEquals(64, contentHash(a).length)
    }

    @Test fun oneChangedValueGivesADifferentHash() {
        assertNotEquals(contentHash(obj("""{"a":1,"b":"x"}""")), contentHash(obj("""{"a":1,"b":"y"}""")))
    }

    @Test fun arrayOrderMatters() {
        assertNotEquals(contentHash(obj("""{"a":[1,2]}""")), contentHash(obj("""{"a":[2,1]}""")))
    }

    @Test fun stringsAreEscaped() {
        assertEquals("""{"k\"":"a\nb"}""", canonicalJson(obj("""{"k\"":"a\nb"}""")))
    }
}
