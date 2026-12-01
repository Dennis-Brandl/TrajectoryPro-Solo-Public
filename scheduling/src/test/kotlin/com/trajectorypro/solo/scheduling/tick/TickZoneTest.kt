package com.trajectorypro.solo.scheduling.tick

import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.ENABLED_AT
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.HOURLY
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.ONCE
import com.trajectorypro.solo.scheduling.tick.TickFixture.Companion.wf
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** S2 / R6: the phone's zone changes (travel). Review focus 1. */
internal class TickZoneTest {
    private val s = TickFixture().apply { phoneZone = BERLIN }
    private val tick = ScheduleTick(s.ctx)

    private fun utc(text: String) = Instant.parse(text).toEpochMilli()

    @Test
    fun aDailySevenOClockStaysSevenOClockAfterAZoneChange() {
        val id = s.enable(DAILY_0700, ONE)
        assertEquals(utc("2026-11-09T06:00:00Z"), s.rowOf(id).nextFireAt) // 07:00 Berlin

        s.phoneZone = NEW_YORK
        val r = tick.run(ENABLED_AT + HOUR)

        assertEquals(1, r.zoneChanges)
        val row = s.rowOf(id)
        assertEquals(utc("2026-11-09T12:00:00Z"), row.nextFireAt) // 07:00 New York
        assertEquals("America/New_York", row.timeZone)
        val event = s.events(id).single { it.action == "time_zone_changed" }
        assertEquals("system", event.actorKind)
        assertEquals(JsonObject(mapOf("from" to JsonPrimitive("Europe/Berlin"), "to" to JsonPrimitive("America/New_York"))), event.detail)

        // Seen once: the next tick has nothing to change.
        assertEquals(0, tick.run(ENABLED_AT + 2 * HOUR).zoneChanges)
        assertEquals(1, s.events(id).count { it.action == "time_zone_changed" })
    }

    @Test
    fun aDayAlreadyFiredInTheOldZoneDoesNotFireAgainInTheNewOne() {
        val id = s.enable(DAILY_0700, ONE)
        assertEquals(1, tick.run(utc("2026-11-09T06:00:00Z")).fired) // 07:00 Berlin, occurrence 9

        // Flown west: it is 05:00 in New York, and 07:00 there on the 9th would be occurrence 9 again.
        s.phoneZone = NEW_YORK
        assertEquals(1, tick.run(utc("2026-11-09T10:00:00Z")).zoneChanges)
        assertEquals(utc("2026-11-10T12:00:00Z"), s.rowOf(id).nextFireAt)

        assertEquals(0, tick.run(utc("2026-11-09T12:00:00Z")).fired)
        assertEquals(listOf(9), s.occurrences(id).map { it.number })
    }

    @Test
    fun aDueSlotFiresInTheOldZoneBeforeTheZoneMoves() {
        val id = s.enable(DAILY_0700, ONE)
        s.phoneZone = NEW_YORK

        // The app opens five minutes after 07:00 Berlin, already in New York: the slot that was due fires.
        val r = tick.run(utc("2026-11-09T06:05:00Z"))

        assertEquals(1, r.fired)
        assertEquals(1, r.zoneChanges)
        assertEquals(listOf(utc("2026-11-09T06:00:00Z")), s.occurrences(id).map { it.scheduledAt })
        assertEquals("America/New_York", s.rowOf(id).timeZone)
        assertEquals(utc("2026-11-10T12:00:00Z"), s.rowOf(id).nextFireAt)
    }

    @Test
    fun aDueSlotBeyondToleranceIsMissedAndTheRuntimeStillMovesInTheSameTick() {
        val id = s.enable(DAILY_0700, ONE)
        s.phoneZone = NEW_YORK

        // Off for the whole flight; it boots at 09:00 Berlin (03:00 New York): 07:00 Berlin is two hours late.
        val now = utc("2026-11-09T08:00:00Z")
        val r = tick.run(now)

        assertEquals(0, r.fired)
        assertEquals(1, r.zoneChanges)
        val row = s.rowOf(id)
        assertEquals(utc("2026-11-09T06:00:00Z"), row.missedFrom)
        assertEquals("America/New_York", row.timeZone)
        // The next slot is 07:00 New York, not 07:00 Berlin (01:00 New York) tomorrow.
        assertEquals(utc("2026-11-09T12:00:00Z"), row.nextFireAt)
        assertEquals(utc("2026-11-09T12:00:00Z"), tick.nextWakeAt(now))
        assertEquals(0, s.occurrences(id).size)
    }

    @Test
    fun aSlotSkippedByFlyingEastIsRecordedOnTheZoneEvent() {
        s.phoneZone = NEW_YORK
        val id = s.enable(DAILY_0700, ONE)
        assertEquals(utc("2026-11-09T12:00:00Z"), s.rowOf(id).nextFireAt) // 07:00 New York on the 9th

        // Landed: 07:30 Berlin is 01:30 New York, and Berlin's 07:00 on the 9th has passed.
        s.phoneZone = BERLIN
        assertEquals(1, tick.run(utc("2026-11-09T06:30:00Z")).zoneChanges)

        val row = s.rowOf(id)
        assertEquals(utc("2026-11-10T06:00:00Z"), row.nextFireAt)
        assertEquals(null, row.missedFrom)
        val event = s.events(id).single { it.action == "time_zone_changed" }
        assertEquals(
            JsonObject(mapOf(
                "from" to JsonPrimitive("America/New_York"), "to" to JsonPrimitive("Europe/Berlin"),
                "skipped" to JsonPrimitive(1),
                "skippedFrom" to JsonPrimitive("2026-11-09T12:00:00.000Z"), "skippedTo" to JsonPrimitive("2026-11-09T12:00:00.000Z"),
            )),
            event.detail,
        )
        assertEquals(0, s.occurrences(id).size)
    }

    @Test
    fun anIntervalAndAOnceKeepTheirEnableZone() {
        val hourly = s.enable(HOURLY, ONE)
        val once = s.enable(ONCE, ONE)
        val before = listOf(s.rowOf(hourly), s.rowOf(once))

        s.phoneZone = NEW_YORK
        assertEquals(0, tick.run(ENABLED_AT + HOUR).zoneChanges)

        assertEquals(before, listOf(s.rowOf(hourly), s.rowOf(once)))
        assertEquals("Europe/Berlin", s.rowOf(hourly).timeZone)
    }

    @Test
    fun aPausedRuntimeIsMovedOnlyOnceItIsActive() {
        val id = s.enable(DAILY_0700, ONE)
        s.setRuntime(id) { it.copy(status = "paused") }
        s.phoneZone = NEW_YORK

        assertEquals(0, tick.run(ENABLED_AT + HOUR).zoneChanges)
        assertEquals("Europe/Berlin", s.rowOf(id).timeZone)

        s.setRuntime(id) { it.copy(status = "active") }
        assertEquals(1, tick.run(ENABLED_AT + 2 * HOUR).zoneChanges)
        assertEquals(utc("2026-11-09T12:00:00Z"), s.rowOf(id).nextFireAt)
    }

    companion object {
        const val HOUR = 3_600_000L
        val BERLIN: ZoneId = ZoneId.of("Europe/Berlin")
        val NEW_YORK: ZoneId = ZoneId.of("America/New_York")
        const val DAILY_0700 = """{"type":"daily","every":1,"times":["07:00"],"range":{"startDate":"2026-11-01","noEnd":true}}"""
        val ONE = """[{"workflow":${wf("Blend Batch")}}]"""
    }
}
