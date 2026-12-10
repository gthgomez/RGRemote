package com.rgremote.app.network

import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Close the owned transport on cancellation and wait for the IO worker to exit. */
internal suspend fun <T : Any> socketOperation(
    timeoutMillis: Long,
    close: () -> Unit,
    block: suspend () -> T,
): T = withTimeoutOrNull(timeoutMillis) {
    coroutineScope {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { runCatching(close) }
            launch(Dispatchers.IO) {
                try {
                    continuation.resume(block())
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        }
    }
} ?: throw SocketTimeoutException("The TV connection timed out")
