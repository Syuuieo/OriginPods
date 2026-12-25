package com.originpods.app.runtime.ipc

internal enum class BrokerCaller {
    APP, BLUETOOTH, SYSTEM_UI,
}

internal class BrokerCallerPolicy(
    private val appUid: Int,
    private val systemPackageUid: (String) -> Int?,
) {
    fun identify(uid: Int): BrokerCaller? = when (uid) {
        appUid -> BrokerCaller.APP
        systemPackageUid("com.android.bluetooth") -> BrokerCaller.BLUETOOTH
        systemPackageUid("com.vivo.connbase.connectcenter"),
        systemPackageUid("com.android.vivo.tws.vivotws") -> BrokerCaller.SYSTEM_UI
        else -> null
    }
}
