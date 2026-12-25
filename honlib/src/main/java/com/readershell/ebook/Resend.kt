package com.readershell.ebook

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tries again with growing pauses for as long as [attempt] says something is
 * still waiting. A server that was asleep comes back without the network ever
 * changing, so waiting for a new connection isn't enough.
 */
class Resend(
    private val scope: CoroutineScope,
    private val first: Long = 5_000,
    private val longest: Long = 15 * 60_000,
    private val attempt: () -> Boolean,
) {
    private var running = false
    private var again = false

    @Synchronized fun start() {
        again = true
        if (running) return
        running = true
        scope.launch {
            var pause = first
            do {
                delay(pause)
                pause = (pause * 3).coerceAtMost(longest)
                synchronized(this@Resend) { again = false }
                val waiting = runCatching { attempt() }.getOrDefault(true)
            } while (goOn(waiting))
        }
    }

    // Something may start waiting just as the last attempt finds nothing left.
    @Synchronized private fun goOn(waiting: Boolean): Boolean {
        running = waiting || again
        return running
    }
}
