package com.trajectorypro.solo.engine.store

import com.trajectorypro.solo.engine.core.EngineState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** In-memory-specific behaviour; the store-shape cases shared with Room live in [com.trajectorypro.solo.engine.testkit.StoreContract]. */
class InMemoryEngineStoreTest {
    private fun inst(id: String, status: String = "queued", props: JsonObject = JsonObject(emptyMap())) = InstanceRow(
        id = id, runtimeLabel = "RW-$id", masterOid = "m", masterName = "M", masterVersion = "1", masterState = "released",
        status = status, triggeredBy = "manual", specJson = JsonObject(emptyMap()), startingParams = null,
        propertyStore = props, engineState = JsonObject(emptyMap()),
        queuedAt = 1, startedAt = null, endedAt = null, updatedAt = 1, scheduleItemRunId = null, scheduleLabel = null,
    )

    @Test fun insertThenReadInSameTx() {
        val s = InMemoryEngineStore()
        s.transaction {
            insertInstance(inst("i1"))
            assertNotNull(instance("i1"))
            assertEquals(listOf("i1"), instancesByStatus(setOf("queued")).map { it.id })
        }
        assertNotNull(s.transaction { instance("i1") })
    }

    @Test fun readSeesOnlyCommittedStateAndRefusesWrites() {
        val s = InMemoryEngineStore()
        s.transaction { insertInstance(inst("i1")) }
        val seenInside = s.transaction {
            updateInstance(instance("i1")!!.copy(status = "running"))
            // Same thread, inside the transaction: its own working state.
            s.read { instance("i1")!!.status }
        }
        assertEquals("running", seenInside)
        assertEquals("running", s.read { instance("i1")!!.status })
        assertThrows(UnsupportedOperationException::class.java) { s.read { updateInstance(instance("i1")!!) } }
        // Another thread during an open transaction sees the last commit, without waiting.
        val other = java.util.concurrent.atomic.AtomicReference<String>()
        s.transaction {
            updateInstance(instance("i1")!!.copy(status = "paused"))
            val t = Thread { other.set(s.read { instance("i1")!!.status }) }
            t.start(); t.join(5_000)
        }
        assertEquals("running", other.get())
        assertEquals("paused", s.read { instance("i1")!!.status })
    }

    @Test fun childCreationIsExactlyOncePerCreatingStepActivation() {
        val s = InMemoryEngineStore()
        s.transaction { insertInstance(inst("c1").copy(createdByStepInstanceId = "row-1", createdByStepStartedAt = 100)) }
        val dup = assertThrows(DuplicateChildCreationException::class.java) {
            s.transaction {
                insertInstance(inst("other"))
                insertInstance(inst("c2").copy(createdByStepInstanceId = "row-1", createdByStepStartedAt = 100))
            }
        }
        assertEquals("row-1", dup.createdByStepInstanceId)
        assertNull(s.transaction { instance("other") }) // the whole transaction rolled back
        // A later activation of the same step (new started_at), another step, or no creator at all is fine.
        s.transaction {
            insertInstance(inst("c3").copy(createdByStepInstanceId = "row-1", createdByStepStartedAt = 200))
            insertInstance(inst("c4").copy(createdByStepInstanceId = "row-2", createdByStepStartedAt = 100))
            insertInstance(inst("c5"))
            insertInstance(inst("c6"))
        }
        assertEquals(5, s.transaction { instancesByStatus(setOf("queued")) }.size)
    }

    @Test fun engineStateRoundTrip() {
        val st = EngineState.fromJson(Json.parseToJsonElement("""{"userActionCounter":3,"startAttempts":2,"orderCounters":{"bb":1,"a":2},"operatorCleanup":{"kind":"stop"}}"""))
        assertEquals(3, st.userActionCounter)
        val j = st.toJson()
        assertNull(j["startAttempts"])
        assertEquals(JsonPrimitive(3), j["userActionCounter"])
        assertEquals(emptyList<Any>(), (j["operatorCleanup"] as JsonObject)["pendingAborts"].let { (it as kotlinx.serialization.json.JsonArray).toList() })
        assertEquals(EngineState(), EngineState.fromJson(null))
        assertEquals(EngineState(), EngineState.fromJson(Json.parseToJsonElement("""{"waitAll":null,"operatorCleanup":false}""")))
    }
}
