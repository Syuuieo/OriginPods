package com.originpods.app.runtime.ipc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrokerCallerPolicyTest {
    @Test
    fun routesOnlyTheAppAndInstalledSystemPackages() {
        val systemPackages = mapOf(
            "com.android.bluetooth" to 1002,
            "com.vivo.connbase.connectcenter" to 10121,
            "com.android.vivo.tws.vivotws" to 10122,
        )
        val policy = BrokerCallerPolicy(10200, systemPackages::get)
        assertEquals(BrokerCaller.APP, policy.identify(10200))
        assertEquals(BrokerCaller.BLUETOOTH, policy.identify(1002))
        assertEquals(BrokerCaller.SYSTEM_UI, policy.identify(10121))
        assertEquals(BrokerCaller.SYSTEM_UI, policy.identify(10122))
        assertNull(policy.identify(10201))
    }

    @Test
    fun missingSystemPackagesDoNotGrantTheirUsualUids() {
        val policy = BrokerCallerPolicy(10200) { null }
        assertNull(policy.identify(1002))
        assertNull(policy.identify(1000))
    }
}
