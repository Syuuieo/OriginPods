package com.originpods.integration

import com.originpods.protocol.huawei.HuaweiFreebudsSppCodec
import com.originpods.protocol.oppo.OppoWireCodec
import com.originpods.protocol.sennheiser.SennheiserGaiaWireCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiBrandRegistryTest {
    @Test
    fun resolvesAllUpstreamBrands() {
        val cases = listOf(
            "HUAWEI FreeBuds Pro 3" to HuaweiEarbudAdapter.ID,
            "HUAWEI FreeBuds 7" to HuaweiEarbudAdapter.ID,
            "HUAWEI FreeBuds 5i" to HuaweiCh16EarbudAdapter.ID,
            "HUAWEI FreeBuds Pro 5" to HuaweiEarbudAdapter.ID,
            "HUAWEI FreeClip 2" to HuaweiEarbudAdapter.ID,
            "HUAWEI FreeBuds SE" to HuaweiCh16EarbudAdapter.ID,
            "HUAWEI FreeBuds SE 4 ANC" to HuaweiEarbudAdapter.ID,
            "HONOR Earbuds 2 Lite" to HuaweiCh16EarbudAdapter.ID,
            "HONOR Earbuds S2" to HuaweiEarbudAdapter.ID,
            "HONOR Earbuds X5s Pro" to HonorEarbudAdapter.ID,
            "WF-1000XM5" to SonyEarbudAdapter.ID,
            "Galaxy Buds2 Pro" to SamsungEarbudAdapter.ID,
            "Bose QuietComfort Earbuds" to BoseEarbudAdapter.ID,
            "EDIFIER NeoBuds Pro 2" to EdifierEarbudAdapter.ID,
            "MOONDROP Robin" to MoondropEarbudAdapter.ID,
            "MOONDROP MIRAGE" to MoondropMirageAdapter.ID,
            "MOONDROP PILL" to MoondropPillAdapter.ID,
            "ZZZ-ANGELS-OWS" to MoondropZzzAngelsAdapter.ID,
            "NiceHCK Origin" to NiceHckYuanDaoOrigAdapter.ID,
            "StarRing Ultra" to StarRingUltraAdapter.ID,
            "QCY MeloBuds ANC" to QcyEarbudAdapter.ID,
            "Earfree i5" to RoseEarbudAdapter.ID,
            "EAH-AZ80" to TechnicsEarbudAdapter.ID,
            "MOMENTUM 4 Wireless" to SennheiserMomentum4Adapter.ID,
            "ACCENTUM Wireless" to SennheiserAccentumAdapter.ID,
            "ACCENTUM True Wireless" to SennheiserAccentumTwsAdapter.ID,
            "Redmi Buds 5 Pro" to XiaomiEarbudAdapter.ID,
        )
        for ((name, expectedId) in cases) {
            val adapter = EarbudAdapterRegistry.resolve(
                EarbudIdentity(address = "11:22:33:44:55:66", deviceName = name),
            )
            assertNotNull("Expected adapter for $name", adapter)
            assertEquals("Wrong adapter for $name", expectedId, adapter?.id)
            val session = adapter?.createProtocolSession()
            assertNotNull("Expected protocol session for $name", session)
            assertTrue("Expected initial commands for $name", session!!.initialReadCommands().isNotEmpty())
        }
    }

    @Test
    fun everyThirdPartyCatalogModelResolvesToExpectedAdapter() {
        for (model in MultiBrandModelCatalog.models) {
            val resolved = EarbudAdapterRegistry.resolve(
                EarbudIdentity(address = "11:22:33:44:55:66", deviceName = model.name),
            )
            assertEquals("Mismatch for ${model.name}", model.adapterId, resolved?.id)
        }
    }

    @Test
    fun huaweiSessionHandlesOnDeviceAncSyncAndExtendedControls() {
        val session = HuaweiEarbudAdapter().createProtocolSession()
        val notifyBytes = HuaweiFreebudsSppCodec.packet(
            HuaweiFreebudsSppCodec.CMD_NOISE_CHANGE_NOTIFY,
            listOf(1 to byteArrayOf(1)),
        )
        val events = session.offer(notifyBytes)
        assertTrue(events.any { it is ProtocolEvent.UnknownFrame && it.vendor == 0x2B && it.command == 0x03 })
        val followUps = events.flatMap { session.followUpCommands(it) }
        assertEquals(1, followUps.size)
        assertEquals(HuaweiFreebudsSppCodec.CMD_NOISE_STATE, HuaweiFreebudsSppCodec.parseFrame(followUps.first())?.command)

        assertTrue(session.encode(ControlRequest.SetFeatureToggle(OppoWireCodec.FEATURE_GAME_MODE, true)).isNotEmpty())
        assertTrue(session.encode(ControlRequest.SetFeatureToggle(OppoWireCodec.FEATURE_IN_EAR, true)).isNotEmpty())
        assertTrue(session.encode(ControlRequest.SetFeatureToggle(OppoWireCodec.FEATURE_DUAL_CONN, true)).isNotEmpty())
        assertTrue(session.encode(ControlRequest.SetEqPreset(1)).isNotEmpty())
    }

    @Test
    fun sennheiserSkipsBleNamesAndProjectsMomentum4State() {
        val bleResolved = EarbudAdapterRegistry.resolve(
            EarbudIdentity(address = "11:22:33:44:55:66", deviceName = "LE_MOMENTUM 4"),
        )
        assertNotEquals(SennheiserMomentum4Adapter.ID, bleResolved?.id)

        val session = SennheiserMomentum4Adapter().createProtocolSession()
        val apiResp = SennheiserGaiaWireCodec.encode(
            vendorId = SennheiserGaiaWireCodec.VENDOR_QUALCOMM,
            commandId = 0x0100,
            payload = byteArrayOf(3, 0),
        )
        val hsEvents = session.offer(apiResp)
        assertTrue(hsEvents.contains(ProtocolEvent.HandshakeAccepted))
        assertTrue(session.followUpCommands(ProtocolEvent.HandshakeAccepted).isNotEmpty())

        val batResp = SennheiserGaiaWireCodec.encode(
            vendorId = SennheiserGaiaWireCodec.VENDOR_SENNHEISER,
            commandId = 0x0703,
            payload = byteArrayOf(82),
        )
        val batState = session.offer(batResp)
            .filterIsInstance<ProtocolEvent.FeatureStateChanged>()
            .mapNotNull { it.state as? BatteryFeatureState }
            .single()
        assertEquals(82, batState.battery.overall.percent)

        session.offer(SennheiserGaiaWireCodec.encode(SennheiserGaiaWireCodec.VENDOR_SENNHEISER, 0x1B05, byteArrayOf(1)))
        session.offer(SennheiserGaiaWireCodec.encode(SennheiserGaiaWireCodec.VENDOR_SENNHEISER, 0x1905, byteArrayOf(0)))
        val windMode = session.offer(
            SennheiserGaiaWireCodec.encode(
                SennheiserGaiaWireCodec.VENDOR_SENNHEISER,
                0x1B01,
                byteArrayOf(1, 2, 2, 0, 3, 1),
            ),
        )
            .filterIsInstance<ProtocolEvent.FeatureStateChanged>()
            .mapNotNull { it.state as? NoiseModeFeatureState }
            .single()
        assertEquals(NoiseMode.WIND, windMode.mode)
    }
}
