package com.originpods.protocol.sennheiser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SennheiserGaiaWireCodecTest {
    @Test
    fun encodesAndReassemblesSplitFramesWithNoiseResync() {
        val frame = SennheiserGaiaWireCodec.encode(
            vendorId = SennheiserGaiaWireCodec.VENDOR_SENNHEISER,
            commandId = 0x0703,
            payload = byteArrayOf(78),
        )
        val noisy = byteArrayOf(0x00, 0xFF.toByte(), 0x11) + frame
        val reader = SennheiserGaiaFrameReader()
        val first = reader.offer(noisy.copyOfRange(0, 6))
        assertEquals(0, first.size)
        val second = reader.offer(noisy.copyOfRange(6, noisy.size))
        assertEquals(1, second.size)
        assertEquals(SennheiserGaiaWireCodec.VENDOR_SENNHEISER, second[0].vendorId)
        assertEquals(SennheiserGaiaWireCodec.FrameType.RESPONSE, second[0].type)
        assertEquals(0x0603, second[0].baseCommandId)
        assertEquals(78, SennheiserGaiaWireCodec.parseBatteryPercent(second[0].payload))
    }

    @Test
    fun parsesBatteryToggleCombinedNoiseAndModelId() {
        assertEquals(100, SennheiserGaiaWireCodec.parseBatteryPercent(byteArrayOf(100)))
        assertNull(SennheiserGaiaWireCodec.parseBatteryPercent(byteArrayOf(101)))

        assertEquals(true, SennheiserGaiaWireCodec.parseToggle(byteArrayOf(1)))
        assertEquals(false, SennheiserGaiaWireCodec.parseToggle(byteArrayOf(0)))
        assertNull(SennheiserGaiaWireCodec.parseToggle(byteArrayOf(2)))

        val entries = SennheiserGaiaWireCodec.parseCombinedNoiseMode(
            byteArrayOf(1, 2, 2, 0, 3, 1),
        )
        assertEquals(3, entries?.size)
        assertEquals(2, entries?.firstOrNull { it.mode == SennheiserGaiaWireCodec.NOISE_MODE_ANTI_WIND }?.state)
        assertNull(SennheiserGaiaWireCodec.parseCombinedNoiseMode(byteArrayOf(1, 2)))

        assertEquals(
            "M4AEBT",
            SennheiserGaiaWireCodec.parseModelId("M4AEBT\u0000".toByteArray(Charsets.US_ASCII)),
        )
    }
}
