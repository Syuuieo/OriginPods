package com.originpods.app.runtime

import java.io.Closeable

internal class TransportSocket<T : Closeable> {
    private val lock = Any()
    private var socket: T? = null

    @Volatile
    var stopped: Boolean = false
        private set

    fun register(candidate: T): Boolean {
        val registered = synchronized(lock) {
            if (stopped) {
                false
            } else {
                check(socket == null)
                socket = candidate
                true
            }
        }
        if (!registered) runCatching { candidate.close() }
        return registered
    }

    fun close(expected: T? = null) {
        val closing = synchronized(lock) {
            if (expected != null && socket !== expected) return
            socket.also { socket = null }
        }
        runCatching { closing?.close() }
    }

    fun stop() {
        synchronized(lock) { stopped = true }
        close()
    }
}
