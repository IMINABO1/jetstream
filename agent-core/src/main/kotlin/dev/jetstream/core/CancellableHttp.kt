package dev.jetstream.core

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** A cancelled agent request must close its socket, even while the provider is silent. */
internal suspend fun <T> cancellableHttp(http: OkHttpClient, request: Request, read: (Response) -> T): T = coroutineScope {
    val call = http.newCall(request)
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { call.cancel() }
    }
    try {
        val result = runInterruptible(Dispatchers.IO) { call.execute().use(read) }
        currentCoroutineContext().ensureActive()
        result
    } finally { cancellation.cancel() }
}
