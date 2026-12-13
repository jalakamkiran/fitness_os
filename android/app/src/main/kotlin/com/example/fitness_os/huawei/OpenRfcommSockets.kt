package com.example.fitness_os.huawei

import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide count of RFCOMM sockets this app has opened.
 * A background pass uses [anyOpen] so it does not open a second socket.
 */
object OpenRfcommSockets {
    private val openCount = AtomicInteger(0)

    fun markOpen() {
        openCount.incrementAndGet()
    }

    fun markClosed() {
        openCount.updateAndGet { current -> if (current > 0) current - 1 else 0 }
    }

    fun anyOpen(): Boolean = openCount.get() > 0

    internal fun resetForTest() {
        openCount.set(0)
    }
}
