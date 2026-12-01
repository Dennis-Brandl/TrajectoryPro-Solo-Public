package com.trajectorypro.solo.engine.js

import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class JsValuesTest {
    private fun n(d: Double) = JsValues.numberToString(d)
    private fun s(json: String) = JsValues.stringOf(Json.parseToJsonElement(json))

    @Test fun numberToStringExact() {
        assertEquals("0.30000000000000004", n(0.1 + 0.2))
        assertEquals("1e+21", n(1e21))
        assertEquals("1e-7", n(1e-7))
        assertEquals("0", n(-0.0))
        assertEquals("5", n(5.0))
        assertEquals("123456789012345680000", n(123456789012345680000.0))
        assertEquals("NaN", n(Double.NaN))
        assertEquals("Infinity", n(Double.POSITIVE_INFINITY))
        assertEquals("-Infinity", n(Double.NEGATIVE_INFINITY))
        assertEquals("0.000001", n(1e-6))
        assertEquals("-1.5", n(-1.5))
        assertEquals("1.2345e+25", n(1.2345e25))
        assertEquals("5e-324", n(java.lang.Double.MIN_VALUE))
        assertEquals("1.7976931348623157e+308", n(Double.MAX_VALUE))
        assertEquals("9007199254740991", n(9007199254740991.0))
        assertEquals("2e-7", n(2e-7))
    }

    @Test fun stringOfValues() {
        assertEquals("x", s("\"x\""))
        assertEquals("true", s("true"))
        assertEquals("null", s("null"))
        assertEquals("null", JsValues.stringOf(JsonNull))
        assertEquals("null", JsValues.stringOf(null))
        assertEquals("[object Object]", s("{}"))
        assertEquals("[1,[2,\"a\"]]", s("[1,[2,\"a\"]]"))
        assertEquals("42", s("42"))
        assertEquals("1e+21", s("1e21"))
        val nl = "\\" + "n"
        assertEquals("[1,null,{\"k\":1.5},\"q\\\"" + nl + "\"]", s("[1.0,null,{\"k\":1.5},\"q\\\"" + nl + "\"]"))
        assertEquals("5", JsValues.stringOf(JsonPrimitive(5)))
    }

    @Test fun parseCount() {
        assertEquals(3L, JsValues.parseCount(" 3 "))
        assertNull(JsValues.parseCount("0"))
        assertNull(JsValues.parseCount("9007199254740992"))
        assertEquals(9007199254740991L, JsValues.parseCount("9007199254740991"))
        assertNull(JsValues.parseCount("99999999999999999999999"))
        assertNull(JsValues.parseCount("3.0"))
        assertNull(JsValues.parseCount("-3"))
        assertNull(JsValues.parseCount(""))
        assertNull(JsValues.parseCount(null))
        assertEquals(3L, JsValues.parseCount("\u00a03"))
        assertEquals(7L, JsValues.parseCount("\ufeff\u20287\u3000"))
        assertEquals(12L, JsValues.parseCount("012"))
    }

    @Test fun trimAndCase() {
        assertEquals("a b", JsValues.trim("\u2003a b\n\t"))
        assertEquals("İ".lowercase(Locale.ROOT), JsValues.lowerRoot("İ"))
    }

    @Test fun utf8() {
        assertEquals(9, JsValues.utf8Bytes("ü😀中"))
    }
}
