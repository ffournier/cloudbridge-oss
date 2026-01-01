// SPDX-FileCopyrightText: 2026 CloudBridge contributors
// SPDX-License-Identifier: AGPL-3.0-only

package app.cloudbridge.android.core.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Cancellation must never leak an open response (security review, MEDIUM). The private routes moved to :feature:private. */
class FetchLeakTest {
    private val server = MockWebServer()

    @After
    fun tearDown() = server.shutdown()

    private class ReleaseListener : EventListener() {
        val released = CountDownLatch(1)
        override fun connectionReleased(call: Call, connection: Connection) = released.countDown()
        override fun callFailed(call: Call, ioe: java.io.IOException) = released.countDown()
    }

    /**
     * Cancels the caller after the IO block has produced a result but before it is delivered: the caller's
     * single-thread dispatcher is kept busy while the response arrives, then the job is cancelled.
     */
    @Test
    fun cancelledFetchPreviewClosesTheResponse() {
        server.enqueue(
            MockResponse().setHeadersDelay(300, TimeUnit.MILLISECONDS)
                .setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(ByteArray(256 * 1024))),
        )
        val listener = ReleaseListener()
        val api = HubApiClient(server.url("/"), OkHttpClient.Builder().eventListener(listener).build())
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        var delivered: Any? = null
        try {
            val job: Job = CoroutineScope(dispatcher).launch { delivered = api.fetchPreview("asset1") }
            server.takeRequest(5, TimeUnit.SECONDS) ?: fail("request not sent")
            val gate = CountDownLatch(1)
            executor.execute { gate.await(10, TimeUnit.SECONDS) }
            Thread.sleep(1_000)
            job.cancel()
            gate.countDown()
            runBlocking { job.join() }
            assertTrue(job.isCancelled)
        } finally {
            dispatcher.close()
        }
        assertNull("the result must not be delivered after cancellation", delivered)
        assertTrue("response was leaked (connection never released)", listener.released.await(5, TimeUnit.SECONDS))
    }
}
