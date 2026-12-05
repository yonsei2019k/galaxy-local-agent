package com.user.localagent

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.user.localagent.compute.PcTransport
import com.user.localagent.compute.PcRemoteTestSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runs through the installed device's existing TLS pairing, using only public fixture routes. */
@RunWith(AndroidJUnit4::class)
class PublishedRailPairedDeviceTest {
    @Test fun hostOwnerEnabledMailboxWithoutOpeningTheChat() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("publishedRailRemoteHostApproved") == "true")
        val context = instrumentation.targetContext
        val expectedVersion = checkNotNull(args.getString("publishedRailExpectedVersion")?.toLongOrNull())
        assertEquals(expectedVersion, context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
        assertTrue("The owner-controlled remote inbox must already be enabled", PcRemoteTestSettings.get(context).enabled())
        val runs = (context.applicationContext as LocalAgentApplication).container.runs
        assertTrue("The test requires an idle assistant", !runs.busy.value && runs.queued.value.isEmpty())
        instrumentation.sendStatus(2, Bundle().apply { putString("rail_remote_host", "ready") })
        delay(180_000)
    }

    @Test fun pairedWorkerReadsOfficialRailRowsWithoutClaimingAvailability() = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("publishedRailPairedApproved") == "true")
        val transport = PcTransport(instrumentation.targetContext)
        val connection = checkNotNull(transport.available(allowDiscovery = false))
        val health = transport.json(connection, "/v1/health", timeout = 5_000)
        assertEquals(JsonPrimitive(true), health["publishedRailSearch"])
        for ((from, to) in listOf("서울" to "창원중앙", "창원중앙" to "서울")) {
            val result = transport.json(connection, "/v1/public-search/published-rail", "POST", buildJsonObject {
                put("query", "$from-$to")
                put("startDate", "2026-12-12")
                put("startTime", "12:00")
            }, timeout = 16_000)
            assertEquals(JsonPrimitive(true), result["success"])
            assertEquals(JsonPrimitive("2026-12-12"), result["requestedDate"])
            assertEquals(JsonPrimitive("published_rail"), result["source"])
            for (key in listOf("dateSpecificOperationVerified", "availabilityVerified", "liveFareVerified", "purchaseExecuted")) {
                assertEquals(key, JsonPrimitive(false), result[key])
            }
            val rows = result.getValue("items").jsonArray
            assertTrue(rows.size in 1..5)
            for (item in rows) {
                val row = item.jsonObject
                assertEquals(JsonPrimitive(from), row["departureStation"])
                assertEquals(JsonPrimitive(to), row["arrivalStation"])
                assertTrue(row.getValue("departureTime").jsonPrimitive.content >= "12:00")
            }
        }
    }
}
