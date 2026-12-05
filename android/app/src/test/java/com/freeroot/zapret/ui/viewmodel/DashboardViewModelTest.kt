package com.freeroot.zapret.ui.viewmodel

import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.SplitTunnelMode
import com.freeroot.zapret.data.repository.AppConfigRepository
import com.freeroot.zapret.data.repository.AppThemeMode
import com.freeroot.zapret.data.repository.ConnectionProfileRepository
import com.freeroot.zapret.data.repository.ConnectionStateRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var connStateRepo: FakeConnectionStateRepository
    private lateinit var profileRepo: FakeConnectionProfileRepository
    private lateinit var appConfigRepo: FakeAppConfigRepository
    private lateinit var viewModel: DashboardViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        connStateRepo = FakeConnectionStateRepository()
        profileRepo = FakeConnectionProfileRepository()
        appConfigRepo = FakeAppConfigRepository()

        viewModel = DashboardViewModel(connStateRepo, profileRepo, appConfigRepo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testInitialConnectionStateIsDisconnected() = runTest {
        assertEquals(ConnectionState.Disconnected, viewModel.connectionState.value)
    }

    @Test
    fun testSelectConnectionModeUpdatesConfig() = runTest {
        viewModel.selectConnectionMode(ConnectionMode.TG_WS_PROXY_ONLY)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(ConnectionMode.TG_WS_PROXY_ONLY, appConfigRepo.activeConnectionModeValue)
    }
}

class FakeConnectionStateRepository : ConnectionStateRepository {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    override fun updateState(newState: ConnectionState) {
        _state.value = newState
    }
}

class FakeConnectionProfileRepository : ConnectionProfileRepository {
    private val profiles = MutableStateFlow<List<ConnectionProfile>>(emptyList())

    override fun getAllProfiles(): Flow<List<ConnectionProfile>> = profiles

    override fun getProfileById(id: String): Flow<ConnectionProfile?> =
        MutableStateFlow(profiles.value.find { it.id == id })

    override suspend fun getProfileByIdOneShot(id: String): ConnectionProfile? =
        profiles.value.find { it.id == id }

    override fun getDefaultProfile(): Flow<ConnectionProfile?> =
        MutableStateFlow(profiles.value.firstOrNull { it.isDefault })

    override suspend fun saveProfile(profile: ConnectionProfile) {
        val list = profiles.value.toMutableList()
        list.removeAll { it.id == profile.id }
        list.add(profile)
        profiles.value = list
    }

    override suspend fun setDefaultProfile(id: String) {
        profiles.value = profiles.value.map { it.copy(isDefault = it.id == id) }
    }

    override suspend fun deleteProfile(id: String) {
        profiles.value = profiles.value.filter { it.id != id }
    }

    override suspend fun deleteAllProfiles() {
        profiles.value = emptyList()
    }
}

class FakeAppConfigRepository : AppConfigRepository {
    override val dnsOverride = MutableStateFlow(emptyList<String>())
    private val activeProfileIdState = MutableStateFlow<String?>(null)
    private val modeState = MutableStateFlow(ConnectionMode.VPN_WITH_ZAPRET)
    private val autoConnectState = MutableStateFlow(false)
    private val themeModeState = MutableStateFlow(AppThemeMode.SYSTEM)
    private val backgroundWorkState = MutableStateFlow(true)
    private val tgPortState = MutableStateFlow(1080)
    private val tgMtPortState = MutableStateFlow(1088)
    private val tgListenIpState = MutableStateFlow("127.0.0.1")
    private val tgAutoSelectState = MutableStateFlow(true)
    private val tgSelectedRelayState = MutableStateFlow("virkgj.co.uk")
    private val tgSecretState = MutableStateFlow("dd00000000000000000000000000000000")
    private val tgTargetState = MutableStateFlow("wss://virkgj.co.uk/ws")
    private val tgHostState = MutableStateFlow("discord.com")

    private val splitTunnelModeState = MutableStateFlow(SplitTunnelMode.ALL_APPS)
    private val selectedPackagesState = MutableStateFlow<Set<String>>(emptySet())

    private val connectTimeoutMsState = MutableStateFlow(5000)
    private val readTimeoutMsState = MutableStateFlow(10000)
    private val keepAliveSecondsState = MutableStateFlow(15)
    private val autoReconnectState = MutableStateFlow(true)
    private val activeDnsState = MutableStateFlow("dns.comss.one")

    val activeConnectionModeValue get() = modeState.value

    override val activeProfileId: Flow<String?> = activeProfileIdState
    override val activeConnectionMode: Flow<ConnectionMode> = modeState
    override val autoConnectOnBoot: Flow<Boolean> = autoConnectState
    override val themeMode: Flow<AppThemeMode> = themeModeState
    override val backgroundServiceEnabled: Flow<Boolean> = backgroundWorkState
    override val tgWsPort: Flow<Int> = tgPortState
    override val tgWsMtprotoPort: Flow<Int> = tgMtPortState
    override val tgWsListenIp: Flow<String> = tgListenIpState
    override val tgWsAutoSelect: Flow<Boolean> = tgAutoSelectState
    override val tgWsSelectedRelay: Flow<String> = tgSelectedRelayState
    override val tgWsSecret: Flow<String> = tgSecretState
    override val tgWsTargetServer: Flow<String> = tgTargetState
    override val tgWsHostHeader: Flow<String> = tgHostState

    override val splitTunnelMode: Flow<SplitTunnelMode> = splitTunnelModeState
    override val selectedPackages: Flow<Set<String>> = selectedPackagesState
    override val connectTimeoutMs: Flow<Int> = connectTimeoutMsState
    override val readTimeoutMs: Flow<Int> = readTimeoutMsState
    override val keepAliveSeconds: Flow<Int> = keepAliveSecondsState
    override val autoReconnectOnNetworkSwitch: Flow<Boolean> = autoReconnectState
    override val primaryDns: Flow<String> = activeDnsState
    override val secondaryDns: Flow<String> = kotlinx.coroutines.flow.flowOf("149.112.112.112")

    override suspend fun setActiveProfileId(id: String?) {
        activeProfileIdState.value = id
    }

    override suspend fun setActiveConnectionMode(mode: ConnectionMode) {
        modeState.value = mode
    }

    override suspend fun setAutoConnectOnBoot(enabled: Boolean) {
        autoConnectState.value = enabled
    }

    override suspend fun setThemeMode(mode: AppThemeMode) {
        themeModeState.value = mode
    }

    override suspend fun setBackgroundServiceEnabled(enabled: Boolean) {
        backgroundWorkState.value = enabled
    }

    override suspend fun setTgWsProxySettings(port: Int, targetServer: String, hostHeader: String) {
        tgPortState.value = port
        tgTargetState.value = targetServer
        tgHostState.value = hostHeader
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
        tgPortState.value = port
        tgMtPortState.value = mtprotoPort
        tgListenIpState.value = listenIp
        tgAutoSelectState.value = isAutoSelect
        tgSelectedRelayState.value = selectedRelay
        tgSecretState.value = secret
        tgHostState.value = hostHeader
        tgTargetState.value = "wss://$selectedRelay/ws"
    }

    override suspend fun setSplitTunnelMode(mode: SplitTunnelMode) {
        splitTunnelModeState.value = mode
    }

    override suspend fun setSelectedPackages(packages: Set<String>) {
        selectedPackagesState.value = packages
    }

    override suspend fun togglePackageSelected(packageName: String) {
        val current = selectedPackagesState.value
        selectedPackagesState.value = if (current.contains(packageName)) current - packageName else current + packageName
    }

    override suspend fun setNetworkTimeouts(connectTimeout: Int, readTimeout: Int, keepAlive: Int, autoReconnect: Boolean) {
        connectTimeoutMsState.value = connectTimeout
        readTimeoutMsState.value = readTimeout
        keepAliveSecondsState.value = keepAlive
        autoReconnectState.value = autoReconnect
    }

    override suspend fun setDnsServers(primary: String, secondary: String) {
        activeDnsState.value = primary
    }
}
