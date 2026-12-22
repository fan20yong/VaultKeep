package com.vaultkeep.app.state

import java.util.concurrent.atomic.AtomicLong

internal class VaultSessionManager(private val monotonicClock: () -> Long = System::nanoTime) {
    val generation = AtomicLong()
    @Volatile var lastActivityEpochMillis = System.currentTimeMillis()
        private set
    @Volatile private var lastActivityNanos = monotonicClock()

    fun recordActivity() {
        lastActivityNanos = monotonicClock()
        lastActivityEpochMillis = System.currentTimeMillis()
    }

    fun isExpired(limitSeconds: Int): Boolean =
        limitSeconds > 0 && monotonicClock() - lastActivityNanos >= limitSeconds * 1_000_000_000L
}
