package dev.mirutime.app.features.downloads.data

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes book downloads. Waiting workers hold no wake lock or foreground
 * notification, and cancelling a waiter simply removes it from the queue.
 */
class DownloadGate {
    private val mutex = Mutex()

    suspend fun <T> withBookTurn(block: suspend () -> T): T = mutex.withLock { block() }
}
