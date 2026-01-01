// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.modulekit

import app.cloudbridge.android.core.network.HubHttpException
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ProtocolException

/** The shared module routes against a local mock hub (plain HTTP; TLS pinning is covered in :core:network). */
class ModuleHttpTest {
    private lateinit var server: MockWebServer
    private lateinit var client: ModuleBaseClient

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        val http = ModuleHttp(server.url("/"), OkHttpClient())
        client = ModuleBaseClient("calendar") { http }
    }

    @After
    fun tearDown() = server.shutdown()

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun decodesStateFromTheContract() = runTest {
        server.enqueue(json(200, """{"module":"calendar","enabled":true,"connector":{"online":true,"available":true,
            "authorized":true,"reason":null},"last_sync_at":"2026-11-27T10:00:00Z","counts":{"events":412,"calendars":3},
            "window":{"start":"2026-08-29T00:00:00Z","end":"2027-11-27T00:00:00Z"},"future_field":1}"""))
        val st = client.state()
        assertTrue(st.enabled)
        assertTrue(st.connector.available)
        assertEquals(412L, st.counts["events"])
        assertEquals("2027-11-27T00:00:00Z", st.window?.end)
        val req = server.takeRequest()
        assertEquals("/api/v1/m/calendar/state", req.path)
        assertEquals("GET", req.method)
        assertTrue(req.getHeader("Cache-Control")!!.contains("no-store"))
    }

    @Test
    fun stateWhileDisabledStillDecodes() = runTest {
        server.enqueue(json(200, """{"module":"calendar","enabled":false,"connector":{"online":false,"available":false,
            "authorized":false,"reason":null},"last_sync_at":null,"counts":{},"window":null}"""))
        val st = client.state()
        assertFalse(st.enabled)
        assertEquals(ModuleGate.DisabledOnHub, ModuleGates.from(st, null))
    }

    @Test
    fun refreshOutcomes() = runTest {
        server.enqueue(json(202, """{"task_id":"t1","state":"pending"}"""))
        assertEquals(RefreshOutcome.Started, client.refresh())
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/v1/m/calendar/refresh", req.path)

        server.enqueue(json(409, """{"error":{"code":"module_disabled","message":"calendar is disabled on this hub"}}"""))
        assertEquals(RefreshOutcome.DisabledOnHub, client.refresh())

        server.enqueue(json(503, """{"error":{"code":"connector_offline","message":"connector offline"}}"""))
        assertEquals(RefreshOutcome.ConnectorUnavailable, client.refresh())

        server.enqueue(json(500, """{"error":{"code":"internal","message":"boom"}}"""))
        assertEquals(RefreshOutcome.Failed("boom"), client.refresh())
    }

    @Test
    fun errorsCarryTheHubCode() = runTest {
        server.enqueue(json(409, """{"error":{"code":"module_disabled","message":"off"}}"""))
        try {
            client.state()
            fail("expected an error")
        } catch (e: HubHttpException) {
            assertEquals(409, e.status)
            assertTrue(ModuleErrors.isModuleDisabled(e))
        }
    }

    @Test
    fun rejectsUnsafePathSegments() {
        val http = ModuleHttp(server.url("/"), OkHttpClient())
        for (bad in listOf("../state", "a/b", "", "x".repeat(65), "id with space")) {
            try {
                http.url("contacts", "contacts", bad)
                fail("accepted $bad")
            } catch (_: ProtocolException) {
            }
        }
        assertEquals("/api/v1/m/contacts/contacts/0123456789abcdef0123456789abcdef",
            http.url("contacts", "contacts", "0123456789abcdef0123456789abcdef").encodedPath)
        assertEquals("from=2026-11-01T00%3A00%3A00Z",
            http.url("calendar", "events", query = mapOf("from" to "2026-11-01T00:00:00Z", "skip" to null)).encodedQuery)
    }

    @Test
    fun notPairedFailsWithoutNetwork() = runTest {
        val unpaired = ModuleBaseClient("calendar") { null }
        try {
            unpaired.state()
            fail("expected NotPairedYet")
        } catch (_: NotPairedYet) {
        }
        assertEquals(0, server.requestCount)
    }
}
