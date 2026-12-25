package com.originpods.app.runtime.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.ResultReceiver
import android.util.Log
import android.widget.Toast
import com.originpods.app.BuildConfig
import com.originpods.app.runtime.ControlDispatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal object OriginPodsIpc {
    private val main = Handler(Looper.getMainLooper())
    private val _states = MutableStateFlow<Map<String, Bundle>>(emptyMap())
    val states = _states.asStateFlow()

    @Volatile
    private var broker: IOriginPodsBroker? = null

    @Volatile
    private var context: Context? = null
    private var bound = false
    private var receiveState: (Bundle) -> Unit = {}
    @Volatile
    private var receiveControl: (Bundle) -> Boolean = { false }
    private var receiveLog: (Bundle) -> Unit = {}
    private val retry = Runnable { bind() }

    private val callback = object : IOriginPodsCallback.Stub() {
        override fun onState(state: Bundle) {
            main.post {
                val mac = state.getString("mac") ?: return@post
                _states.value = if (state.getBoolean("disconnected")) {
                    _states.value - mac
                } else {
                    _states.value + (mac to state)
                }
                receiveState(state)
            }
        }

        override fun onStateReset() {
            main.post { resetStates() }
        }

        override fun onControl(request: Bundle): Boolean = receiveControl(request)

        override fun onLog(entry: Bundle) {
            main.post { receiveLog(entry) }
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val candidate = IOriginPodsBroker.Stub.asInterface(service)
            try {
                candidate.register(callback)
                broker = candidate
                Log.i(TAG, "Connected to OriginPods IPC")
            } catch (error: SecurityException) {
                Log.w(TAG, "OriginPods IPC registration rejected", error)
                disconnect()
            } catch (error: RemoteException) {
                restartBinding()
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            broker = null
            resetStates()
        }

        override fun onBindingDied(name: ComponentName) {
            restartBinding()
        }

        override fun onNullBinding(name: ComponentName) {
            restartBinding()
        }
    }

    fun connect(
        context: Context,
        onState: (Bundle) -> Unit = {},
        onControl: (Bundle) -> Boolean = { false },
        onLog: (Bundle) -> Unit = {},
    ) {
        main.post {
            if (this.context != null) return@post
            this.context = context.applicationContext ?: context
            receiveState = onState
            receiveControl = onControl
            receiveLog = onLog
            bind()
        }
    }

    fun sendControl(request: Bundle): Boolean = transact { it.sendControl(request) }

    fun sendEarbudControl(request: Bundle): Boolean {
        val host = context ?: return false
        request.putParcelable("feedback", object : ResultReceiver(main) {
            private var finished = false

            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (finished) return
                val status = ControlDispatch.entries.getOrNull(resultCode) ?: return
                finished = status != ControlDispatch.QUEUED && status != ControlDispatch.WAITING
                val message = when (status) {
                    ControlDispatch.WAITING -> "等待耳机控制连接"
                    ControlDispatch.NOT_READY -> "耳机控制连接尚未就绪"
                    ControlDispatch.NOT_CONNECTED -> "耳机已断开"
                    ControlDispatch.UNSUPPORTED -> "当前耳机不支持此操作"
                    ControlDispatch.BUSY -> "耳机正在处理其他指令"
                    ControlDispatch.FAILED -> "耳机指令未送达，请重试"
                    else -> return
                }
                Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
            }
        })
        return sendControl(request)
    }

    fun publishState(state: Bundle) {
        transact {
            it.publishState(callback, state)
            true
        }
    }

    fun publishLog(entry: Bundle) {
        transact {
            it.publishLog(entry)
            true
        }
    }

    private fun bind() {
        val app = context ?: return
        if (bound) return
        val intent = Intent().setClassName(
            BuildConfig.APPLICATION_ID,
            "com.originpods.app.runtime.ipc.OriginPodsBrokerService",
        )
        bound = try {
            app.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (error: SecurityException) {
            Log.w(TAG, "Unable to bind OriginPods IPC", error)
            return
        }
        if (!bound) {
            runCatching { app.unbindService(connection) }
            main.postDelayed(retry, RETRY_DELAY_MS)
        }
    }

    private fun restartBinding() {
        disconnect()
        main.removeCallbacks(retry)
        main.postDelayed(retry, RETRY_DELAY_MS)
    }

    private fun disconnect() {
        broker = null
        if (bound) context?.unbindService(connection)
        bound = false
        resetStates()
    }

    private fun resetStates() {
        val macs = _states.value.keys
        _states.value = emptyMap()
        for (mac in macs) {
            receiveState(Bundle().apply {
                putString("mac", mac)
                putBoolean("disconnected", true)
            })
        }
    }

    private inline fun transact(call: (IOriginPodsBroker) -> Boolean): Boolean {
        val target = broker ?: return false
        return try {
            call(target)
        } catch (_: RemoteException) {
            false
        } catch (error: SecurityException) {
            Log.w(TAG, "OriginPods IPC request rejected", error)
            false
        }
    }

    private const val TAG = "OriginPods.IPC"
    private const val RETRY_DELAY_MS = 5_000L
}
