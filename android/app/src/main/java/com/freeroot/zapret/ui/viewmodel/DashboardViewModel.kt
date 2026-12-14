package com.freeroot.zapret.ui.viewmodel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.repository.AppConfigRepository
import com.freeroot.zapret.data.repository.ConnectionProfileRepository
import com.freeroot.zapret.data.repository.ConnectionStateRepository
import com.freeroot.zapret.service.ZapretVpnService
import com.freeroot.zapret.data.local.NetworkProfiles
import com.freeroot.zapret.engine.dpi.SmartDnsTester
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class DashboardViewModel(
    private val connectionStateRepository: ConnectionStateRepository,
    private val profileRepository: ConnectionProfileRepository,
    private val appConfigRepository: AppConfigRepository
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = connectionStateRepository.state

    val connectionMode: StateFlow<ConnectionMode> = appConfigRepository.activeConnectionMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ConnectionMode.VPN_WITH_ZAPRET)

    val allProfiles: StateFlow<List<ConnectionProfile>> = profileRepository.getAllProfiles()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val tgWsPort: StateFlow<Int> = appConfigRepository.tgWsPort
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1080)

    val tgWsMtprotoPort: StateFlow<Int> = appConfigRepository.tgWsMtprotoPort
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1088)

    val tgListenIp: StateFlow<String> = appConfigRepository.tgWsListenIp
        .stateIn(viewModelScope, SharingStarted.Eagerly, "127.0.0.1")

    val tgWsAutoSelect: StateFlow<Boolean> = appConfigRepository.tgWsAutoSelect
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val tgWsSelectedRelay: StateFlow<String> = appConfigRepository.tgWsSelectedRelay
        .stateIn(viewModelScope, SharingStarted.Eagerly, "virkgj.co.uk")

    val tgWsSecret: StateFlow<String> = appConfigRepository.tgWsSecret
        .stateIn(viewModelScope, SharingStarted.Eagerly, "dd00000000000000000000000000000000")

    val primaryDns: StateFlow<String> = appConfigRepository.primaryDns
        .stateIn(viewModelScope, SharingStarted.Eagerly, "9.9.9.9")

    private val _activeProfile = MutableStateFlow<ConnectionProfile?>(null)
    val activeProfile: StateFlow<ConnectionProfile?> = _activeProfile.asStateFlow()

    private val _pingMs = MutableStateFlow<Int?>(null)
    val pingMs: StateFlow<Int?> = _pingMs.asStateFlow()

    private val _uptimeSeconds = MutableStateFlow(0L)
    val uptimeSeconds: StateFlow<Long> = _uptimeSeconds.asStateFlow()

    private val _trafficStats = MutableStateFlow(Pair(0L, 0L)) // Sent, Received
    val trafficStats: StateFlow<Pair<Long, Long>> = _trafficStats.asStateFlow()

    private var statsTimerJob: Job? = null
    private var connectionCheck: Job? = null

    private data class ConnectionSettings(val mode: ConnectionMode, val dns: List<String>)

    init {
        // Синхронизируем активный профиль с AppConfigRepository
        viewModelScope.launch {
            combine(
                profileRepository.getAllProfiles(),
                appConfigRepository.activeProfileId
            ) { profiles, activeId ->
                if (profiles.isEmpty()) {
                    createDefaultProfileIfEmpty()
                    null
                } else {
                    val found = profiles.find { it.id == activeId } ?: profiles.firstOrNull { it.isDefault } ?: profiles.first()
                    found
                }
            }.collect { profile ->
                _activeProfile.value = profile
            }
        }

        // Отслеживаем статус подключения для обновления статистики
        viewModelScope.launch {
            connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Connected -> {
                        _trafficStats.value = Pair(state.bytesSent, state.bytesReceived)
                        if (statsTimerJob?.isActive != true) {
                            startStatsTimer(state.connectedAtMs)
                        }
                    }
                    else -> {
                        stopStatsTimer()
                    }
                }
            }
        }
    }

    private suspend fun createDefaultProfileIfEmpty() {
        val defaultProfile = ConnectionProfile(
            id = "default_combined_1",
            name = "Основной Zapret + VPN",
            mode = ConnectionMode.VPN_WITH_ZAPRET,
            isDefault = true
        )
        profileRepository.saveProfile(defaultProfile)
        appConfigRepository.setActiveProfileId(defaultProfile.id)
    }

    fun selectConnectionMode(mode: ConnectionMode, context: Context? = null) {
        connectionCheck?.cancel()
        viewModelScope.launch {
            appConfigRepository.setActiveConnectionMode(mode)
            _activeProfile.value?.let { current ->
                val updated = current.copy(mode = mode)
                profileRepository.saveProfile(updated)
            }
            if (context != null) {
                val currentState = connectionState.value
                if (currentState is ConnectionState.Connected || currentState is ConnectionState.Connecting) {
                    ZapretVpnService.updateConnectionMode(context, mode)
                }
            }
        }
    }

    fun selectProfile(profileId: String) {
        connectionCheck?.cancel()
        viewModelScope.launch {
            appConfigRepository.setActiveProfileId(profileId)
            profileRepository.setDefaultProfile(profileId)
        }
    }

    /**
     * Запускает или останавливает сервис VPN в зависимости от текущего состояния.
     * Возвращает Intent подготовщика VPN (VpnService.prepare), если требуется разрешение пользователя.
     */
    fun toggleConnection(context: Context, onRequireVpnPermission: (android.content.Intent) -> Unit) {
        val currentState = connectionState.value
        if (currentState is ConnectionState.Connected || currentState is ConnectionState.Connecting) {
            connectionCheck?.cancel()
            ZapretVpnService.stopService(context)
        } else {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                onRequireVpnPermission(prepareIntent)
            } else {
                startVpn(context)
            }
        }
    }

    fun startVpn(context: Context) {
        if (connectionCheck?.isActive == true) return
        connectionCheck = viewModelScope.launch {
            val active = activeProfile.value
            val settings = ConnectionSettings(appConfigRepository.activeConnectionMode.first(), appConfigRepository.dnsOverride.first())
            val networkProfile = NetworkProfiles(context).activeId
            val key = "$networkProfile/${active?.id.orEmpty()}"
            val snapshots = context.getSharedPreferences("working_connections", Context.MODE_PRIVATE)
            val previous = snapshots.getString("$key/mode", null)?.let { saved ->
                ConnectionMode.entries.firstOrNull { it.name == saved }?.let { mode ->
                    ConnectionSettings(mode, snapshots.getString("$key/dns", "").orEmpty().split('\n').filter(String::isNotBlank))
                }
            }
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val originalNetwork = manager.activeNetwork
            val tester = SmartDnsTester()
            val shouldCheck = active != null && settings.mode != ConnectionMode.TG_WS_PROXY_ONLY &&
                appConfigRepository.splitTunnelMode.first() == com.freeroot.zapret.data.model.SplitTunnelMode.ALL_APPS
            val wasOnline = shouldCheck && previous != null && previous != settings && originalNetwork != null &&
                manager.getNetworkCapabilities(originalNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false &&
                tester.hasInternet()
            val startedAt = System.currentTimeMillis()
            val initialState = connectionState.value
            ZapretVpnService.startService(context, active?.id, settings.mode)
            if (!shouldCheck) return@launch
            // Allow normal tunnel startup time and ignore a connection cancelled by the user.
            val state = withTimeoutOrNull(75000) {
                connectionState.first { it is ConnectionState.Error && it !== initialState ||
                    it is ConnectionState.Connected && it.connectedAtMs >= startedAt }
            } ?: return@launch
            val connected = state is ConnectionState.Connected
            if (!connected && state !is ConnectionState.Error) return@launch
            if (connected) delay(1500)
            val online = connected && (tester.hasInternet() || run { delay(1000); tester.hasInternet() })
            if (NetworkProfiles(context).activeId != networkProfile || activeProfile.value?.id != active?.id ||
                appConfigRepository.activeConnectionMode.first() != settings.mode ||
                appConfigRepository.dnsOverride.first() != settings.dns) return@launch
            if (online && connectionState.value is ConnectionState.Connected) {
                snapshots.edit().putString("$key/mode", settings.mode.name)
                    .putString("$key/dns", settings.dns.joinToString("\n")).apply()
            } else if (wasOnline && previous != null && manager.getNetworkCapabilities(originalNetwork) != null) {
                if (connectionState.value is ConnectionState.Connected) {
                    ZapretVpnService.stopService(context)
                    withTimeoutOrNull(8000) { connectionState.first { it is ConnectionState.Disconnected } } ?: return@launch
                } else if (connectionState.value !is ConnectionState.Error) return@launch
                appConfigRepository.setActiveConnectionMode(previous.mode)
                appConfigRepository.setDnsServers(previous.dns.getOrElse(0) { "" }, previous.dns.getOrElse(1) { "" })
                active?.let { profileRepository.saveProfile(it.copy(mode = previous.mode)) }
                delay(350)
                Toast.makeText(context, "Прежние настройки подключения восстановлены", Toast.LENGTH_SHORT).show()
                ZapretVpnService.startService(context, active?.id, previous.mode)
            }
        }
    }

    private fun startStatsTimer(connectedAtMs: Long) {
        statsTimerJob?.cancel()
        statsTimerJob = viewModelScope.launch {
            while (true) {
                val durationMs = System.currentTimeMillis() - connectedAtMs
                _uptimeSeconds.value = (durationMs / 1000).coerceAtLeast(0)

                _pingMs.value = measureRealPing()

                delay(1000)
            }
        }
    }

    private suspend fun measureRealPing(): Int = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val start = System.nanoTime()
            java.net.Socket().use { socket ->
                com.freeroot.zapret.service.ZapretVpnService.protectSocket(socket)
                socket.connect(java.net.InetSocketAddress("1.1.1.1", 53), 1500)
            }
            ((System.nanoTime() - start) / 1_000_000).toInt()
        } catch (_: Exception) {
            try {
                val start = System.nanoTime()
                java.net.Socket().use { socket ->
                    com.freeroot.zapret.service.ZapretVpnService.protectSocket(socket)
                    socket.connect(java.net.InetSocketAddress("8.8.8.8", 53), 1500)
                }
                ((System.nanoTime() - start) / 1_000_000).toInt()
            } catch (_: Exception) {
                -1
            }
        }
    }

    private fun stopStatsTimer() {
        statsTimerJob?.cancel()
        statsTimerJob = null
        _uptimeSeconds.value = 0L
        _pingMs.value = null
        _trafficStats.value = Pair(0L, 0L)
    }
}
