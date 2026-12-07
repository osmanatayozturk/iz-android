package org.iz.navigation.integration

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class OverpassTransportTest {
    @Test fun primaryIsCancelledBeforeReturningTheHeaderTimeout() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody("late"))
            val request = Request.Builder().url(server.url("/api/interpreter"))
                .tag(OverpassHeaderWindow::class.java, OverpassHeaderWindow(300)).build()
            val call = OkHttpClient().newCall(request)
            val factory = object : Call.Factory { override fun newCall(request: Request): Call = call }
            val error = runCatching {
                OverpassTransport(factory).execute(request, 4_000) { error("Late body") }
            }.exceptionOrNull()
            assertTrue(error is OverpassHeadersTimedOut)
            assertTrue(call.isCanceled())
        }
    }

    @Test fun timelyHeadersAllowSlowBodyAndBodyTimeoutKeepsItsOwnCause() = runBlocking {
        withContext(Dispatchers.IO) {
            MockWebServer().use { server ->
                val transport = OverpassTransport(OkHttpClient())
                val request = Request.Builder().url(server.url("/api/interpreter"))
                    .tag(OverpassHeaderWindow::class.java, OverpassHeaderWindow(500)).build()
                server.enqueue(MockResponse().setBodyDelay(800, TimeUnit.MILLISECONDS).setBody("complete"))
                assertEquals("complete", transport.execute(request, 4_000) { it.body!!.string() })
                server.enqueue(MockResponse().setBodyDelay(2, TimeUnit.SECONDS).setBody("late"))
                val error = runCatching { transport.execute(request, 1_000) { it.body!!.string() } }.exceptionOrNull()
                assertTrue(error is IOException && error !is OverpassHeadersTimedOut)
                assertEquals(2, server.requestCount)
            }
        }
    }
}
