package com.freeroot.zapret.ui.viewmodel

import android.content.Context
import android.net.VpnService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.repository.AppConfigRepository
import com.freeroot.zapret.data.repository.ConnectionProfileRepository
import com.freeroot.zapret.data.repository.ConnectionStateRepository
import com.freeroot.zapret.service.ZapretVpnService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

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

    private val _isCheckingQuickServices = MutableStateFlow(false)
    val isCheckingQuickServices: StateFlow<Boolean> = _isCheckingQuickServices.asStateFlow()

    private val _quickServices = MutableStateFlow<List<com.freeroot.zapret.engine.dpi.ServiceAccessResult>>(emptyList())
    val quickServices: StateFlow<List<com.freeroot.zapret.engine.dpi.ServiceAccessResult>> = _quickServices.asStateFlow()

    private var statsTimerJob: Job? = null

    init {
        refreshQuickServices()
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
                            refreshQuickServices()
                        }
                    }
                    else -> {
                        val wasConnected = statsTimerJob?.isActive == true
                        stopStatsTimer()
                        if (wasConnected) refreshQuickServices()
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
        val profileId = activeProfile.value?.id
        val mode = connectionMode.value
        ZapretVpnService.startService(context, profileId, mode)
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

    fun refreshQuickServices() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _isCheckingQuickServices.value = true
            try {
                val tester = com.freeroot.zapret.engine.dpi.SmartDnsTester()
                val targetNames = setOf("YouTube", "Discord", "Telegram", "ChatGPT")
                val results = tester.testAllServices().filter { it.serviceName in targetNames }
                _quickServices.value = results
            } catch (_: Exception) {}
            _isCheckingQuickServices.value = false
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
