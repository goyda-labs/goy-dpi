package com.freeroot.zapret.data.local

import android.content.Context
import java.util.UUID

internal data class NetworkProfile(val id: String, val name: String)

internal enum class ProfileNetwork(val title: String) {
    WIFI("Wi-Fi"), MOBILE("Мобильная сеть")
}

internal class NetworkProfiles(context: Context) {
    private val preferences = context.getSharedPreferences("network_profiles", Context.MODE_PRIVATE)

    val activeId: String
        get() = preferences.getString("active", null) ?: HOME

    fun all(): List<NetworkProfile> {
        val custom = preferences.all.keys.filter { it.startsWith("custom-") }.sorted()
        return (listOf(HOME, MOBILE) + custom).map { id ->
            NetworkProfile(id, preferences.getString(id, null) ?: defaultNames.getValue(id))
        }
    }

    fun create(name: String): String {
        val id = "custom-${UUID.randomUUID()}"
        preferences.edit().putString(id, name.trim()).apply()
        return id
    }

    fun rename(id: String, name: String) {
        preferences.edit().putString(id, name.trim()).apply()
    }

    fun activate(id: String) {
        preferences.edit().putString("active", id).apply()
    }

    var automatic: Boolean
        get() = preferences.getBoolean("automatic", false)
        set(value) { preferences.edit().putBoolean("automatic", value).apply() }

    fun assigned(network: ProfileNetwork): String =
        preferences.getString("network-" + network.name, null) ?: when (network) {
            ProfileNetwork.WIFI -> HOME
            ProfileNetwork.MOBILE -> MOBILE
        }

    fun assign(network: ProfileNetwork, id: String) {
        preferences.edit().putString("network-" + network.name, id).apply()
    }

    fun assignedWifi(ssid: String): String? = preferences.getString("wifi-$ssid", null)

    fun assignWifi(ssid: String, id: String?) {
        preferences.edit().putString("wifi-$ssid", id).apply()
    }

    companion object {
        const val HOME = "home"
        private const val MOBILE = "mobile"
        private val defaultNames = mapOf(HOME to "Домашний интернет", MOBILE to "Мобильный интернет")
    }
}
