package com.originpods.integration

import com.originpods.protocol.huawei.HuaweiFreebudsSppCodec
import com.originpods.protocol.oppo.OppoWireCodec

open class HuaweiEarbudAdapter : StandardEarbudAdapter() {
    override val id: String = ID
    override val displayName: String = "华为 FreeBuds / FreeClip 系列"
    override val resolution: AdapterResolution = AdapterResolution.FAMILY_MATCH
    override val privateProtocolRequired: Boolean = true
    override val transportReadiness: TransportReadiness = TransportReadiness.PROTOCOL_HANDSHAKE
    override val controlApps: List<ControlAppSpec> = listOf(
        ControlAppCatalog.huaweiSmartAudio,
        ControlAppCatalog.huaweiAiLife,
    )
    override val supportsEqualizer: Boolean = true
    override val supportedToggleCodes: Set<Int> = setOf(
        OppoWireCodec.FEATURE_IN_EAR,
        OppoWireCodec.FEATURE_GAME_MODE,
        OppoWireCodec.FEATURE_DUAL_CONN,
    )
    override val supportedNoiseModes: Set<NoiseMode> = setOf(
        NoiseMode.ANC,
        NoiseMode.ANC_ADAPTIVE,
        NoiseMode.ANC_DEEP,
        NoiseMode.ANC_MEDIUM,
        NoiseMode.ANC_LIGHT,
        NoiseMode.OFF,
        NoiseMode.TRANSPARENCY,
    )
    override val transports: List<EarbudTransportSpec> = listOf(
        RfcommEndpointSpec.ServiceUuid(
            uuid = SPP_UUID,
            id = "huawei-spp",
        ),
        RfcommEndpointSpec.Channel(
            number = 1,
            secure = true,
            id = "huawei-ch1",
        ),
        RfcommEndpointSpec.Channel(
            number = 16,
            secure = true,
            id = "huawei-ch16",
        ),
    )

    override fun matches(identity: EarbudIdentity): Boolean {
        if (!super.matches(identity)) return false
        val name = normalizeDeviceName(identity.deviceName.orEmpty())
        return name.contains("freebuds") ||
            name.contains("freelace") ||
            name.contains("freeclip") ||
            name.contains("huaweifree") ||
            name.contains("honorearbudss2") ||
            name.contains("荣耀earbudss2")
    }

    override fun createProtocolSession(): ProtocolSession = HuaweiFreebudsProtocolSession()

    companion object {
        const val ID = "huawei-freebuds"
        const val SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"
    }
}

class HuaweiCh16EarbudAdapter : HuaweiEarbudAdapter() {
    override val id: String = ID
    override val displayName: String = "华为 / 荣耀 FreeBuds (Ch16)"
    override val resolution: AdapterResolution = AdapterResolution.EXACT_MATCH
    override val transports: List<EarbudTransportSpec> = listOf(
        RfcommEndpointSpec.Channel(
            number = 16,
            secure = true,
            id = "huawei-ch16",
        ),
        RfcommEndpointSpec.ServiceUuid(
            uuid = SPP_UUID,
            id = "huawei-spp",
        ),
        RfcommEndpointSpec.Channel(
            number = 1,
            secure = true,
            id = "huawei-ch1",
        ),
    )

    override fun matches(identity: EarbudIdentity): Boolean {
        if (identity.nativeSystemEarbud || !identity.standardHeadset) return false
        val name = normalizeDeviceName(identity.deviceName.orEmpty())
        return name.contains("freebuds4i") ||
            name.contains("freebuds5i") ||
            name.contains("honorearbuds2") ||
            name.contains("荣耀earbuds2") ||
            (name.contains("freebudsse") && !name.contains("freebudsse2") && !name.contains("freebudsse4")) ||
            (name.contains("freelacepro") && !name.contains("freelacepro2"))
    }

    companion object {
        const val ID = "huawei-freebuds-ch16"
    }
}

private class HuaweiFreebudsProtocolSession : ProtocolSession {
    private val decoder = HuaweiFreebudsSppCodec.Decoder()
    private val toggles = mutableMapOf<Int, Boolean>()
    private var handshakePublished = false

    override fun initialReadCommands(): List<ByteArray> = listOf(
        HuaweiFreebudsSppCodec.queryBattery,
        HuaweiFreebudsSppCodec.queryNoiseState,
        HuaweiFreebudsSppCodec.queryDeviceInfo,
        HuaweiFreebudsSppCodec.queryAutoPause,
        HuaweiFreebudsSppCodec.queryLowLatency,
        HuaweiFreebudsSppCodec.queryDualConnect,
        HuaweiFreebudsSppCodec.queryEq,
    )

    override fun encode(request: ControlRequest): List<ByteArray> = when (request) {
        ControlRequest.Refresh -> listOf(
            HuaweiFreebudsSppCodec.queryBattery,
            HuaweiFreebudsSppCodec.queryNoiseState,
            HuaweiFreebudsSppCodec.queryAutoPause,
            HuaweiFreebudsSppCodec.queryLowLatency,
            HuaweiFreebudsSppCodec.queryDualConnect,
            HuaweiFreebudsSppCodec.queryEq,
        )
        is ControlRequest.SetNoiseMode -> listOf(
            when (request.mode) {
                NoiseMode.ANC -> HuaweiFreebudsSppCodec.noiseModeCommand(HuaweiFreebudsSppCodec.NoiseMode.ANC)
                NoiseMode.ANC_ADAPTIVE -> HuaweiFreebudsSppCodec.noiseLevelCommand(HuaweiFreebudsSppCodec.NoiseMode.ANC, 3)
                NoiseMode.ANC_DEEP -> HuaweiFreebudsSppCodec.noiseLevelCommand(HuaweiFreebudsSppCodec.NoiseMode.ANC, 2)
                NoiseMode.ANC_MEDIUM -> HuaweiFreebudsSppCodec.noiseLevelCommand(HuaweiFreebudsSppCodec.NoiseMode.ANC, 0)
                NoiseMode.ANC_LIGHT -> HuaweiFreebudsSppCodec.noiseLevelCommand(HuaweiFreebudsSppCodec.NoiseMode.ANC, 1)
                NoiseMode.TRANSPARENCY -> HuaweiFreebudsSppCodec.noiseModeCommand(HuaweiFreebudsSppCodec.NoiseMode.TRANSPARENCY)
                NoiseMode.OFF, NoiseMode.WIND -> HuaweiFreebudsSppCodec.noiseModeCommand(HuaweiFreebudsSppCodec.NoiseMode.OFF)
            },
        )
        is ControlRequest.SetFeatureToggle -> when (request.featureCode) {
            OppoWireCodec.FEATURE_IN_EAR -> listOf(HuaweiFreebudsSppCodec.setAutoPauseCommand(request.enabled))
            OppoWireCodec.FEATURE_GAME_MODE -> listOf(HuaweiFreebudsSppCodec.setLowLatencyCommand(request.enabled))
            OppoWireCodec.FEATURE_DUAL_CONN -> listOf(HuaweiFreebudsSppCodec.setDualConnectCommand(request.enabled))
            else -> emptyList()
        }
        is ControlRequest.SetEqPreset -> {
            val wirePreset = when (request.presetId) {
                0 -> 1
                1 -> 2
                2 -> 3
                3 -> 9
                else -> request.presetId
            }
            listOf(HuaweiFreebudsSppCodec.setEqPresetCommand(wirePreset))
        }
        is ControlRequest.SetFindBuds -> emptyList()
    }

    override fun readback(request: ControlRequest): List<ByteArray> = when (request) {
        is ControlRequest.SetNoiseMode -> listOf(HuaweiFreebudsSppCodec.queryNoiseState)
        is ControlRequest.SetFeatureToggle -> when (request.featureCode) {
            OppoWireCodec.FEATURE_IN_EAR -> listOf(HuaweiFreebudsSppCodec.queryAutoPause)
            OppoWireCodec.FEATURE_GAME_MODE -> listOf(HuaweiFreebudsSppCodec.queryLowLatency)
            OppoWireCodec.FEATURE_DUAL_CONN -> listOf(HuaweiFreebudsSppCodec.queryDualConnect)
            else -> emptyList()
        }
        is ControlRequest.SetEqPreset -> listOf(HuaweiFreebudsSppCodec.queryEq)
        else -> emptyList()
    }

    override fun followUpCommands(event: ProtocolEvent): List<ByteArray> =
        if (event is ProtocolEvent.UnknownFrame && event.vendor == 0x2B && event.command == 0x03) {
            listOf(HuaweiFreebudsSppCodec.queryNoiseState)
        } else {
            emptyList()
        }

    override fun offer(bytes: ByteArray): List<ProtocolEvent> = buildList {
        for (raw in decoder.offer(bytes)) {
            HuaweiFreebudsSppCodec.parseBatteryFrame(raw)?.let { b ->
                if (!handshakePublished) {
                    handshakePublished = true
                    add(ProtocolEvent.HandshakeAccepted)
                }
                add(ProtocolEvent.CapabilitiesIdentified(battery = true, noiseModes = HuaweiEarbudAdapter().supportedNoiseModes))
                add(
                    ProtocolEvent.FeatureStateChanged(
                        BatteryFeatureState(
                            EarbudBattery(
                                left = BatteryReading(b.leftPercent, b.isCharging),
                                right = BatteryReading(b.rightPercent, b.isCharging),
                                case = BatteryReading(b.casePercent, b.isCharging),
                                overall = BatteryReading(b.globalPercent, b.isCharging),
                            ),
                        ),
                    ),
                )
            }
            HuaweiFreebudsSppCodec.parseNoiseState(raw)?.let { n ->
                if (!handshakePublished) {
                    handshakePublished = true
                    add(ProtocolEvent.HandshakeAccepted)
                }
                val domainMode = when (n.mode) {
                    HuaweiFreebudsSppCodec.NoiseMode.OFF -> NoiseMode.OFF
                    HuaweiFreebudsSppCodec.NoiseMode.TRANSPARENCY -> NoiseMode.TRANSPARENCY
                    HuaweiFreebudsSppCodec.NoiseMode.ANC -> when (n.level) {
                        3 -> NoiseMode.ANC_ADAPTIVE
                        2 -> NoiseMode.ANC_DEEP
                        1 -> NoiseMode.ANC_LIGHT
                        0 -> NoiseMode.ANC_MEDIUM
                        else -> NoiseMode.ANC
                    }
                }
                add(ProtocolEvent.FeatureStateChanged(NoiseModeFeatureState(domainMode)))
            }
            if (HuaweiFreebudsSppCodec.isNoiseChangeNotify(raw)) {
                add(ProtocolEvent.UnknownFrame(version = 0, vendor = 0x2B, command = 0x03, payloadSize = 1))
            }
            HuaweiFreebudsSppCodec.parseSoftwareVersion(raw)?.let { ver ->
                add(ProtocolEvent.FeatureStateChanged(FirmwareFeatureState(ver)))
            }
            HuaweiFreebudsSppCodec.parseAutoPause(raw)?.let { enabled ->
                toggles[OppoWireCodec.FEATURE_IN_EAR] = enabled
                add(ProtocolEvent.FeatureStateChanged(OppoTogglesFeatureState(toggles.toMap())))
            }
            HuaweiFreebudsSppCodec.parseLowLatency(raw)?.let { enabled ->
                toggles[OppoWireCodec.FEATURE_GAME_MODE] = enabled
                add(ProtocolEvent.FeatureStateChanged(OppoTogglesFeatureState(toggles.toMap())))
            }
            HuaweiFreebudsSppCodec.parseDualConnect(raw)?.let { enabled ->
                toggles[OppoWireCodec.FEATURE_DUAL_CONN] = enabled
                add(ProtocolEvent.FeatureStateChanged(OppoTogglesFeatureState(toggles.toMap())))
            }
            HuaweiFreebudsSppCodec.parseEqPreset(raw)?.let { preset ->
                add(ProtocolEvent.FeatureStateChanged(EqPresetFeatureState(preset)))
            }
        }
    }

    override fun reset() {
        decoder.reset()
        toggles.clear()
        handshakePublished = false
    }
}
