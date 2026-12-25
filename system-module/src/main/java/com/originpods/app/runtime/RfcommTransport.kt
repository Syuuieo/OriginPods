package com.originpods.app.runtime

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.originpods.integration.ControlRequest
import com.originpods.integration.EarbudTransportSpec
import com.originpods.integration.L2capEndpointSpec
import com.originpods.integration.ProtocolEvent
import com.originpods.integration.ProtocolSession
import com.originpods.integration.RfcommEndpointSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.UUID

/**
 * Manages a single Bluetooth Classic RFCOMM or BR/EDR L2CAP socket connection for a [ProtocolSession].
 */
internal class RfcommTransport(
    val device: BluetoothDevice,
    private val endpoints: List<EarbudTransportSpec>,
    private val session: ProtocolSession,
    private val onEvents: (List<ProtocolEvent>) -> Unit,
    private val onReady: () -> Unit,
    private val onClosed: () -> Unit,
    private val verboseLogging: () -> Boolean = { false },
    private val onLog: ((Int, String, String) -> Unit)? = null,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        log(Log.WARN, "RFCOMM coroutine error for ${device.address}: ${throwable.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private data class WriteBatch(
        val frames: List<ByteArray>,
        val expiresAt: Long? = null,
        val onWritten: (Boolean) -> Unit = {},
    )

    private val socket = TransportSocket<BluetoothSocket>()
    private val writeQueue = Channel<WriteBatch>(
        capacity = 32,
        onUndeliveredElement = { it.onWritten(false) },
    )
    @Volatile
    private var ready = false

    @SuppressLint("MissingPermission")
    fun start() {
        scope.launch {
            var writer: Job? = null
            try {
                val (connected, endpoint) = connect()
                log(Log.INFO, "RFCOMM connected to ${device.address} (${endpoint.id})")
                val output = connected.outputStream
                val input = connected.inputStream
                val initial = synchronized(session) { session.initialReadCommands() }
                check(writeQueue.trySend(WriteBatch(initial)).isSuccess)

                writer = launch {
                    try {
                        for (batch in writeQueue) {
                            if (batch.expiresAt?.let { it <= SystemClock.elapsedRealtime() } == true) {
                                batch.onWritten(false)
                                continue
                            }
                            var written = false
                            try {
                                for (frame in batch.frames) {
                                    if (verboseLogging()) {
                                        log(Log.DEBUG, "TX [${frame.size}] ${frame.toCompactHex()}")
                                    }
                                    output.write(frame)
                                }
                                output.flush()
                                written = true
                            } finally {
                                batch.onWritten(written)
                            }
                        }
                    } catch (error: IOException) {
                        log(Log.WARN, "RFCOMM writer stopped for ${device.address}: ${error.message}")
                    } finally {
                        socket.close()
                    }
                }

                ensureActive()
                ready = true
                onReady()
                val buffer = ByteArray(1024)
                while (isActive) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    val chunk = buffer.copyOf(read)
                    if (verboseLogging()) {
                        log(Log.DEBUG, "RX [${chunk.size}] ${chunk.toCompactHex()}")
                    }
                    val (events, followUp) = synchronized(session) {
                        val events = session.offer(chunk)
                        events to events.flatMap(session::followUpCommands)
                    }
                    if (followUp.isNotEmpty()) writeQueue.send(WriteBatch(followUp))
                    if (events.isNotEmpty()) onEvents(events)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!socket.stopped) log(Log.WARN, "RFCOMM closed for ${device.address}: ${error.message}")
            } finally {
                ready = false
                socket.close()
                writer?.cancel()
                writeQueue.cancel()
                onClosed()
            }
        }
    }

    fun send(request: ControlRequest, onWritten: (Boolean) -> Unit): ControlDispatch {
        if (socket.stopped || !ready) return ControlDispatch.NOT_READY
        val frames = synchronized(session) {
            val command = session.encode(request)
            if (command.isEmpty()) return ControlDispatch.UNSUPPORTED
            command + session.readback(request)
        }
        val batch = WriteBatch(frames, SystemClock.elapsedRealtime() + WRITE_QUEUE_TIMEOUT_MS, onWritten)
        return if (writeQueue.trySend(batch).isSuccess) {
            ControlDispatch.QUEUED
        } else if (ready && !socket.stopped) {
            ControlDispatch.BUSY
        } else {
            ControlDispatch.NOT_READY
        }
    }

    fun stop() {
        ready = false
        socket.stop()
        writeQueue.cancel()
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private suspend fun connect(): Pair<BluetoothSocket, EarbudTransportSpec> {
        var failure: Exception? = null
        for (endpoint in endpoints) {
            val candidate = try {
                when (endpoint) {
                    is RfcommEndpointSpec.ServiceUuid ->
                        device.createRfcommSocketToServiceRecord(UUID.fromString(endpoint.uuid))
                    is RfcommEndpointSpec.Channel -> {
                        val method = if (endpoint.secure) "createRfcommSocket" else "createInsecureRfcommSocket"
                        device.javaClass.getMethod(method, Int::class.javaPrimitiveType)
                            .invoke(device, endpoint.number) as BluetoothSocket
                    }
                    is L2capEndpointSpec -> createL2capSocket(device, endpoint)
                }
            } catch (error: Exception) {
                failure = error
                continue
            }

            if (!socket.register(candidate)) throw CancellationException("Transport closed")

            val timeout = scope.launch {
                delay(CONNECT_TIMEOUT_MS)
                socket.close(expected = candidate)
            }
            try {
                candidate.connect()
                if (socket.stopped) throw CancellationException("Transport closed")
                return candidate to endpoint
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                socket.close(expected = candidate)
                if (socket.stopped) throw CancellationException("Transport closed")
                failure = error
                log(Log.DEBUG, "endpoint ${endpoint.id} failed for ${device.address}: ${error.message}")
            } finally {
                timeout.cancel()
            }
        }
        throw failure ?: IOException("No reachable RFCOMM/L2CAP endpoint")
    }

    private fun createL2capSocket(
        device: BluetoothDevice,
        endpoint: L2capEndpointSpec,
    ): BluetoothSocket {
        val uuid = ParcelUuid.fromString(endpoint.serviceUuid)
        @Suppress("DEPRECATION")
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val candidates = buildList {
            if (adapter != null) {
                add(
                    arrayOf<Any>(
                        adapter,
                        device,
                        BLUETOOTH_SOCKET_TYPE_L2CAP,
                        endpoint.authenticated,
                        endpoint.encrypted,
                        endpoint.psm,
                        uuid,
                    ),
                )
            }
            add(
                arrayOf<Any>(
                    device,
                    BLUETOOTH_SOCKET_TYPE_L2CAP,
                    endpoint.authenticated,
                    endpoint.encrypted,
                    endpoint.psm,
                    uuid,
                ),
            )
            add(
                arrayOf<Any>(
                    device,
                    BLUETOOTH_SOCKET_TYPE_L2CAP,
                    INVALID_FILE_DESCRIPTOR,
                    endpoint.authenticated,
                    endpoint.encrypted,
                    endpoint.psm,
                    uuid,
                ),
            )
            add(
                arrayOf<Any>(
                    BLUETOOTH_SOCKET_TYPE_L2CAP,
                    INVALID_FILE_DESCRIPTOR,
                    endpoint.authenticated,
                    endpoint.encrypted,
                    device,
                    endpoint.psm,
                    uuid,
                ),
            )
            add(
                arrayOf<Any>(
                    BLUETOOTH_SOCKET_TYPE_L2CAP,
                    endpoint.authenticated,
                    endpoint.encrypted,
                    device,
                    endpoint.psm,
                    uuid,
                ),
            )
        }
        candidates.forEach { args ->
            val paramTypes = args.map { arg ->
                when (arg) {
                    is Int -> Int::class.javaPrimitiveType!!
                    is Boolean -> Boolean::class.javaPrimitiveType!!
                    is BluetoothAdapter -> BluetoothAdapter::class.java
                    is BluetoothDevice -> BluetoothDevice::class.java
                    is ParcelUuid -> ParcelUuid::class.java
                    else -> arg.javaClass
                }
            }.toTypedArray()
            val constructor = try {
                BluetoothSocket::class.java.getDeclaredConstructor(*paramTypes)
            } catch (_: NoSuchMethodException) {
                return@forEach
            }
            try {
                return constructor.apply { isAccessible = true }.newInstance(*args) as BluetoothSocket
            } catch (error: InvocationTargetException) {
                throw error.cause ?: error
            }
        }
        throw NoSuchMethodException("No supported BluetoothSocket L2CAP constructor")
    }

    private fun log(priority: Int, message: String) {
        Log.println(priority, TAG, message)
        onLog?.invoke(priority, TAG, message)
    }

    private fun ByteArray.toCompactHex(limit: Int = 64): String {
        val shown = take(limit).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        return if (size > limit) "$shown ... (+${size - limit}B)" else shown
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val WRITE_QUEUE_TIMEOUT_MS = 5_000L
        private const val TAG = "OriginPods.RFCOMM"
        private const val BLUETOOTH_SOCKET_TYPE_L2CAP = 3
        private const val INVALID_FILE_DESCRIPTOR = -1
    }
}
