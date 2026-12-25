package com.originpods.app.runtime

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.originpods.integration.BatteryFeatureState
import com.originpods.integration.BatteryReading
import com.originpods.integration.ControlRequest
import com.originpods.integration.DeviceFeatureSnapshot
import com.originpods.integration.EarbudAdapter
import com.originpods.integration.EarbudAdapterRegistry
import com.originpods.integration.EarbudIdentity
import com.originpods.integration.EarbudTransportSpec
import com.originpods.integration.L2capEndpointSpec
import com.originpods.integration.NoiseMode
import com.originpods.integration.ProtocolEvent
import com.originpods.integration.ProtocolSession
import com.originpods.integration.RfcommEndpointSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ActiveDeviceSessionState(
    val identity: EarbudIdentity,
    val adapter: EarbudAdapter,
    val snapshot: DeviceFeatureSnapshot = DeviceFeatureSnapshot(),
    val supportedNoiseModes: Set<NoiseMode> = adapter.supportedNoiseModes,
    val handshakeAccepted: Boolean = false,
    val controlReady: Boolean = false,
    val caseBatteryCached: Boolean = false,
)

object OriginDeviceSessionManager {
    private const val TAG = "OriginPods.Session"
    private const val HANDSHAKE_TIMEOUT_MS = 10_000L
    private val reconnectDelays = longArrayOf(2000L, 4000L, 8000L, 15000L, 30000L)

    private class Connection(
        val device: BluetoothDevice,
        val endpoints: List<EarbudTransportSpec>,
        var state: ActiveDeviceSessionState,
    ) {
        var transport: RfcommTransport? = null
        var reconnectAttempts = 0
        var reconnect: Runnable? = null
        var watchdog: Runnable? = null
        var pendingExpiration: Runnable? = null
        var caseBattery: BatteryReading? = null
        val pending = PendingControls(SystemClock::elapsedRealtime, timeoutMillis = 5_000L, capacity = 16)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connections = HashMap<String, Connection>()
    private val _activeDevices = MutableStateFlow<Map<String, ActiveDeviceSessionState>>(emptyMap())
    val activeDevices = _activeDevices.asStateFlow()

    @Volatile
    var retainCaseBattery: Boolean = false
    @Volatile
    var verboseProtocolLogging: Boolean = false
    var onSessionUpdated: ((String, ActiveDeviceSessionState) -> Unit)? = null
    var onSessionClosed: ((String) -> Unit)? = null
    var onLog: ((Int, String, String) -> Unit)? = null

    @SuppressLint("MissingPermission")
    @Synchronized
    fun onDeviceConnected(device: BluetoothDevice) {
        val mac = device.address ?: return
        if (connections.containsKey(mac)) return

        val uuids = runCatching { device.uuids?.map { it.uuid.toString() } }.getOrNull().orEmpty()
        val btClass = runCatching { device.bluetoothClass }.getOrNull()
        val identity = EarbudIdentity(
            address = mac,
            deviceName = runCatching { device.name }.getOrNull(),
            serviceUuids = uuids,
            majorDeviceClass = btClass?.majorDeviceClass,
            deviceClass = btClass?.deviceClass,
        )
        val adapter = EarbudAdapterRegistry.resolve(identity) ?: return
        val endpoints = adapter.transports.filter { it is RfcommEndpointSpec || it is L2capEndpointSpec }
        if (endpoints.isEmpty()) return
        val protocol = adapter.createProtocolSession() ?: return
        val connection = Connection(device, endpoints, ActiveDeviceSessionState(identity, adapter))
        connections[mac] = connection
        log(Log.INFO, "matched ${identity.deviceName} ($mac) -> ${adapter.id}")
        updateState(mac, connection, connection.state)
        connect(mac, connection, protocol)
    }

    @Synchronized
    fun onDeviceDisconnected(mac: String?) {
        val connection = connections.remove(mac ?: return) ?: return
        connection.reconnect?.let(mainHandler::removeCallbacks)
        connection.watchdog?.let(mainHandler::removeCallbacks)
        connection.pendingExpiration?.let(mainHandler::removeCallbacks)
        connection.transport?.stop()
        connection.pending.clear()
        _activeDevices.value -= mac
        mainHandler.post {
            if (!_activeDevices.value.containsKey(mac)) onSessionClosed?.invoke(mac)
        }
    }

    @Synchronized
    internal fun sendRequest(
        mac: String,
        request: ControlRequest,
        onWritten: (Boolean) -> Unit = {},
    ): ControlDispatch {
        val connection = connections[mac] ?: return ControlDispatch.NOT_CONNECTED
        val adapter = connection.state.adapter
        val supported = when (request) {
            is ControlRequest.SetFindBuds -> adapter.supportsFindBuds
            is ControlRequest.SetEqPreset -> adapter.supportsEqualizer
            is ControlRequest.SetFeatureToggle -> request.featureCode in adapter.supportedToggleCodes
            else -> true
        }
        if (!supported) return ControlDispatch.UNSUPPORTED
        val transport = connection.transport
        if (transport != null && connection.state.controlReady) {
            val status = dispatch(mac, connection, transport, request, onWritten)
            if (status != ControlDispatch.NOT_READY) return status
        }
        val status = connection.pending.offer(request, onWritten)
        if (status == ControlDispatch.QUEUED) {
            schedulePendingExpiration(mac, connection)
            if (transport == null && connection.reconnect == null) {
                val protocol = connection.state.adapter.createProtocolSession()
                if (protocol != null) {
                    connection.reconnectAttempts = 0
                    connect(mac, connection, protocol)
                }
            }
        }
        return if (status == ControlDispatch.QUEUED) ControlDispatch.WAITING else status
    }

    private fun connect(mac: String, connection: Connection, protocol: ProtocolSession) {
        lateinit var transport: RfcommTransport
        transport = RfcommTransport(
            device = connection.device,
            endpoints = connection.endpoints,
            session = protocol,
            onEvents = { events -> mainHandler.post { handleEvents(mac, transport, events) } },
            onReady = { mainHandler.post { scheduleHandshakeTimeout(mac, transport) } },
            onClosed = { mainHandler.post { onTransportClosed(mac, transport) } },
            verboseLogging = { verboseProtocolLogging },
            onLog = { priority, tag, message -> onLog?.invoke(priority, tag, message) },
        )
        connection.transport = transport
        transport.start()
    }

    @Synchronized
    private fun scheduleHandshakeTimeout(mac: String, transport: RfcommTransport) {
        val connection = connections[mac]?.takeIf { it.transport === transport } ?: return
        if (connection.state.controlReady) return
        val timeout = Runnable {
            synchronized(this) {
                if (connections[mac]?.transport === transport && !connection.state.controlReady) {
                    log(Log.WARN, "RFCOMM handshake timed out for $mac")
                    transport.stop()
                }
            }
        }
        connection.watchdog = timeout
        mainHandler.postDelayed(timeout, HANDSHAKE_TIMEOUT_MS)
    }

    @Synchronized
    private fun onTransportClosed(mac: String, transport: RfcommTransport) {
        val connection = connections[mac]?.takeIf { it.transport === transport } ?: return
        connection.transport = null
        connection.watchdog?.let(mainHandler::removeCallbacks)
        connection.watchdog = null
        val state = connection.state
        if (state.controlReady || state.handshakeAccepted) {
            updateState(mac, connection, state.copy(controlReady = false, handshakeAccepted = false))
        }
        val delay = reconnectDelays.getOrNull(connection.reconnectAttempts++)
        if (delay == null) {
            log(Log.WARN, "RFCOMM reconnect exhausted for $mac")
            connection.pending.clear()
            return
        }
        val retry = Runnable {
            synchronized(this) {
                if (connections[mac] !== connection || connection.transport != null) return@synchronized
                connection.reconnect = null
                val protocol = connection.state.adapter.createProtocolSession() ?: return@synchronized
                connect(mac, connection, protocol)
            }
        }
        connection.reconnect = retry
        mainHandler.postDelayed(retry, delay)
    }

    @Synchronized
    private fun handleEvents(mac: String, transport: RfcommTransport, events: List<ProtocolEvent>) {
        val connection = connections[mac]?.takeIf { it.transport === transport } ?: return
        val previous = connection.state
        var state = previous
        for (event in events) {
            when (event) {
                ProtocolEvent.HandshakeAccepted -> state = state.copy(handshakeAccepted = true, controlReady = true)
                ProtocolEvent.HandshakeRejected -> {
                    connection.pending.clear()
                    transport.stop()
                    return
                }
                is ProtocolEvent.CapabilitiesIdentified -> {
                    if (event.noiseModes.isNotEmpty()) state = state.copy(supportedNoiseModes = event.noiseModes)
                }
                is ProtocolEvent.FeatureStateChanged -> {
                    state = applyFeature(connection, state, event).copy(controlReady = true)
                }
                is ProtocolEvent.ProductIdentified, is ProtocolEvent.UnknownFrame -> Unit
            }
        }
        if (verboseProtocolLogging) {
            log(Log.DEBUG, "events($mac): ${events.joinToString { it.javaClass.simpleName }}")
        }
        if (state != previous) updateState(mac, connection, state)
        if (!previous.controlReady && state.controlReady) {
            connection.reconnectAttempts = 0
            connection.watchdog?.let(mainHandler::removeCallbacks)
            connection.watchdog = null
            for (entry in connection.pending.drain()) {
                val status = dispatch(mac, connection, transport, entry.request, entry.onWritten)
                if (status != ControlDispatch.QUEUED) entry.onWritten(false)
            }
            schedulePendingExpiration(mac, connection)
        }
    }

    private fun applyFeature(
        connection: Connection,
        state: ActiveDeviceSessionState,
        event: ProtocolEvent.FeatureStateChanged,
    ): ActiveDeviceSessionState {
        val feature = event.state
        if (feature !is BatteryFeatureState) return state.copy(snapshot = state.snapshot.update(feature))
        val battery = feature.battery
        if (battery.case.percent != null) connection.caseBattery = battery.case
        val cached = connection.caseBattery?.takeIf { battery.case.percent == null && retainCaseBattery }
        val reported = if (cached == null) battery else battery.copy(case = cached.copy(charging = false))
        return state.copy(
            snapshot = state.snapshot.update(BatteryFeatureState(reported)),
            caseBatteryCached = cached != null,
        )
    }

    private fun dispatch(
        mac: String,
        connection: Connection,
        transport: RfcommTransport,
        request: ControlRequest,
        onWritten: (Boolean) -> Unit,
    ): ControlDispatch = transport.send(request) { written ->
        mainHandler.post {
            val stillCurrent = synchronized(this) {
                val current = connections[mac]
                current === connection && current.transport === transport
            }
            if (written && stillCurrent) {
                log(Log.DEBUG, "RFCOMM wrote $request to $mac")
                onWritten(true)
            } else {
                log(Log.WARN, "RFCOMM did not complete $request for $mac")
                onWritten(false)
            }
        }
    }

    private fun schedulePendingExpiration(mac: String, connection: Connection) {
        connection.pendingExpiration?.let(mainHandler::removeCallbacks)
        connection.pendingExpiration = null
        val deadline = connection.pending.nextDeadline ?: return
        val task = Runnable {
            synchronized(this) {
                if (connections[mac] === connection) {
                    connection.pending.expire()
                    schedulePendingExpiration(mac, connection)
                }
            }
        }
        connection.pendingExpiration = task
        mainHandler.postDelayed(task, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
    }

    private fun updateState(mac: String, connection: Connection, state: ActiveDeviceSessionState) {
        connection.state = state
        _activeDevices.value += mac to state
        mainHandler.post {
            if (_activeDevices.value[mac] === state) onSessionUpdated?.invoke(mac, state)
        }
    }

    private fun log(priority: Int, message: String) {
        Log.println(priority, TAG, message)
        onLog?.invoke(priority, TAG, message)
    }
}
