package com.turbodm.downloader.engine

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Cooperative token-bucket style rate limiter shared across all parallel segments.
 * limitKbps == 0 means unlimited speed.
 */
class SpeedLimiter(@Volatile var limitKbps: Int = 0) {

    private val mutex = Mutex()
    private var nextAvailableNanos: Long = System.nanoTime()

    suspend fun acquire(bytes: Int) {
        val kbps = limitKbps
        if (kbps <= 0 || bytes <= 0) return

        val bytesPerSec = kbps.toDouble() * 1024.0
        val durationNanos = (bytes.toDouble() / bytesPerSec * 1_000_000_000.0).toLong()

        val waitNanos = mutex.withLock {
            val now = System.nanoTime()
            if (nextAvailableNanos < now) {
                nextAvailableNanos = now
            }
            val wait = nextAvailableNanos - now
            nextAvailableNanos += durationNanos
            wait
        }

        if (waitNanos > 1_000_000L) {
            val waitMs = waitNanos / 1_000_000L
            delay(waitMs.coerceAtMost(250L))
        }
    }
}
