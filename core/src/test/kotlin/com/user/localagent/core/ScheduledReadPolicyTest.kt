package com.user.localagent.core

import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class ScheduledReadPolicyTest {
    @Test fun dailyGmailRequiresAnExactFilterAndBoundAccount() {
        val args = buildJsonObject {
            put("title", "News")
            put("prompt", "Collect the market headlines")
            put("datetime", "2035-08-01T07:40:00+09:00")
            put("dailyZone", "Asia/Seoul")
            put("readTool", ScheduledReadPolicy.GMAIL_TOOL)
            put("gmailQuery", "newer_than:1d subject:market")
        }
        val call = ToolCall("schedule", ScheduledReadToolCatalog.CREATE, args)
        ToolRegistry.validate(call)
        assertThrows(IllegalArgumentException::class.java) {
            ToolRegistry.validate(call.copy(arguments=JsonObject(args - "gmailQuery")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolRegistry.validate(call.copy(arguments=JsonObject(args - "dailyZone")))
        }
        val scope = ScheduledReadScope("thread", "branch", null, 0, 0)
        val binding = ScheduledGmailBinding("newer_than:1d subject:market", "a".repeat(64), 1)
        val request = ScheduledReadRequest("News", "Summarize titles", 100, ScheduledReadPolicy.GMAIL_TOOL,
            scope, daily=DailyReadSchedule("07:40", "Asia/Seoul"), gmail=binding)
        assertTrue(request.allows(scope, ScheduledReadPolicy.GMAIL_TOOL, emptySet()))
        assertFalse(request.allows(scope, "read_gmail_message", emptySet()))
        assertNotEquals(request.idFor("run"), request.copy(gmail=binding.copy(generation=2)).idFor("run"))
        assertNotEquals(request.idFor("run"), request.copy(gmail=binding.copy(query="subject:other")).idFor("run"))
    }

    @Test fun gmailOutputUsesOnlyVerifiedHeadlinesAndShowsMissingCoverage() {
        val body = """{"service":"gmail","sourceRevalidated":true,"notRetrieved":2,"hasMore":true,"data":[{"subject":"[Market](https://example.test)","from":"Brief desk","body":"private body"}]}"""
        val result = ToolResult("read", true, body, VerificationState.VERIFIED)
        val brief = checkNotNull(ScheduledReadPolicy.gmailBrief(result))
        assertTrue(brief.contains("\\[Market\\]\\("))
        assertFalse(brief.contains("private body"))
        assertTrue(brief.contains("확인하지 못한 메일 2통"))
        assertTrue(brief.contains("추가 검색 결과 있음"))
        assertNull(ScheduledReadPolicy.gmailBrief(result.copy(verification=VerificationState.UNVERIFIED)))
    }

    private val original = ScheduledReadScope("thread-a", "branch-a", "project-a", 1, 2)
    private val plan = ScheduledReadRequest("Check notes", "Find the owner note", 100, "search_notes", original)

    @Test fun duplicateRegistrationKeepsTheSameIdWithoutCrossingOwnersOrRequests() {
        val id = plan.idFor("registration-one")
        assertEquals(id, plan.copy().idFor("registration-one"))
        assertNotEquals(id, plan.idFor("registration-two"))
        assertNotEquals(id, plan.copy(scope=original.copy(threadId="thread-b")).idFor("registration-one"))
        assertNotEquals(id, plan.copy(atEpochMillis=101).idFor("registration-one"))
    }

    @Test fun onlyTheOriginalLiveScopeAndExplicitLocalReadCanRun() {
        assertTrue(plan.allows(original, plan.tool, emptySet()))
        assertFalse(plan.allows(original.copy(threadId="thread-b"), plan.tool, emptySet()))
        assertFalse(plan.allows(original.copy(branchId="branch-b"), plan.tool, emptySet()))
        assertFalse(plan.allows(original.copy(projectRevision=3), plan.tool, emptySet()))
        assertFalse(plan.allows(null, plan.tool, emptySet()))
        assertFalse(plan.allows(original, plan.tool, setOf(plan.tool)))
        assertFalse(plan.allows(original, "read_webpage", emptySet()))
        assertFalse(plan.allows(original, "save_note", emptySet()))
        assertFalse(plan.copy(tool="save_note").allows(original,"save_note",emptySet()))
    }

    @Test fun aDueOccurrenceCanBeAdmittedOnceAndNeverAfterCancellation() {
        assertEquals(ScheduledReadAdmission.WAIT, plan.admission("scheduled", 99, original, emptySet()))
        assertEquals(ScheduledReadAdmission.READY, plan.admission("scheduled", 100, original, emptySet()))
        assertEquals(ScheduledReadAdmission.REVOKED, plan.admission("scheduled", 101, original, setOf(plan.tool)))
        for (state in listOf("queued", "running", "completed", "interrupted", "cancelled")) {
            assertEquals(ScheduledReadAdmission.CLOSED, plan.admission(state, 101, original, emptySet()))
        }
    }

    @Test fun approvedClockReceiptChangesIdentityAndCannotGrantOtherReads() {
        val normalClock = plan.copy(tool = ScheduledReadPolicy.CLOCK_TOOL)
        val approved = normalClock.copy(clockReceiptOnly = true)
        assertNotEquals(normalClock.idFor("registration-one"), approved.idFor("registration-one"))
        assertEquals(approved.idFor("registration-one"), approved.copy().idFor("registration-one"))
        val json = kotlinx.serialization.json.Json
        val legacy = json.decodeFromString<ScheduledReadRequest>(json.encodeToString(normalClock))
        assertFalse(legacy.clockReceiptOnly)
        assertEquals(normalClock.idFor("registration-one"), legacy.idFor("registration-one"))
        assertEquals(ScheduledReadAdmission.REVOKED,
            approved.admission("scheduled", 100, original, setOf(ScheduledReadPolicy.CLOCK_TOOL)))
        assertThrows(IllegalArgumentException::class.java) { plan.copy(clockReceiptOnly = true) }
    }

    @Test fun approvalMarkerMustBeBooleanAndAppliesOnlyToTheDeviceClock() {
        fun schedule(readTool: String, receipt: kotlinx.serialization.json.JsonPrimitive) =
            ToolCall("registration", ScheduledReadToolCatalog.CREATE, buildJsonObject {
                put("title", "Clock")
                put("prompt", "Read the device clock at execution")
                put("datetime", "2027-01-01T09:00:00+09:00")
                put("readTool", readTool)
                put(ScheduledReadToolCatalog.CLOCK_RECEIPT_ONLY, receipt)
            })
        assertTrue(ScheduledReadToolCatalog.clockReceiptOnly(
            ToolRegistry.validate(schedule(ScheduledReadPolicy.CLOCK_TOOL, JsonPrimitive(true)))))
        assertThrows(IllegalArgumentException::class.java) {
            ToolRegistry.validate(schedule("list_reminders", JsonPrimitive(true)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ToolRegistry.validate(schedule(ScheduledReadPolicy.CLOCK_TOOL, JsonPrimitive("true")))
        }
    }

    @Test fun dailyClockSurvivesDelayAndTheFallClockOverlap() {
        val daily = DailyReadSchedule("01:30", "America/New_York")
        val firstOccurrence = Instant.parse("2026-11-01T05:30:00Z")
        val sameWallTimeAgain = Instant.parse("2026-11-01T06:30:00Z")
        val nextDay = Instant.parse("2026-11-02T06:30:00Z")
        assertEquals(firstOccurrence.toEpochMilli(), daily.nextAfter(firstOccurrence.minusSeconds(1).toEpochMilli()))
        assertEquals(nextDay.toEpochMilli(), daily.nextAfter(firstOccurrence.toEpochMilli()))
        assertEquals(nextDay.toEpochMilli(), daily.nextAfter(sameWallTimeAgain.toEpochMilli()))
        assertEquals(Instant.parse("2026-11-05T06:30:00Z").toEpochMilli(),
            daily.nextAfter(Instant.parse("2026-11-04T23:20:00Z").toEpochMilli()))
    }

    @Test fun catchupUsesTodayInTheApprovedZoneWithoutInventingAnEarlierMorning() {
        val daily = DailyReadSchedule("07:40", "Asia/Seoul")
        val morning = Instant.parse("2035-07-21T22:40:00Z").toEpochMilli()
        assertEquals(morning, daily.timeOnCurrentDate(morning - 5 * 60_000))
        assertEquals(morning, daily.timeOnCurrentDate(morning + 5 * 60_000))
        val overlap = DailyReadSchedule("01:30", "America/New_York")
        val laterRepeatedTime = Instant.parse("2026-11-01T06:30:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(),
            overlap.timeOnCurrentDate(laterRepeatedTime))
    }

    @Test fun dailyReadKeepsLegacyIdentityAndRejectsMismatchedFirstOffset() {
        fun call(first: String, zone: String) = ToolCall("daily", ScheduledReadToolCatalog.CREATE, buildJsonObject {
            put("title", "Clock")
            put("prompt", "Read the device clock each day")
            put("datetime", first)
            put("readTool", ScheduledReadPolicy.CLOCK_TOOL)
            put(ScheduledReadToolCatalog.DAILY_ZONE, zone)
        })
        val approved = ToolRegistry.validate(call("2026-12-05T07:40:00+09:00", "Asia/Seoul"))
        val daily = checkNotNull(ScheduledReadToolCatalog.dailySchedule(approved))
        assertEquals("07:40", daily.time)
        assertNotEquals(plan.idFor("owner"), plan.copy(daily = daily).idFor("owner"))
        assertThrows(IllegalArgumentException::class.java) {
            ToolRegistry.validate(call("2026-12-05T07:40:00+08:00", "Asia/Seoul"))
        }
        val series = plan.copy(daily = daily).idFor("owner")
        assertEquals(ScheduledReadPolicy.occurrenceId(series, 100), ScheduledReadPolicy.occurrenceId(series, 100))
        assertNotEquals(ScheduledReadPolicy.occurrenceId(series, 100), ScheduledReadPolicy.occurrenceId(series, 101))
    }

    @Test fun pendingReservationsArePrivateAndOnlyUseBoundedPagination() {
        val name = ScheduledReadToolCatalog.LIST
        fun call(limit: Int, offset: Int) = ToolCall("listing", name, buildJsonObject {
            put("limit", limit)
            put("offset", offset)
        })
        val page = ToolRegistry.validate(call(20, 40))
        assertEquals(20, ScheduledReadToolCatalog.listLimit(page))
        assertEquals(40, ScheduledReadToolCatalog.listOffset(page))
        assertThrows(IllegalArgumentException::class.java) { ToolRegistry.validate(call(21, 0)) }
        assertThrows(IllegalArgumentException::class.java) { ToolRegistry.validate(call(1, -1)) }
        assertThrows(IllegalArgumentException::class.java) { ToolRegistry.validate(call(1, Int.MAX_VALUE)) }
        assertTrue(ToolReadPolicy.isReadOnly(name))
        assertTrue(ConversationPrivacy.needsPrivateSource(setOf(name)))
        assertFalse(AgentWorkModePolicy.allows(AgentWorkMode.RESEARCH, name))
        assertFalse(name in ScheduledReadPolicy.localReads)
    }

    @Test fun cancellationDistinguishesWaitingRunningAndFinishedWork() {
        assertEquals(ScheduledReadCancellation.CANCEL_BEFORE_START, ScheduledReadPolicy.cancellation("scheduled"))
        assertEquals(ScheduledReadCancellation.CANCEL_BEFORE_START, ScheduledReadPolicy.cancellation("queued"))
        assertEquals(ScheduledReadCancellation.REQUEST_STOP, ScheduledReadPolicy.cancellation("running"))
        assertEquals(ScheduledReadCancellation.CLOSED, ScheduledReadPolicy.cancellation("cancelled"))
        assertEquals(ScheduledReadCancellation.CLOSED, ScheduledReadPolicy.cancellation("completed"))
    }
}
