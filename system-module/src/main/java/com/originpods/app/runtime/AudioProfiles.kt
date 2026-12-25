package com.originpods.app.runtime

internal enum class AudioProfile {
    A2DP, HEADSET,
}

internal class AudioProfiles {
    private val states = HashMap<String, MutableMap<AudioProfile, Boolean>>()

    fun update(address: String, profile: AudioProfile, connected: Boolean): Boolean {
        val profiles = states.getOrPut(address) { HashMap() }
        val firstConnection = connected && !profiles.containsValue(true)
        profiles[profile] = connected
        return firstConnection
    }

    fun hasConnectedProfile(address: String): Boolean =
        states[address]?.containsValue(true) == true

    fun bothDisconnected(address: String): Boolean {
        val profiles = states[address] ?: return false
        return profiles[AudioProfile.A2DP] == false && profiles[AudioProfile.HEADSET] == false
    }

    fun remove(address: String) {
        states.remove(address)
    }
}
