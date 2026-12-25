package com.originpods.app.runtime.ipc

import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.os.ResultReceiver
import com.originpods.app.runtime.ControlDispatch
import com.originpods.app.runtime.OriginLogStore
import java.util.Objects

class OriginPodsBrokerService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val states = LinkedHashMap<String, Bundle>()
    private val callerPolicy = BrokerCallerPolicy(Process.myUid(), ::systemPackageUid)

    @Volatile
    private var bluetooth: IOriginPodsCallback? = null

    private val clients = object : RemoteCallbackList<IOriginPodsCallback>() {
        override fun onCallbackDied(callback: IOriginPodsCallback, cookie: Any?) {
            if (cookie == BrokerCaller.BLUETOOTH) {
                main.post {
                    if (bluetooth?.asBinder() == callback.asBinder()) {
                        bluetooth = null
                        resetStates()
                    }
                }
            }
        }
    }

    private val broker = object : IOriginPodsBroker.Stub() {
        override fun register(callback: IOriginPodsCallback) {
            val caller = requireCaller(BrokerCaller.APP, BrokerCaller.BLUETOOTH, BrokerCaller.SYSTEM_UI)
            main.post {
                if (!clients.register(callback, caller)) return@post
                if (caller == BrokerCaller.BLUETOOTH) {
                    if (bluetooth?.asBinder() != callback.asBinder()) resetStates()
                    bluetooth = callback
                    deliver { callback.onControl(OriginLogStore.bluetoothSettings(this@OriginPodsBrokerService)) }
                    deliver { callback.onControl(Bundle().apply { putBoolean("request_state", true) }) }
                } else {
                    deliver { callback.onStateReset() }
                    for (state in states.values) deliver { callback.onState(state) }
                }
            }
        }

        override fun sendControl(request: Bundle): Boolean {
            val caller = requireCaller(BrokerCaller.APP, BrokerCaller.SYSTEM_UI)
            val safeRequest = if (caller == BrokerCaller.APP) {
                appRequest(request)
            } else {
                earbudRequest(request)
            } ?: return false
            val target = bluetooth
            if (target == null) {
                safeRequest.getParcelable("feedback", ResultReceiver::class.java)
                    ?.send(ControlDispatch.NOT_CONNECTED.ordinal, null)
                return false
            }
            return try {
                target.onControl(safeRequest)
            } catch (_: RemoteException) {
                false
            }
        }

        override fun publishState(publisher: IOriginPodsCallback, state: Bundle) {
            requireCaller(BrokerCaller.BLUETOOTH)
            val mac = state.getString("mac") ?: return
            if (!BluetoothAdapter.checkBluetoothAddress(mac)) return
            main.post {
                if (bluetooth?.asBinder() != publisher.asBinder() || !publisher.asBinder().isBinderAlive) return@post
                if (state.getBoolean("disconnected")) {
                    if (states.remove(mac) == null) return@post
                } else {
                    if (sameState(states[mac], state)) return@post
                    states[mac] = state
                }
                forClients({ it != BrokerCaller.BLUETOOTH }) { it.onState(state) }
            }
        }

        override fun publishLog(entry: Bundle) {
            requireCaller(BrokerCaller.BLUETOOTH, BrokerCaller.SYSTEM_UI)
            main.post { forClients({ it == BrokerCaller.APP }) { it.onLog(entry) } }
        }
    }

    @Suppress("DEPRECATION")
    private fun sameState(previous: Bundle?, next: Bundle): Boolean {
        return previous != null && previous.keySet() == next.keySet() &&
            next.keySet().all { Objects.deepEquals(previous.get(it), next.get(it)) }
    }

    override fun onBind(intent: Intent): IBinder = broker

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        clients.kill()
        bluetooth = null
        super.onDestroy()
    }

    private fun requireCaller(vararg allowed: BrokerCaller): BrokerCaller {
        val uid = Binder.getCallingUid()
        // Resolve the installed system packages and compare their real UIDs to the Binder caller.
        // Package names in a request are never used for authorization.
        val identity = Binder.clearCallingIdentity()
        val caller = try {
            callerPolicy.identify(uid)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        if (caller != null && caller in allowed) return caller
        throw SecurityException("OriginPods IPC caller is not authorized")
    }

    @Suppress("DEPRECATION")
    private fun systemPackageUid(packageName: String): Int? = try {
        packageManager.getPackageUid(packageName, PackageManager.MATCH_SYSTEM_ONLY)
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun appRequest(request: Bundle): Bundle = Bundle().apply {
        if (request.getBoolean("request_logs")) putBoolean("request_logs", true)
        if (request.getBoolean("request_state")) putBoolean("request_state", true)
        if (request.containsKey("verbose_log") || request.containsKey("retain_case_battery")) {
            putAll(OriginLogStore.bluetoothSettings(this@OriginPodsBrokerService))
        }
    }

    private fun earbudRequest(request: Bundle): Bundle? {
        val mac = request.getString("mac") ?: return null
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) return null
        return Bundle().apply {
            putString("mac", mac)
            request.getString("noise_mode")?.let { putString("noise_mode", it) }
            if (request.containsKey("find_buds")) putBoolean("find_buds", request.getBoolean("find_buds"))
            if (request.containsKey("feature_code")) {
                putInt("feature_code", request.getInt("feature_code", -1))
                putBoolean("feature_enabled", request.getBoolean("feature_enabled"))
            }
            if (request.containsKey("eq_preset")) putInt("eq_preset", request.getInt("eq_preset", -1))
            request.getParcelable("feedback", ResultReceiver::class.java)?.let { putParcelable("feedback", it) }
        }
    }

    private fun resetStates() {
        states.clear()
        forClients({ it != BrokerCaller.BLUETOOTH }) { it.onStateReset() }
    }

    private inline fun forClients(filter: (BrokerCaller) -> Boolean, send: (IOriginPodsCallback) -> Unit) {
        val count = clients.beginBroadcast()
        try {
            for (index in 0 until count) {
                if (filter(clients.getBroadcastCookie(index) as BrokerCaller)) {
                    deliver { send(clients.getBroadcastItem(index)) }
                }
            }
        } finally {
            clients.finishBroadcast()
        }
    }

    private inline fun deliver(send: () -> Unit): Boolean = try {
        send()
        true
    } catch (_: RemoteException) {
        false
    }
}
