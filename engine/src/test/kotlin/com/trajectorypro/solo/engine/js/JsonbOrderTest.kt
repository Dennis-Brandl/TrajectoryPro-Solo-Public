package com.trajectorypro.solo.engine.js

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class JsonbOrderTest {
    @Test fun reorderByLengthThenBytes() {
        val o = Json.parseToJsonElement("""{"bb":1,"a":2,"10":3,"2":4}""") as JsonObject
        assertEquals(listOf("2", "a", "10", "bb"), JsonbOrder.reorder(o).keys.toList())
    }

    @Test fun reorderIsBytewiseUtf8AndNested() {
        // "é" is 2 bytes (length 2) so it sorts with "ab" by bytes: 'a' (0x61) < 0xC3
        val o = Json.parseToJsonElement("""{"é":1,"ab":{"z":1,"y":2},"c":0}""") as JsonObject
        val r = JsonbOrder.reorder(o)
        assertEquals(listOf("c", "ab", "é"), r.keys.toList())
        assertEquals(listOf("y", "z"), (r["ab"] as JsonObject).keys.toList())
    }

    @Test fun enumerationOrder() {
        assertEquals(listOf("2", "10", "a", "bb"), JsonbOrder.enumerationOrder(listOf("a", "10", "2", "bb")))
        assertEquals(listOf("0", "b", "01"), JsonbOrder.enumerationOrder(listOf("b", "01", "0")))
    }
}
