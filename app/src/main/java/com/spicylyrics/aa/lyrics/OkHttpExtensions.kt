package com.spicylyrics.aa.lyrics

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import java.io.IOException

/**
 * Truly cancellable OkHttp suspend extension:
 * Uses asynchronous Call.enqueue() inside suspendCancellableCoroutine and wires
 * invokeOnCancellation { call.cancel() } so aborting a racing lyrics provider or skipping
 * a song immediately terminates the underlying HTTP/TLS socket instead of leaking background traffic.
 */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation {
        try {
            cancel()
        } catch (_: Throwable) {
        }
    }

    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            if (!cont.isActive) {
                response.close()
                return
            }
            cont.resume(response) { _, res, _ ->
                res.close()
            }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) {
                cont.resumeWith(Result.failure(e))
            }
        }
    })
}
