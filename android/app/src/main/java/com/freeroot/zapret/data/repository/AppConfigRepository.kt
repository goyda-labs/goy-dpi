package com.freeroot.zapret.data.repository

import android.content.Context
import android.content.Intent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.preferencesDataStoreFile
import com.freeroot.zapret.data.local.NetworkProfiles
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.SplitTunnelMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "zapret_app_config")

enum class AppThemeMode {
    SYSTEM,
    LIGHT,
    DARK
}

interface AppConfigRepository {
    val activeProfileId: Flow<String?>
    val activeConnectionMode: Flow<ConnectionMode>
    val autoConnectOnBoot: Flow<Boolean>
    val themeMode: Flow<AppThemeMode>
    val backgroundServiceEnabled: Flow<Boolean>
    val tgWsPort: Flow<Int>
    val tgWsMtprotoPort: Flow<Int>
    val tgWsListenIp: Flow<String>
    val tgWsAutoSelect: Flow<Boolean>
    val tgWsSelectedRelay: Flow<String>
    val tgWsSecret: Flow<String>
    val tgWsTargetServer: Flow<String>
    val tgWsHostHeader: Flow<String>

    val splitTunnelMode: Flow<SplitTunnelMode>
    val selectedPackages: Flow<Set<String>>

    val connectTimeoutMs: Flow<Int>
    val readTimeoutMs: Flow<Int>
    val keepAliveSeconds: Flow<Int>
    val autoReconnectOnNetworkSwitch: Flow<Boolean>
    val primaryDns: Flow<String>
    val secondaryDns: Flow<String>
    val dnsOverride: Flow<List<String>>

    suspend fun setActiveProfileId(id: String?)
    suspend fun setActiveConnectionMode(mode: ConnectionMode)
    suspend fun setAutoConnectOnBoot(enabled: Boolean)
    suspend fun setThemeMode(mode: AppThemeMode)
    suspend fun setBackgroundServiceEnabled(enabled: Boolean)
    suspend fun setTgWsProxySettings(port: Int, targetServer: String, hostHeader: String)
    suspend fun setTgWsProxyFullSettings(
        port: Int,
        mtprotoPort: Int,
        listenIp: String,
        isAutoSelect: Boolean,
        selectedRelay: String,
        secret: String,
        hostHeader: String = "discord.com"
    )

    suspend fun setSplitTunnelMode(mode: SplitTunnelMode)
    suspend fun setSelectedPackages(packages: Set<String>)
    suspend fun togglePackageSelected(packageName: String)

    suspend fun setNetworkTimeouts(connectTimeout: Int, readTimeout: Int, keepAlive: Int, autoReconnect: Boolean)
    suspend fun setDnsServers(primary: String, secondary: String)
}

class AppConfigRepositoryImpl(
    private val context: Context,
    private val connectionStateRepository: ConnectionStateRepository,
    private val networkProfileId: String
) : AppConfigRepository {

    private val profileStore = if (networkProfileId == NetworkProfiles.HOME) context.dataStore
        else getProfileStore(context.applicationContext, networkProfileId)

    private companion object {
        val stores = mutableMapOf<String, DataStore<Preferences>>()

        @Synchronized
        fun getProfileStore(app: Context, id: String): DataStore<Preferences> =
            stores.getOrPut(id) {
                val file = app.preferencesDataStoreFile("zapret_app_config_$id")
                PreferenceDataStoreFactory.create { file }
            }
    }

    private fun notifyConfigUpdated() {
        if (networkProfileId != NetworkProfiles(context).activeId) return
        if (connectionStateRepository.state.value.status == com.freeroot.zapret.data.model.ConnectionStatus.CONNECTED) {
            val intent = Intent(context, Class.forName("com.freeroot.zapret.service.ZapretVpnService")).apply {
                action = "com.freeroot.zapret.ACTION_UPDATE_CONFIG"
            }
            context.startService(intent)
        }
    }

    private object PreferencesKeys {
        val ACTIVE_PROFILE_ID = stringPreferencesKey("active_profile_id")
        val ACTIVE_CONNECTION_MODE = stringPreferencesKey("active_connection_mode")
        val AUTO_CONNECT_ON_BOOT = booleanPreferencesKey("auto_connect_on_boot")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val BACKGROUND_SERVICE_ENABLED = booleanPreferencesKey("background_service_enabled")
        val TG_WS_PORT = intPreferencesKey("tg_ws_port")
        val TG_WS_MTPROTO_PORT = intPreferencesKey("tg_ws_mtproto_port")
        val TG_WS_LISTEN_IP = stringPreferencesKey("tg_ws_listen_ip")
        val TG_WS_AUTO_SELECT = booleanPreferencesKey("tg_ws_auto_select")
        val TG_WS_SELECTED_RELAY = stringPreferencesKey("tg_ws_selected_relay")
        val TG_WS_SECRET = stringPreferencesKey("tg_ws_secret")
        val TG_WS_TARGET_SERVER = stringPreferencesKey("tg_ws_target_server")
        val TG_WS_HOST_HEADER = stringPreferencesKey("tg_ws_host_header")

        val SPLIT_TUNNEL_MODE = stringPreferencesKey("split_tunnel_mode")
        val SELECTED_PACKAGES = stringSetPreferencesKey("selected_packages")

        val CONNECT_TIMEOUT_MS = intPreferencesKey("connect_timeout_ms")
        val READ_TIMEOUT_MS = intPreferencesKey("read_timeout_ms")
        val KEEP_ALIVE_SECONDS = intPreferencesKey("keep_alive_seconds")
        val AUTO_RECONNECT_NETWORK_SWITCH = booleanPreferencesKey("auto_reconnect_network_switch")
        val PRIMARY_DNS = stringPreferencesKey("primary_dns")
        val SECONDARY_DNS = stringPreferencesKey("secondary_dns")
    }

    override val activeProfileId: Flow<String?> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.ACTIVE_PROFILE_ID]
    }

    override val activeConnectionMode: Flow<ConnectionMode> = profileStore.data.map { preferences ->
        val modeName = preferences[PreferencesKeys.ACTIVE_CONNECTION_MODE]
        if (modeName != null) {
            try {
                ConnectionMode.valueOf(modeName)
            } catch (e: Exception) {
                ConnectionMode.VPN_ONLY
            }
        } else {
            ConnectionMode.VPN_ONLY
        }
    }

    override val autoConnectOnBoot: Flow<Boolean> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.AUTO_CONNECT_ON_BOOT] ?: false
    }

    override val themeMode: Flow<AppThemeMode> = context.dataStore.data.map { preferences ->
        val name = preferences[PreferencesKeys.THEME_MODE]
        if (name != null) {
            try {
                AppThemeMode.valueOf(name)
            } catch (_: Exception) {
                AppThemeMode.SYSTEM
            }
        } else {
            AppThemeMode.SYSTEM
        }
    }

    override val backgroundServiceEnabled: Flow<Boolean> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.BACKGROUND_SERVICE_ENABLED] ?: true
    }

    override val tgWsPort: Flow<Int> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_PORT] ?: 1080
    }

    override val tgWsMtprotoPort: Flow<Int> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_MTPROTO_PORT] ?: 1088
    }

    override val tgWsListenIp: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_LISTEN_IP] ?: "127.0.0.1"
    }

    override val tgWsAutoSelect: Flow<Boolean> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_AUTO_SELECT] ?: true
    }

    override val tgWsSelectedRelay: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_SELECTED_RELAY] ?: "virkgj.co.uk"
    }

    override val tgWsSecret: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_SECRET] ?: "dd00000000000000000000000000000000"
    }

    override val tgWsTargetServer: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_TARGET_SERVER] ?: "wss://virkgj.co.uk/ws"
    }

    override val tgWsHostHeader: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.TG_WS_HOST_HEADER] ?: "discord.com"
    }

    override val splitTunnelMode: Flow<SplitTunnelMode> = profileStore.data.map { preferences ->
        val name = preferences[PreferencesKeys.SPLIT_TUNNEL_MODE]
        if (name != null) {
            try { SplitTunnelMode.valueOf(name) } catch (_: Exception) { SplitTunnelMode.ALL_APPS }
        } else {
            SplitTunnelMode.ALL_APPS
        }
    }

    override val selectedPackages: Flow<Set<String>> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.SELECTED_PACKAGES] ?: emptySet()
    }

    override val connectTimeoutMs: Flow<Int> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.CONNECT_TIMEOUT_MS] ?: 5000
    }

    override val readTimeoutMs: Flow<Int> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.READ_TIMEOUT_MS] ?: 10000
    }

    override val keepAliveSeconds: Flow<Int> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.KEEP_ALIVE_SECONDS] ?: 15
    }

    override val autoReconnectOnNetworkSwitch: Flow<Boolean> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.AUTO_RECONNECT_NETWORK_SWITCH] ?: true
    }

    override val primaryDns: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.PRIMARY_DNS] ?: "9.9.9.9"
    }

    override val secondaryDns: Flow<String> = profileStore.data.map { preferences ->
        preferences[PreferencesKeys.SECONDARY_DNS] ?: "149.112.112.112"
    }

    override val dnsOverride: Flow<List<String>> = profileStore.data.map { preferences ->
        listOfNotNull(preferences[PreferencesKeys.PRIMARY_DNS], preferences[PreferencesKeys.SECONDARY_DNS])
            .map(String::trim).filter(String::isNotEmpty).distinct()
    }

    override suspend fun setActiveProfileId(id: String?) {
        profileStore.edit { preferences ->
            if (id == null) {
                preferences.remove(PreferencesKeys.ACTIVE_PROFILE_ID)
            } else {
                preferences[PreferencesKeys.ACTIVE_PROFILE_ID] = id
            }
        }
    }

    override suspend fun setActiveConnectionMode(mode: ConnectionMode) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.ACTIVE_CONNECTION_MODE] = mode.name
        }
        notifyConfigUpdated()
    }

    override suspend fun setAutoConnectOnBoot(enabled: Boolean) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_CONNECT_ON_BOOT] = enabled
        }
    }

    override suspend fun setThemeMode(mode: AppThemeMode) {
        context.dataStore.edit { preferences ->
            preferences[PreferencesKeys.THEME_MODE] = mode.name
        }
    }

    override suspend fun setBackgroundServiceEnabled(enabled: Boolean) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.BACKGROUND_SERVICE_ENABLED] = enabled
        }
    }

    override suspend fun setTgWsProxySettings(port: Int, targetServer: String, hostHeader: String) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.TG_WS_PORT] = port
            preferences[PreferencesKeys.TG_WS_TARGET_SERVER] = targetServer
            preferences[PreferencesKeys.TG_WS_HOST_HEADER] = hostHeader
        }
    }

    override suspend fun setTgWsProxyFullSettings(
        port: Int,
        mtprotoPort: Int,
        listenIp: String,
        isAutoSelect: Boolean,
        selectedRelay: String,
        secret: String,
        hostHeader: String
    ) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.TG_WS_PORT] = port
            preferences[PreferencesKeys.TG_WS_MTPROTO_PORT] = mtprotoPort
            preferences[PreferencesKeys.TG_WS_LISTEN_IP] = listenIp
            preferences[PreferencesKeys.TG_WS_AUTO_SELECT] = isAutoSelect
            preferences[PreferencesKeys.TG_WS_SELECTED_RELAY] = selectedRelay
            preferences[PreferencesKeys.TG_WS_SECRET] = secret
            preferences[PreferencesKeys.TG_WS_HOST_HEADER] = hostHeader
            preferences[PreferencesKeys.TG_WS_TARGET_SERVER] = "wss://$selectedRelay/ws"
        }
        notifyConfigUpdated()
    }

    override suspend fun setSplitTunnelMode(mode: SplitTunnelMode) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.SPLIT_TUNNEL_MODE] = mode.name
        }
    }

    override suspend fun setSelectedPackages(packages: Set<String>) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.SELECTED_PACKAGES] = packages
        }
    }

    override suspend fun togglePackageSelected(packageName: String) {
        profileStore.edit { preferences ->
            val current = preferences[PreferencesKeys.SELECTED_PACKAGES] ?: emptySet()
            val updated = if (current.contains(packageName)) {
                current - packageName
            } else {
                current + packageName
            }
            preferences[PreferencesKeys.SELECTED_PACKAGES] = updated
        }
    }

    override suspend fun setNetworkTimeouts(connectTimeout: Int, readTimeout: Int, keepAlive: Int, autoReconnect: Boolean) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.CONNECT_TIMEOUT_MS] = connectTimeout
            preferences[PreferencesKeys.READ_TIMEOUT_MS] = readTimeout
            preferences[PreferencesKeys.KEEP_ALIVE_SECONDS] = keepAlive
            preferences[PreferencesKeys.AUTO_RECONNECT_NETWORK_SWITCH] = autoReconnect
        }
    }

    override suspend fun setDnsServers(primary: String, secondary: String) {
        profileStore.edit { preferences ->
            preferences[PreferencesKeys.PRIMARY_DNS] = primary
            preferences[PreferencesKeys.SECONDARY_DNS] = secondary
        }
        notifyConfigUpdated()
    }
}
