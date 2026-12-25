package com.originpods.app.runtime

import java.io.Closeable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportSocketTest {
    private class Socket : Closeable {
        var closeCount = 0

        override fun close() {
            closeCount++
        }
    }

    @Test
    fun stopClosesAnInFlightSocketAndRejectsLateCandidates() {
        val transport = TransportSocket<Socket>()
        val connecting = Socket()
        val late = Socket()

        assertTrue(transport.register(connecting))
        transport.stop()
        assertFalse(transport.register(late))
        transport.stop()

        assertEquals(1, connecting.closeCount)
        assertEquals(1, late.closeCount)
    }

    @Test
    fun timeoutFromPreviousEndpointDoesNotCloseItsReplacement() {
        val transport = TransportSocket<Socket>()
        val first = Socket()
        val replacement = Socket()

        assertTrue(transport.register(first))
        transport.close(expected = first)
        assertTrue(transport.register(replacement))
        transport.close(expected = first)
        assertEquals(0, replacement.closeCount)

        transport.stop()
        assertEquals(1, first.closeCount)
        assertEquals(1, replacement.closeCount)
    }
}
