package com.originpods.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioProfilesTest {
    private val profiles = AudioProfiles()
    private val address = "00:11:22:33:44:55"

    @Test
    fun oneProfileDisconnectDoesNotEndAConnectionWithAnotherActiveProfile() {
        assertTrue(profiles.update(address, AudioProfile.A2DP, connected = true))
        assertFalse(profiles.update(address, AudioProfile.HEADSET, connected = true))
        profiles.update(address, AudioProfile.A2DP, connected = false)

        assertTrue(profiles.hasConnectedProfile(address))
        assertFalse(profiles.bothDisconnected(address))

        profiles.update(address, AudioProfile.HEADSET, connected = false)
        assertTrue(profiles.bothDisconnected(address))
        assertTrue(profiles.update(address, AudioProfile.HEADSET, connected = true))
    }

    @Test
    fun profileWithoutObservationsIsUnknownUntilProbed() {
        profiles.update(address, AudioProfile.A2DP, connected = false)
        assertFalse(profiles.hasConnectedProfile(address))
        assertFalse(profiles.bothDisconnected(address))

        profiles.update(address, AudioProfile.HEADSET, connected = false)
        assertTrue(profiles.bothDisconnected(address))
        profiles.remove(address)

        assertFalse(profiles.bothDisconnected(address))
    }
}
