package com.originpods.protocol.huawei

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HuaweiFreebudsSppCodecTest {
    @Test
    fun parsesBatteryAndNoiseFramesWithCrc() {
        val batteryFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_BATTERY_READ,
            listOf(
                1 to byteArrayOf(85),
                2 to byteArrayOf(80, 90, 65),
                3 to byteArrayOf(0x01),
            ),
        )
        val battery = HuaweiFreebudsSppCodec.parseBatteryFrame(batteryFrame)
        assertNotNull(battery)
        assertEquals(85, battery!!.globalPercent)
        assertEquals(80, battery.leftPercent)
        assertEquals(90, battery.rightPercent)
        assertEquals(65, battery.casePercent)
        assertTrue(battery.isCharging)

        val noiseFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_NOISE_STATE,
            listOf(1 to byteArrayOf(3, 1)),
        )
        val noise = HuaweiFreebudsSppCodec.parseNoiseState(noiseFrame)
        assertNotNull(noise)
        assertEquals(HuaweiFreebudsSppCodec.NoiseMode.ANC, noise!!.mode)
        assertEquals(3, noise.level)

        val writeBytes = HuaweiFreebudsSppCodec.noiseLevelCommand(HuaweiFreebudsSppCodec.NoiseMode.ANC, 2)
        val parsedWrite = HuaweiFreebudsSppCodec.parseFrame(writeBytes)
        assertNotNull(parsedWrite)
        assertEquals(HuaweiFreebudsSppCodec.CMD_NOISE_WRITE, parsedWrite!!.command)
        assertEquals(0x01, parsedWrite.params[1]!![0].toInt() and 0xFF)
        assertEquals(0x02, parsedWrite.params[1]!![1].toInt() and 0xFF)
    }

    @Test
    fun parsesOpenFreebudsExtendedCommands() {
        val notifyFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_NOISE_CHANGE_NOTIFY,
            listOf(1 to byteArrayOf(2)),
        )
        assertTrue(HuaweiFreebudsSppCodec.isNoiseChangeNotify(notifyFrame))
        assertFalse(HuaweiFreebudsSppCodec.isNoiseChangeNotify(HuaweiFreebudsSppCodec.queryBattery))

        val infoFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_DEVICE_INFO,
            listOf(7 to "1.0.0.186".toByteArray(Charsets.UTF_8)),
        )
        assertEquals("1.0.0.186", HuaweiFreebudsSppCodec.parseSoftwareVersion(infoFrame))

        val autoPauseFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_AUTO_PAUSE_READ,
            listOf(1 to byteArrayOf(1)),
        )
        assertEquals(true, HuaweiFreebudsSppCodec.parseAutoPause(autoPauseFrame))

        val lowLatencyFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_LOW_LATENCY,
            listOf(2 to byteArrayOf(1)),
        )
        assertEquals(true, HuaweiFreebudsSppCodec.parseLowLatency(lowLatencyFrame))

        val dualConnectFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_DUAL_CONNECT_READ,
            listOf(1 to byteArrayOf(0)),
        )
        assertEquals(false, HuaweiFreebudsSppCodec.parseDualConnect(dualConnectFrame))

        val eqFrame = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_EQ_READ,
            listOf(2 to byteArrayOf(5)),
        )
        assertEquals(5, HuaweiFreebudsSppCodec.parseEqPreset(eqFrame))
    }
}
