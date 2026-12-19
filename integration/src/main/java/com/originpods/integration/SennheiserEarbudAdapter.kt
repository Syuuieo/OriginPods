package com.originpods.integration

import com.originpods.protocol.sennheiser.SennheiserGaiaFrame
import com.originpods.protocol.sennheiser.SennheiserGaiaFrameReader
import com.originpods.protocol.sennheiser.SennheiserGaiaWireCodec

/**
 * Standard Bluetooth fallback for Sennheiser headsets outside a confirmed GAIA V3 model family.
 *
 * Reference: silverpoetry/HyperEars (`integration/.../SennheiserEarbudAdapter.kt`).
 */
open class SennheiserEarbudAdapter : StandardEarbudAdapter() {
    override val id: String = ID
    override val displayName: String = "森海塞尔 Sennheiser 系列"
    override val resolution: AdapterResolution = AdapterResolution.FAMILY_MATCH
    override val controlApps: List<ControlAppSpec> = listOf(ControlAppCatalog.sennheiserSmartControl)

    override fun matches(identity: EarbudIdentity): Boolean =
        identity.isEligibleSennheiserHeadset() && identity.hasSennheiserName()

    companion object {
        const val ID = "sennheiser-family"
    }
}

internal enum class SennheiserNoiseDialect {
    MOMENTUM_4,
    ACCENTUM,
}

internal data class SennheiserAdapterConfig(
    val id: String,
    val displayName: String,
    val nameMarkers: Set<String>,
    val formFactor: HeadsetFormFactor,
    val noiseDialect: SennheiserNoiseDialect,
    val supportsAntiWind: Boolean,
)

open class SennheiserProtocolFamilyAdapter internal constructor(
    private val configuration: SennheiserAdapterConfig,
) : SennheiserEarbudAdapter() {
    final override val id: String = configuration.id
    final override val displayName: String = configuration.displayName
    final override val formFactor: HeadsetFormFactor = configuration.formFactor
    final override val resolution: AdapterResolution = AdapterResolution.EXACT_MATCH
    final override val privateProtocolRequired: Boolean = true
    final override val transportReadiness: TransportReadiness = TransportReadiness.PROTOCOL_HANDSHAKE
    final override val supportedNoiseModes: Set<NoiseMode> = if (configuration.supportsAntiWind) {
        setOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.WIND)
    } else {
        setOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY)
    }
    final override val transports: List<EarbudTransportSpec> = listOf(
        RfcommEndpointSpec.ServiceUuid(
            uuid = SennheiserGaiaWireCodec.GAIA_SERVICE_UUID,
            id = "sennheiser-gaia",
        ),
    )

    final override fun matches(identity: EarbudIdentity): Boolean =
        identity.isEligibleSennheiserHeadset() &&
            identity.normalizedSennheiserName().removePrefix("sennheiser") in configuration.nameMarkers

    final override fun createProtocolSession(): ProtocolSession =
        SennheiserProtocolSession(configuration)
}

class SennheiserMomentum4Adapter : SennheiserProtocolFamilyAdapter(
    SennheiserAdapterConfig(
        id = ID,
        displayName = "Sennheiser MOMENTUM 4 Wireless",
        nameMarkers = setOf("momentum4", "momentum4wireless"),
        formFactor = HeadsetFormFactor.HEADPHONES,
        noiseDialect = SennheiserNoiseDialect.MOMENTUM_4,
        supportsAntiWind = true,
    ),
) {
    companion object {
        const val ID = "sennheiser-momentum-4"
    }
}

class SennheiserAccentumTwsAdapter : SennheiserProtocolFamilyAdapter(
    SennheiserAdapterConfig(
        id = ID,
        displayName = "Sennheiser ACCENTUM True Wireless",
        nameMarkers = setOf("accentumtws", "accentumtruewireless"),
        formFactor = HeadsetFormFactor.TWS,
        noiseDialect = SennheiserNoiseDialect.ACCENTUM,
        supportsAntiWind = false,
    ),
) {
    companion object {
        const val ID = "sennheiser-accentum-tws"
    }
}

class SennheiserAccentumAdapter : SennheiserProtocolFamilyAdapter(
    SennheiserAdapterConfig(
        id = ID,
        displayName = "Sennheiser ACCENTUM Wireless",
        nameMarkers = setOf("accentum", "accentumwireless"),
        formFactor = HeadsetFormFactor.HEADPHONES,
        noiseDialect = SennheiserNoiseDialect.ACCENTUM,
        supportsAntiWind = false,
    ),
) {
    companion object {
        const val ID = "sennheiser-accentum"
    }
}

private class SennheiserProtocolSession(
    private val configuration: SennheiserAdapterConfig,
) : ProtocolSession {
    private val reader = SennheiserGaiaFrameReader()
    private var battery = EarbudBattery()
    private var handshakePublished = false
    private var batteryPublished = false
    private var noisePublished = false
    private var ancEnabled: Boolean? = null
    private var transparencyEnabled: Boolean? = null
    private var antiWindState: Int? = null

    override fun initialReadCommands(): List<ByteArray> = listOf(
        SennheiserGaiaWireCodec.queryQualcommApiVersion,
    )

    override fun followUpCommands(event: ProtocolEvent): List<ByteArray> = when (event) {
        ProtocolEvent.HandshakeAccepted -> telemetryQueries()
        else -> emptyList()
    }

    override fun encode(request: ControlRequest): List<ByteArray> = when (request) {
        ControlRequest.Refresh -> telemetryQueries()
        is ControlRequest.SetNoiseMode -> setFrames(request.mode)
        is ControlRequest.SetFindBuds,
        is ControlRequest.SetFeatureToggle,
        is ControlRequest.SetEqPreset,
        -> emptyList()
    }

    override fun readback(request: ControlRequest): List<ByteArray> = when (request) {
        is ControlRequest.SetNoiseMode -> noiseReadback()
        else -> emptyList()
    }

    override fun offer(bytes: ByteArray): List<ProtocolEvent> = buildList {
        for (frame in reader.offer(bytes)) {
            if (frame.type == SennheiserGaiaWireCodec.FrameType.COMMAND) continue
            if (frame.type == SennheiserGaiaWireCodec.FrameType.ERROR) {
                add(unknownFrame(frame))
                continue
            }

            val events = when {
                frame.vendorId == SennheiserGaiaWireCodec.VENDOR_QUALCOMM &&
                    frame.baseCommandId == COMMAND_CORE_VERSION ->
                    emptyList<ProtocolEvent>().takeIf {
                        frame.payload.size == 2 && frame.payload[0] == 3.toByte()
                    }
                frame.vendorId == SennheiserGaiaWireCodec.VENDOR_SENNHEISER ->
                    vendorEvents(frame)
                else -> null
            }
            if (events == null) {
                add(unknownFrame(frame))
                continue
            }

            addAll(events)
            publishHandshakeIfNeeded()
        }
    }

    override fun reset() {
        reader.reset()
        battery = EarbudBattery()
        handshakePublished = false
        batteryPublished = false
        noisePublished = false
        ancEnabled = null
        transparencyEnabled = null
        antiWindState = null
    }

    private fun vendorEvents(frame: SennheiserGaiaFrame): List<ProtocolEvent>? =
        when (frame.baseCommandId) {
            COMMAND_BATTERY -> batteryEvents(frame)
            COMMAND_COMBINED_NOISE -> combinedNoiseEvents(frame)
            COMMAND_ANC_TOGGLE -> ancToggleEvents(frame)
            COMMAND_TRANSPARENCY_TOGGLE -> transparencyToggleEvents(frame)
            COMMAND_MODEL_ID -> emptyList<ProtocolEvent>().takeIf {
                SennheiserGaiaWireCodec.parseModelId(frame.payload) != null
            }
            else -> null
        }

    private fun batteryEvents(frame: SennheiserGaiaFrame): List<ProtocolEvent>? {
        val percent = SennheiserGaiaWireCodec.parseBatteryPercent(frame.payload) ?: return null
        battery = battery.copy(overall = BatteryReading(percent, charging = false))
        return buildList {
            if (!batteryPublished) {
                batteryPublished = true
                add(ProtocolEvent.CapabilitiesIdentified(battery = true))
            }
            add(ProtocolEvent.FeatureStateChanged(BatteryFeatureState(battery)))
        }
    }

    private fun combinedNoiseEvents(frame: SennheiserGaiaFrame): List<ProtocolEvent>? {
        if (!configuration.supportsAntiWind) return null
        val entries = SennheiserGaiaWireCodec.parseCombinedNoiseMode(frame.payload) ?: return null
        val wind = entries.singleOrNull { it.mode == ANTI_WIND }?.state
            ?.takeIf { it in SennheiserGaiaWireCodec.STATE_OFF..SennheiserGaiaWireCodec.STATE_ANTI_WIND_AUTO }
            ?: return null
        antiWindState = wind
        return projectedNoiseEvents()
    }

    private fun ancToggleEvents(frame: SennheiserGaiaFrame): List<ProtocolEvent>? {
        ancEnabled = SennheiserGaiaWireCodec.parseToggle(frame.payload) ?: return null
        return projectedNoiseEvents()
    }

    private fun transparencyToggleEvents(frame: SennheiserGaiaFrame): List<ProtocolEvent>? {
        transparencyEnabled = SennheiserGaiaWireCodec.parseToggle(frame.payload) ?: return null
        return projectedNoiseEvents()
    }

    private fun projectedNoiseEvents(): List<ProtocolEvent> {
        val anc = ancEnabled ?: return emptyList()
        val transparency = transparencyEnabled ?: return emptyList()
        val mode = when (configuration.noiseDialect) {
            SennheiserNoiseDialect.MOMENTUM_4 -> {
                val wind = antiWindState ?: return emptyList()
                when {
                    !anc -> NoiseMode.OFF
                    transparency -> NoiseMode.TRANSPARENCY
                    wind != SennheiserGaiaWireCodec.STATE_OFF -> NoiseMode.WIND
                    else -> NoiseMode.ANC
                }
            }
            SennheiserNoiseDialect.ACCENTUM -> when {
                transparency -> NoiseMode.TRANSPARENCY
                anc -> NoiseMode.ANC
                else -> NoiseMode.OFF
            }
        }
        return buildList {
            if (!noisePublished) {
                noisePublished = true
                add(ProtocolEvent.CapabilitiesIdentified(battery = false, noiseModes = declaredNoiseModes()))
            }
            add(ProtocolEvent.FeatureStateChanged(NoiseModeFeatureState(mode)))
        }
    }

    private fun declaredNoiseModes(): Set<NoiseMode> = if (configuration.supportsAntiWind) {
        setOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY, NoiseMode.WIND)
    } else {
        setOf(NoiseMode.ANC, NoiseMode.OFF, NoiseMode.TRANSPARENCY)
    }

    private fun setFrames(mode: NoiseMode): List<ByteArray> = when (configuration.noiseDialect) {
        SennheiserNoiseDialect.MOMENTUM_4 -> momentum4ModeFrames(mode)
        SennheiserNoiseDialect.ACCENTUM -> accentumModeFrames(mode)
    }

    private fun momentum4ModeFrames(mode: NoiseMode): List<ByteArray> = when (mode) {
        NoiseMode.ANC,
        NoiseMode.ANC_ADAPTIVE,
        NoiseMode.ANC_DEEP,
        NoiseMode.ANC_MEDIUM,
        NoiseMode.ANC_LIGHT,
        -> buildList {
            if (ancEnabled != true) add(SennheiserGaiaWireCodec.setAncToggle(true))
            if (ancEnabled == true && transparencyEnabled != false) {
                add(SennheiserGaiaWireCodec.setTransparencyToggle(false))
            }
            if (antiWindState != SennheiserGaiaWireCodec.STATE_OFF) {
                add(
                    SennheiserGaiaWireCodec.setCombinedNoiseMode(
                        ANTI_WIND,
                        SennheiserGaiaWireCodec.STATE_OFF,
                    ),
                )
            }
        }.ifEmpty { listOf(SennheiserGaiaWireCodec.setAncToggle(true)) }

        NoiseMode.TRANSPARENCY -> buildList {
            if (ancEnabled != true) add(SennheiserGaiaWireCodec.setAncToggle(true))
            if (ancEnabled != true || transparencyEnabled != true) {
                add(SennheiserGaiaWireCodec.setTransparencyToggle(true))
            }
        }.ifEmpty { listOf(SennheiserGaiaWireCodec.setTransparencyToggle(true)) }

        NoiseMode.WIND -> buildList {
            if (ancEnabled != true) add(SennheiserGaiaWireCodec.setAncToggle(true))
            if (ancEnabled != true ||
                transparencyEnabled != false ||
                antiWindState != SennheiserGaiaWireCodec.STATE_ANTI_WIND_AUTO
            ) {
                add(
                    SennheiserGaiaWireCodec.setCombinedNoiseMode(
                        ANTI_WIND,
                        SennheiserGaiaWireCodec.STATE_ANTI_WIND_AUTO,
                    ),
                )
            }
        }.ifEmpty {
            listOf(
                SennheiserGaiaWireCodec.setCombinedNoiseMode(
                    ANTI_WIND,
                    SennheiserGaiaWireCodec.STATE_ANTI_WIND_AUTO,
                ),
            )
        }

        NoiseMode.OFF -> listOf(SennheiserGaiaWireCodec.setAncToggle(false))
    }

    private fun accentumModeFrames(mode: NoiseMode): List<ByteArray> = when (mode) {
        NoiseMode.ANC,
        NoiseMode.ANC_ADAPTIVE,
        NoiseMode.ANC_DEEP,
        NoiseMode.ANC_MEDIUM,
        NoiseMode.ANC_LIGHT,
        -> buildList {
            if (ancEnabled != true) add(SennheiserGaiaWireCodec.setAncToggle(true))
            if (transparencyEnabled != false) {
                add(SennheiserGaiaWireCodec.setTransparencyToggle(false))
            }
        }.ifEmpty { listOf(SennheiserGaiaWireCodec.setAncToggle(true)) }

        NoiseMode.TRANSPARENCY -> buildList {
            if (transparencyEnabled != true) {
                add(SennheiserGaiaWireCodec.setTransparencyToggle(true))
            }
            if (ancEnabled != false) add(SennheiserGaiaWireCodec.setAncToggle(false))
        }.ifEmpty { listOf(SennheiserGaiaWireCodec.setTransparencyToggle(true)) }

        NoiseMode.OFF -> buildList {
            if (ancEnabled != false) add(SennheiserGaiaWireCodec.setAncToggle(false))
            if (transparencyEnabled != false) {
                add(SennheiserGaiaWireCodec.setTransparencyToggle(false))
            }
        }.ifEmpty { listOf(SennheiserGaiaWireCodec.setAncToggle(false)) }

        NoiseMode.WIND -> emptyList()
    }

    private fun telemetryQueries(): List<ByteArray> = batteryQueries() + noiseQueries()

    private fun batteryQueries(): List<ByteArray> = listOf(
        SennheiserGaiaWireCodec.queryBattery,
        SennheiserGaiaWireCodec.registerNotification(SennheiserGaiaWireCodec.FEATURE_BATTERY),
    )

    private fun noiseQueries(): List<ByteArray> = noiseReadback() + listOf(
        SennheiserGaiaWireCodec.registerNotification(SennheiserGaiaWireCodec.FEATURE_ANC),
        SennheiserGaiaWireCodec.registerNotification(SennheiserGaiaWireCodec.FEATURE_TRANSPARENT_HEARING),
    )

    private fun noiseReadback(): List<ByteArray> = buildList {
        add(SennheiserGaiaWireCodec.queryAncToggle)
        add(SennheiserGaiaWireCodec.queryTransparencyToggle)
        if (configuration.supportsAntiWind) {
            add(SennheiserGaiaWireCodec.queryCombinedNoiseMode)
        }
    }

    private fun MutableList<ProtocolEvent>.publishHandshakeIfNeeded() {
        if (handshakePublished) return
        handshakePublished = true
        add(ProtocolEvent.HandshakeAccepted)
    }

    private fun unknownFrame(frame: SennheiserGaiaFrame): ProtocolEvent.UnknownFrame =
        ProtocolEvent.UnknownFrame(
            version = 3,
            vendor = frame.vendorId,
            command = frame.commandId,
            payloadSize = frame.payload.size,
        )

    private companion object {
        const val ANTI_WIND = SennheiserGaiaWireCodec.NOISE_MODE_ANTI_WIND
        const val COMMAND_CORE_VERSION = 0x0000
        const val COMMAND_BATTERY = 0x0603
        const val COMMAND_MODEL_ID = 0x1206
        const val COMMAND_TRANSPARENCY_TOGGLE = 0x1805
        const val COMMAND_COMBINED_NOISE = 0x1A01
        const val COMMAND_ANC_TOGGLE = 0x1A05
    }
}

private fun EarbudIdentity.isEligibleSennheiserHeadset(): Boolean =
    standardHeadset && !nativeSystemEarbud && !deviceName.orEmpty().startsWith("LE_", ignoreCase = true)

private fun EarbudIdentity.normalizedSennheiserName(): String =
    deviceName.orEmpty().lowercase().filter(Char::isLetterOrDigit)

private fun EarbudIdentity.hasSennheiserName(): Boolean =
    normalizedSennheiserName().let { name ->
        name.startsWith("sennheiser") || SENNHEISER_NAME_MARKERS.any(name::contains)
    }

private val SENNHEISER_NAME_MARKERS = setOf("momentum", "accentum", "sennheiser")
