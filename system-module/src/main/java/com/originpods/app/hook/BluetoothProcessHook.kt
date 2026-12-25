package com.originpods.app.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log
import com.originpods.app.BuildConfig
import com.originpods.app.runtime.ActiveDeviceSessionState
import com.originpods.app.runtime.AudioProfile
import com.originpods.app.runtime.AudioProfiles
import com.originpods.app.runtime.ControlDispatch
import com.originpods.app.runtime.OriginDeviceSessionManager
import com.originpods.app.runtime.ipc.OriginPodsIpc
import com.originpods.integration.BatteryFeatureState
import com.originpods.integration.ControlRequest
import com.originpods.integration.EqPresetFeatureState
import com.originpods.integration.FirmwareFeatureState
import com.originpods.integration.NoiseMode
import com.originpods.integration.NoiseModeFeatureState
import com.originpods.integration.OppoTogglesFeatureState
import io.github.libxposed.api.XposedModule

/**
 * Runs inside `com.android.bluetooth` (always alive) to own the single RFCOMM session
 * for OPPO/OnePlus earbuds and broadcast normalized state to OriginOS processes.
 */
@SuppressLint("MissingPermission")
class BluetoothProcessHook(
    private val module: XposedModule,
    private val classLoader: ClassLoader,
) : ProcessHook {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ringingStates = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val audioProfiles = AudioProfiles()
    private val disconnectChecks = HashMap<String, Runnable>()

    override fun install() {
        mainHandler.postDelayed({
            val app = runCatching {
                Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication")
                    .invoke(null) as? Context
            }.getOrNull()

            if (app == null) {
                HookLogBridge.log(module, Log.WARN, TAG, "currentApplication is null in com.android.bluetooth", "BT")
                return@postDelayed
            }
            OriginPodsIpc.connect(app, onControl = { handleControl(app, it) })
            OriginDeviceSessionManager.verboseProtocolLogging = BuildConfig.DEBUG
            OriginDeviceSessionManager.onLog = { p, tag, msg ->
                HookLogBridge.log(module, p, tag, msg, "BT")
            }

            OriginDeviceSessionManager.onSessionUpdated = { mac, state ->
                publishState(mac, state)
                pushToVivoBatteryHelper(mac, state)
            }

            OriginDeviceSessionManager.onSessionClosed = ::publishDisconnected
            registerReceivers(app)
            scanConnectedProfiles(app)
            hookVivoBatteryHelperObserver()
            scheduleKeepalive()
            HookLogBridge.log(module, Log.INFO, TAG, "BluetoothProcessHook initialized", "BT")
        }, 1500L)
    }

    private fun scheduleKeepalive() {
        mainHandler.postDelayed(
            object : Runnable {
                override fun run() {
                    OriginDeviceSessionManager.activeDevices.value.forEach { (mac, state) ->
                        pushToVivoBatteryHelper(mac, state)
                    }
                    mainHandler.postDelayed(this, KEEPALIVE_INTERVAL_MS)
                }
            },
            KEEPALIVE_INTERVAL_MS,
        )
    }

    private fun hookVivoBatteryHelperObserver() {
        val observerClass = runCatching {
            classLoader.loadClass(
                "com.android.bluetooth.vivo.VivoBatteryHelper\$ConnbaseConnector\$ConnectCenterObserver",
            )
        }.getOrNull() ?: return

        runCatching {
            val m = observerClass.getDeclaredMethod("createSupportServiceList", String::class.java)
                .apply { isAccessible = true }
            module.hook(m).intercept { chain ->
                val mac = chain.args.getOrNull(0) as? String
                val state = mac?.let { OriginDeviceSessionManager.activeDevices.value[it] } ?: return@intercept chain.proceed()
                arrayListOf<String>().apply {
                    if (state.supportedNoiseModes.isNotEmpty() || state.snapshot.get<NoiseModeFeatureState>() != null) {
                        add("twsconn_noice_reduction")
                    }
                    if (state.adapter.supportsFindBuds) add("vdfs_find_earphone")
                }
            }
        }

        runCatching {
            val m = observerClass.getDeclaredMethod(
                "createSupportOptionList",
                String::class.java,
                String::class.java,
            ).apply { isAccessible = true }
            module.hook(m).intercept { chain ->
                val mac = chain.args.getOrNull(0) as? String
                val serviceId = chain.args.getOrNull(1) as? String
                val state = mac?.let { OriginDeviceSessionManager.activeDevices.value[it] }
                if (serviceId != "twsconn_noice_reduction" || state == null || state.supportedNoiseModes.isEmpty()) {
                    return@intercept chain.proceed()
                }
                ArrayList(state.supportedNoiseModes.map { it.toOptionKey() }.distinct())
            }
        }

        runCatching {
            val m = observerClass.getDeclaredMethod("createPropertyJson", String::class.java)
                .apply { isAccessible = true }
            module.hook(m).intercept { chain ->
                val orig = chain.proceed() as? String ?: return@intercept null
                val mac = chain.args.getOrNull(0) as? String ?: return@intercept orig
                val session = OriginDeviceSessionManager.activeDevices.value[mac] ?: return@intercept orig
                val mode = session.snapshot.get<NoiseModeFeatureState>()?.mode
                val ringing = ringingStates[mac] ?: false
                runCatching {
                    val root = org.json.JSONObject(orig)
                    val arr = root.optJSONArray("propertyJson") ?: org.json.JSONArray()
                    if (mode != null) {
                        arr.put(
                            org.json.JSONObject().apply {
                                put("property", "twsconn_noice_reduction")
                                put("propertyName", "降噪控制")
                                put("option", mode.toOptionKey())
                            },
                        )
                    }
                    if (session.adapter.supportsFindBuds) {
                        arr.put(
                            org.json.JSONObject().apply {
                                put("property", "vdfs_find_earphone")
                                put("propertyName", "查找耳机")
                                put("option", if (ringing) "key_start_ring" else "key_stop_ring")
                            },
                        )
                    }
                    root.put("propertyJson", arr)
                    root.toString()
                }.getOrDefault(orig)
            }
        }

        runCatching {
            val cbClass = classLoader.loadClass("com.vivo.connbase.connectcenter.IServiceCallback")
            val m = observerClass.getDeclaredMethod("onServiceDispatch", String::class.java, cbClass)
                .apply { isAccessible = true }
            module.hook(m).intercept { chain ->
                val json = chain.args.getOrNull(0) as? String
                val cb = chain.args.getOrNull(1)
                if (json != null && handleServiceDispatch(json)) {
                    runCatching {
                        cb?.javaClass?.getMethod("onResult", Int::class.javaPrimitiveType, String::class.java)
                            ?.invoke(cb, 0, "success")
                    }
                    return@intercept null
                }
                chain.proceed()
            }
        }

        module.log(Log.INFO, TAG, "hooked VivoBatteryHelper ConnectCenterObserver")
    }

    private fun handleServiceDispatch(json: String): Boolean {
        return runCatching {
            val obj = org.json.JSONObject(json)
            val serviceId = obj.optString("serviceId")
            val mac = obj.optString("deviceId")
            if (!OriginDeviceSessionManager.activeDevices.value.containsKey(mac)) return false
            val option = obj.optString("option")
            when (serviceId) {
                "twsconn_noice_reduction" -> {
                    val mode = when (option) {
                        "key_noice_reduction", "anc" -> NoiseMode.ANC
                        "key_auto", "adaptive" -> NoiseMode.ANC_ADAPTIVE
                        "key_transparent", "transparency" -> NoiseMode.TRANSPARENCY
                        "key_close", "off" -> NoiseMode.OFF
                        else -> return false
                    }
                    module.log(Log.INFO, TAG, "ConnectCenter noise dispatch mac=$mac option=$option -> $mode")
                    submit(mac, ControlRequest.SetNoiseMode(mode))
                }
                "vdfs_find_earphone" -> {
                    val ringing = when (option) {
                        "key_start_ring" -> true
                        "key_stop_ring" -> false
                        else -> return false
                    }
                    setRinging(mac, ringing)
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun reportPropertyChange(mac: String, property: String, propertyName: String, option: String) {
        runCatching {
            val helperClass = classLoader.loadClass("com.android.bluetooth.vivo.VivoBatteryHelper")
            val helper = helperClass.getMethod("getInstance").invoke(null) ?: return
            val connector = helperClass.getDeclaredField("mConnbaseConnector").apply { isAccessible = true }.get(helper)
                ?: return
            val api = connector.javaClass.getDeclaredField("mConnectCenterApi").apply { isAccessible = true }.get(connector)
                ?: return
            val propJson = org.json.JSONObject().apply {
                put(
                    "propertyChange",
                    org.json.JSONObject().apply {
                        put("property", property)
                        put("propertyName", propertyName)
                        put("option", option)
                    },
                )
            }.toString()
            api.javaClass.getMethod(
                "reportBusinessInfo",
                String::class.java,
                String::class.java,
                classLoader.loadClass("com.vivo.connbase.connectcenter.ICallbackResult"),
            ).invoke(api, mac, propJson, null)
        }
    }

    private fun NoiseMode.toOptionKey(): String = when (this) {
        NoiseMode.ANC,
        NoiseMode.ANC_DEEP,
        NoiseMode.ANC_MEDIUM,
        NoiseMode.ANC_LIGHT,
        NoiseMode.WIND,
        -> "key_noice_reduction"
        NoiseMode.ANC_ADAPTIVE -> "key_auto"
        NoiseMode.TRANSPARENCY -> "key_transparent"
        NoiseMode.OFF -> "key_close"
    }

    private fun registerReceivers(context: Context) {
        val btFilter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        context.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val device = intent.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java,
                    ) ?: return
                    val address = device.address ?: return
                    val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                    when (intent.action) {
                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            finishDisconnect(device)
                        }
                        else -> {
                            val profile = if (intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
                                AudioProfile.A2DP
                            } else {
                                AudioProfile.HEADSET
                            }
                            when (state) {
                                BluetoothProfile.STATE_CONNECTED -> {
                                    disconnectChecks.remove(address)?.let(mainHandler::removeCallbacks)
                                    noteConnected(device, address, profile)
                                }
                                BluetoothProfile.STATE_DISCONNECTED -> {
                                    audioProfiles.update(address, profile, connected = false)
                                    if (audioProfiles.bothDisconnected(address)) {
                                        finishDisconnect(device)
                                    } else if (!audioProfiles.hasConnectedProfile(address)) {
                                        val other = if (profile == AudioProfile.A2DP) AudioProfile.HEADSET else AudioProfile.A2DP
                                        verifyRemainingProfile(ctx, device, other)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            btFilter,
            Context.RECEIVER_EXPORTED,
        )

    }

    private fun handleControl(context: Context, request: Bundle): Boolean {
        val mac = request.getString("mac")
        if (mac == null) {
            mainHandler.post {
                if (request.getBoolean("request_logs")) HookLogBridge.replayToApp()
                if (request.containsKey("verbose_log")) {
                    OriginDeviceSessionManager.verboseProtocolLogging = request.getBoolean("verbose_log")
                }
                if (request.containsKey("retain_case_battery")) {
                    OriginDeviceSessionManager.retainCaseBattery = request.getBoolean("retain_case_battery")
                }
                if (request.getBoolean("request_state")) {
                    if (OriginDeviceSessionManager.activeDevices.value.isEmpty()) scanConnectedProfiles(context)
                    OriginDeviceSessionManager.activeDevices.value.forEach(::publishState)
                }
            }
            return true
        }
        val feedback = request.getParcelable("feedback", ResultReceiver::class.java)
        request.getString("noise_mode")?.let { modeName ->
            val mode = runCatching { NoiseMode.valueOf(modeName) }.getOrNull() ?: return false
            return submit(mac, ControlRequest.SetNoiseMode(mode), feedback)
        }
        if (request.containsKey("find_buds")) return setRinging(mac, request.getBoolean("find_buds"), feedback)
        val code = request.getInt("feature_code", -1)
        if (code >= 0) {
            return submit(mac, ControlRequest.SetFeatureToggle(code, request.getBoolean("feature_enabled")), feedback)
        }
        val preset = request.getInt("eq_preset", -1)
        return preset >= 0 && submit(mac, ControlRequest.SetEqPreset(preset), feedback)
    }

    private fun submit(
        mac: String,
        request: ControlRequest,
        feedback: ResultReceiver? = null,
        onWritten: (Boolean) -> Unit = {},
    ): Boolean {
        val result = OriginDeviceSessionManager.sendRequest(mac, request) { written ->
            if (!written) HookLogBridge.log(module, Log.WARN, TAG, "Control not written: $request", "BT")
            feedback?.send((if (written) ControlDispatch.WRITTEN else ControlDispatch.FAILED).ordinal, null)
            onWritten(written)
        }
        feedback?.send(result.ordinal, null)
        val accepted = result == ControlDispatch.QUEUED || result == ControlDispatch.WAITING
        if (!accepted) {
            HookLogBridge.log(module, Log.INFO, TAG, "Control declined: $request ($result)", "BT")
        }
        return accepted
    }

    private fun setRinging(mac: String, ringing: Boolean, feedback: ResultReceiver? = null): Boolean =
        submit(mac, ControlRequest.SetFindBuds(ringing), feedback) { written ->
            if (written) {
                ringingStates[mac] = ringing
                reportPropertyChange(
                    mac, "vdfs_find_earphone", "查找耳机",
                    if (ringing) "key_start_ring" else "key_stop_ring",
                )
                OriginDeviceSessionManager.activeDevices.value[mac]?.let { publishState(mac, it) }
            }
        }

    private fun scanConnectedProfiles(context: Context) {
        for (profile in AudioProfile.entries) {
            withProfile(context, profile.androidId()) { proxy ->
                for (device in proxy.connectedDevices) {
                    val address = device.address ?: continue
                    disconnectChecks.remove(address)?.let(mainHandler::removeCallbacks)
                    noteConnected(device, address, profile)
                }
            }
        }
    }

    private fun noteConnected(device: BluetoothDevice, address: String, profile: AudioProfile) {
        val first = audioProfiles.update(address, profile, connected = true)
        if (first || !OriginDeviceSessionManager.activeDevices.value.containsKey(address)) {
            OriginDeviceSessionManager.onDeviceConnected(device)
        }
    }

    private fun verifyRemainingProfile(context: Context, device: BluetoothDevice, profile: AudioProfile) {
        val address = device.address ?: return
        if (!OriginDeviceSessionManager.activeDevices.value.containsKey(address)) return
        if (disconnectChecks.containsKey(address)) return
        val timeout = Runnable {
            disconnectChecks.remove(address)
            module.log(Log.DEBUG, TAG, "Audio profile state still unknown for $address")
        }
        disconnectChecks[address] = timeout
        mainHandler.postDelayed(timeout, PROFILE_CHECK_TIMEOUT_MS)
        withProfile(context, profile.androidId()) { proxy ->
            if (disconnectChecks[address] !== timeout) return@withProfile
            val state = proxy.getConnectionState(device)
            disconnectChecks.remove(address)
            mainHandler.removeCallbacks(timeout)
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> audioProfiles.update(address, profile, connected = true)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    audioProfiles.update(address, profile, connected = false)
                    if (audioProfiles.bothDisconnected(address)) finishDisconnect(device)
                }
            }
        }
    }

    private fun AudioProfile.androidId(): Int =
        if (this == AudioProfile.A2DP) BluetoothProfile.A2DP else BluetoothProfile.HEADSET

    private fun withProfile(context: Context, profile: Int, use: (BluetoothProfile) -> Unit) {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        adapter.getProfileProxy(
            context,
            object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    mainHandler.post {
                        try {
                            use(proxy)
                        } catch (error: RuntimeException) {
                            module.log(Log.WARN, TAG, "Unable to inspect audio profile $profile", error)
                        } finally {
                            adapter.closeProfileProxy(profile, proxy)
                        }
                    }
                }

                override fun onServiceDisconnected(profile: Int) = Unit
            },
            profile,
        )
    }

    private fun finishDisconnect(device: BluetoothDevice) {
        val address = device.address ?: return
        audioProfiles.remove(address)
        ringingStates.remove(address)
        disconnectChecks.remove(address)?.let(mainHandler::removeCallbacks)
        if (OriginDeviceSessionManager.activeDevices.value.containsKey(address)) {
            OriginDeviceSessionManager.onDeviceDisconnected(address)
            removeFromVivoBatteryHelper(device)
        }
    }

    private fun publishState(mac: String, state: ActiveDeviceSessionState) {
        val battery = state.snapshot.get<BatteryFeatureState>()?.battery
        val mode = state.snapshot.get<NoiseModeFeatureState>()?.mode
        val firmware = state.snapshot.get<FirmwareFeatureState>()?.version
        val eqPreset = state.snapshot.get<EqPresetFeatureState>()?.presetId
        val toggles = state.snapshot.get<OppoTogglesFeatureState>()?.toggles
        OriginPodsIpc.publishState(Bundle().apply {
            putString("mac", mac)
            putString("name", state.identity.deviceName ?: mac)
            putString("adapter_id", state.adapter.id)
            putString("adapter_name", state.adapter.displayName)
            putBoolean("handshake_ready", state.handshakeAccepted)
            putBoolean("control_ready", state.controlReady)
            putBoolean("supports_find", state.adapter.supportsFindBuds)
            putBoolean("supports_eq", state.adapter.supportsEqualizer)
            putIntArray("supported_toggle_codes", state.adapter.supportedToggleCodes.toIntArray())
            if (battery != null) {
                putInt("left", battery.left.percent ?: -1)
                putInt("right", battery.right.percent ?: -1)
                putInt("box", battery.case.percent ?: -1)
                putBoolean("box_cached", state.caseBatteryCached)
                var charging = 0
                if (battery.left.charging) charging = charging or 1
                if (battery.right.charging) charging = charging or 2
                if (battery.case.charging) charging = charging or 4
                putInt("charging_state", charging)
            }
            if (mode != null) putString("noise_mode", mode.name)
            if (firmware != null) putString("firmware", firmware)
            if (eqPreset != null) putInt("eq_preset", eqPreset)
            putBoolean("ringing", ringingStates[mac] ?: false)
            if (toggles != null) {
                putIntArray("toggles_keys", toggles.keys.toIntArray())
                putBooleanArray("toggles_vals", toggles.values.toBooleanArray())
            }
        })
    }

    private fun publishDisconnected(mac: String) {
        ringingStates.remove(mac)
        OriginPodsIpc.publishState(Bundle().apply {
            putString("mac", mac)
            putBoolean("disconnected", true)
        })
    }

    private fun pushToVivoBatteryHelper(mac: String, state: ActiveDeviceSessionState) {
        val battery = state.snapshot.get<BatteryFeatureState>()?.battery ?: return
        runCatching {
            val helperClass = classLoader.loadClass("com.android.bluetooth.vivo.VivoBatteryHelper")
            val helper = helperClass.getMethod("getInstance").invoke(null) ?: return
            val adapter = BluetoothManager::class.java
                .let { helperClass.getDeclaredField("mBluetoothAdapter").apply { isAccessible = true }.get(helper) as? android.bluetooth.BluetoothAdapter }
                ?: android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                ?: return
            val device = adapter.getRemoteDevice(mac)

            val mapField = helperClass.getDeclaredField("mDeviceBatteryRecordMap").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val map = mapField.get(helper) as? MutableMap<BluetoothDevice, Any> ?: return

            val recordClass = classLoader.loadClass("com.android.bluetooth.vivo.VivoBatteryHelper\$DeviceBatteryRecord")
            var record = map[device]
            if (record == null) {
                val ctor = recordClass.getDeclaredConstructor(helperClass, BluetoothDevice::class.java)
                    .apply { isAccessible = true }
                record = ctor.newInstance(helper, device)
                map[device] = record
            }

            fun setIntField(name: String, value: Int) {
                recordClass.getDeclaredField(name).apply { isAccessible = true }.setInt(record, value)
            }
            if (battery != null) {
                var cs = 0
                if (battery.left.charging) cs = cs or 1
                if (battery.right.charging) cs = cs or 2
                if (battery.case.charging) cs = cs or 4

                setIntField("mLeftBattery", battery.left.percent ?: -1)
                setIntField("mRightBattery", battery.right.percent ?: -1)
                setIntField("mCaseBattery", battery.case.percent ?: -1)
                setIntField("mChargeStatus", cs)
            }
            setIntField("mWearType", 2)
            setIntField("mInEarStatus", -1)

            val connector = helperClass.getDeclaredField("mConnbaseConnector").apply { isAccessible = true }.get(helper)
                ?: return
            val connectorClass = connector.javaClass
            val isSupported = connectorClass.getDeclaredField("isAirpodsSupported")
                .apply { isAccessible = true }.getBoolean(connector)
            val api = connectorClass.getDeclaredField("mConnectCenterApi")
                .apply { isAccessible = true }.get(connector)
            val isBindField = recordClass.getDeclaredField("mIsBind").apply { isAccessible = true }
            val alreadyBound = isBindField.getBoolean(record)
            if (!alreadyBound) {
                connectorClass.getMethod("bindDevice", BluetoothDevice::class.java).invoke(connector, device)
                isBindField.setBoolean(record, true)
                module.log(Log.INFO, TAG, "VivoBatteryHelper.bindDevice($mac) supported=$isSupported api=${api != null}")
            }
            connectorClass.getMethod(
                "reportDeviceStatus",
                BluetoothDevice::class.java,
                Boolean::class.javaPrimitiveType,
            ).invoke(connector, device, true)

            state.snapshot.get<NoiseModeFeatureState>()?.mode?.let { mode ->
                val propJson = org.json.JSONObject().apply {
                    put(
                        "propertyChange",
                        org.json.JSONObject().apply {
                            put("property", "twsconn_noice_reduction")
                            put("propertyName", "降噪控制")
                            put("option", mode.toOptionKey())
                        },
                    )
                }.toString()
                api?.javaClass?.getMethod(
                    "reportBusinessInfo",
                    String::class.java,
                    String::class.java,
                    classLoader.loadClass("com.vivo.connbase.connectcenter.ICallbackResult"),
                )?.invoke(api, mac, propJson, null)
            }
            module.log(Log.INFO, TAG, "VivoBatteryHelper.reportDeviceStatus($mac, true) supported=$isSupported")
        }.onFailure { err ->
            module.log(Log.WARN, TAG, "pushToVivoBatteryHelper failed: ${err.message}")
        }
    }

    private fun removeFromVivoBatteryHelper(device: BluetoothDevice) {
        runCatching {
            val helperClass = classLoader.loadClass("com.android.bluetooth.vivo.VivoBatteryHelper")
            val helper = helperClass.getMethod("getInstance").invoke(null) ?: return
            val mapField = helperClass.getDeclaredField("mDeviceBatteryRecordMap").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val map = mapField.get(helper) as? MutableMap<BluetoothDevice, Any>
            map?.remove(device)
            val connector = helperClass.getDeclaredField("mConnbaseConnector").apply { isAccessible = true }.get(helper)
                ?: return
            connector.javaClass.getMethod(
                "reportDeviceStatus",
                BluetoothDevice::class.java,
                Boolean::class.javaPrimitiveType,
            ).invoke(connector, device, false)
        }
    }

    companion object {
        private const val TAG = "OriginPods.BT"
        private const val PROFILE_CHECK_TIMEOUT_MS = 1_500L
        private const val KEEPALIVE_INTERVAL_MS = 45_000L
    }
}
