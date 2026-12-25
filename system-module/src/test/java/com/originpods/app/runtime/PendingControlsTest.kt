package com.originpods.app.runtime

import com.originpods.integration.ControlRequest
import com.originpods.integration.NoiseMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingControlsTest {
    private var now = 0L
    private val controls = PendingControls({ now }, timeoutMillis = 500, capacity = 2)

    @Test
    fun commandsAcceptedDuringReconnectDrainInOrder() {
        val anc = ControlRequest.SetNoiseMode(NoiseMode.ANC)
        val off = ControlRequest.SetNoiseMode(NoiseMode.OFF)
        assertEquals(ControlDispatch.QUEUED, controls.offer(anc) {})
        assertEquals(ControlDispatch.QUEUED, controls.offer(off) {})
        assertEquals(listOf(anc, off), controls.drain().map { it.request })
        assertNull(controls.nextDeadline)
    }

    @Test
    fun expiredCommandReportsFailureAndIsNeverDrained() {
        val completed = mutableListOf<Boolean>()
        controls.offer(ControlRequest.Refresh, completed::add)
        now = 500
        assertTrue(controls.drain().isEmpty())
        assertEquals(listOf(false), completed)
    }

    @Test
    fun disconnectClearsPendingCommandsAndReleasesCapacity() {
        val completed = mutableListOf<Boolean>()
        repeat(2) { controls.offer(ControlRequest.Refresh, completed::add) }
        assertEquals(ControlDispatch.BUSY, controls.offer(ControlRequest.Refresh) {})
        controls.clear()
        assertEquals(listOf(false, false), completed)
        assertEquals(ControlDispatch.QUEUED, controls.offer(ControlRequest.Refresh) {})
    }

    @Test
    fun findCommandMustBeRetriedOnAnActiveTransport() {
        assertEquals(ControlDispatch.NOT_READY, controls.offer(ControlRequest.SetFindBuds(true)) {})
        assertEquals(ControlDispatch.NOT_READY, controls.offer(ControlRequest.SetFindBuds(false)) {})
        assertTrue(controls.drain().isEmpty())
    }
}
