package org.iz.navigation.integration

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException

internal data class OverpassHeaderWindow(val millis: Long)
internal class OverpassHeadersTimedOut : SocketTimeoutException("Overpass yanıt başlıkları zamanında gelmedi.")

/** Releases the caller at the header deadline even when the system DNS resolver is still returning. */
internal class OverpassTransport(private val calls: Call.Factory) {
    suspend fun execute(request: Request, remainingMillis: Long, read: (Response) -> String): String = coroutineScope {
        val call = calls.newCall(request)
        call.timeout().timeout(remainingMillis, TimeUnit.MILLISECONDS)
        val window = request.tag(OverpassHeaderWindow::class.java)?.millis?.takeIf { it < remainingMillis }
        // Cancellation must also close an already delivered body while it is being consumed.
        val cancellation = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            val response = suspendCancellableCoroutine<Response> { continuation ->
                val claimed = AtomicBoolean()
                val timer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    delay(window ?: remainingMillis)
                    if (claimed.compareAndSet(false, true)) {
                        call.cancel()
                        continuation.resumeWithException(if (window != null) OverpassHeadersTimedOut() else SocketTimeoutException())
                    }
                }
                continuation.invokeOnCancellation {
                    claimed.set(true)
                    timer.cancel()
                    call.cancel()
                }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        if (claimed.compareAndSet(false, true)) {
                            timer.cancel()
                            continuation.resume(response) { _, unused, _ -> unused.close() }
                        } else response.close()
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        if (claimed.compareAndSet(false, true)) {
                            timer.cancel()
                            continuation.resumeWithException(if (window != null && e is SocketTimeoutException)
                                OverpassHeadersTimedOut() else e)
                        }
                    }
                })
            }
            response.use {
                ensureActive()
                read(it)
            }
        } finally {
            cancellation.cancel()
        }
    }
}
