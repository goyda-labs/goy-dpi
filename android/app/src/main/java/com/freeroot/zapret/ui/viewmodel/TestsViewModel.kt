package com.freeroot.zapret.ui.viewmodel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.ConnectionState
import com.freeroot.zapret.data.model.SplitTunnelMode
import com.freeroot.zapret.data.repository.AppConfigRepository
import com.freeroot.zapret.data.repository.ConnectionStateRepository
import com.freeroot.zapret.engine.dpi.DiagnosticReportManager
import com.freeroot.zapret.engine.dpi.DnsResolverTestResult
import com.freeroot.zapret.engine.dpi.ExitCountryResult
import com.freeroot.zapret.engine.dpi.ExitCountryTester
import com.freeroot.zapret.engine.dpi.ServiceDiagnostics
import com.freeroot.zapret.engine.dpi.SmartDnsTester
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.coroutines.coroutineContext

sealed class TestState<out T> {
    data object Idle : TestState<Nothing>()
    data object Loading : TestState<Nothing>()
    data class Success<T>(val data: T) : TestState<T>()
    data class Error(val message: String) : TestState<Nothing>()
}

class TestsViewModel(
    private val appConfigRepository: AppConfigRepository,
    private val connectionStateRepository: ConnectionStateRepository,
    private val context: Context
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = connectionStateRepository.state
    val configuredDns: StateFlow<List<String>> = appConfigRepository.dnsOverride
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val smartDnsTester = SmartDnsTester()
    private val exitCountryTester = ExitCountryTester()
    private val diagnosticManager = DiagnosticReportManager()

    private val _dnsResults = MutableStateFlow<TestState<List<DnsResolverTestResult>>>(TestState.Idle)
    val dnsResults: StateFlow<TestState<List<DnsResolverTestResult>>> = _dnsResults.asStateFlow()

    private val _serviceResults = MutableStateFlow<TestState<ServiceDiagnostics>>(TestState.Idle)
    val serviceResults: StateFlow<TestState<ServiceDiagnostics>> = _serviceResults.asStateFlow()

    private val _exitCountryResult = MutableStateFlow<TestState<ExitCountryResult>>(TestState.Idle)
    val exitCountryResult: StateFlow<TestState<ExitCountryResult>> = _exitCountryResult.asStateFlow()

    private val _dnsProgress = MutableStateFlow<Pair<Int, Int>>(0 to 0)
    val dnsProgress: StateFlow<Pair<Int, Int>> = _dnsProgress.asStateFlow()

    private val _diagnosticReport = MutableStateFlow<String?>(null)
    val diagnosticReport: StateFlow<String?> = _diagnosticReport.asStateFlow()
    private var serviceTest: Job? = null
    private var exitTest: Job? = null

    init {
        viewModelScope.launch {
            connectionState.map { it is ConnectionState.Connected }.distinctUntilChanged().collect { connected ->
                refreshServices(retryWithoutResponse = connected)
                runExitCountryTest()
            }
        }
    }

    fun runAllTests() {
        runDnsTest()
        runServiceAccessTest()
        runExitCountryTest()
    }

    fun runDnsTest() {
        if (_dnsResults.value is TestState.Loading) return
        viewModelScope.launch {
            _dnsProgress.value = 0 to 0
            _dnsResults.value = TestState.Loading
            try {
                val results = smartDnsTester.testAllResolvers(context) { tested, total ->
                    _dnsProgress.value = tested to total
                }
                val sorted = results.sortedWith(
                    compareByDescending<DnsResolverTestResult> { it.smartRouteVerified }
                        .thenByDescending { it.canApply }
                        .thenByDescending { it.isSmartDns }
                        .thenByDescending { it.isWorking }
                        .thenBy { it.medianLatencyMs }
                )
                _dnsResults.value = TestState.Success(sorted)
            } catch (e: Exception) {
                _dnsResults.value = TestState.Error(e.message ?: "Ошибка тестирования DNS")
            }
        }
    }

    fun runServiceAccessTest() {
        if (serviceTest?.isActive == true) return
        refreshServices()
    }

    private fun refreshServices(retryWithoutResponse: Boolean = false) {
        serviceTest?.cancel()
        serviceTest = viewModelScope.launch {
            _serviceResults.value = TestState.Loading
            try {
                var results = smartDnsTester.testAllServices(context)
                if (retryWithoutResponse && results.results.none { it.httpCode > 0 }) {
                    delay(1000)
                    results = smartDnsTester.testAllServices(context)
                }
                coroutineContext.ensureActive()
                _serviceResults.value = TestState.Success(results)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _serviceResults.value = TestState.Error(e.message ?: "Ошибка тестирования сервисов")
            }
        }
    }

    fun runExitCountryTest() {
        exitTest?.cancel()
        exitTest = viewModelScope.launch {
            _exitCountryResult.value = TestState.Loading
            try {
                val result = exitCountryTester.checkExitCountry()
                coroutineContext.ensureActive()
                _exitCountryResult.value = TestState.Success(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _exitCountryResult.value = TestState.Error(e.message ?: "Ошибка проверки страны")
            }
        }
    }

    fun applySmartDns(dnsAddress: String, asBackup: Boolean) {
        val results = (_dnsResults.value as? TestState.Success)?.data.orEmpty()
        val chosen = results.firstOrNull { it.address == dnsAddress && it.canApply } ?: return
        viewModelScope.launch {
            val previous = appConfigRepository.dnsOverride.first()
            if (asBackup && previous.isNotEmpty() && previous.first() != chosen.address) {
                appConfigRepository.setDnsServers(previous.first(), chosen.address)
            } else {
                val backup = results.firstOrNull {
                    it.name == chosen.name && it.address != chosen.address && it.canApply &&
                        (!chosen.smartRouteVerified || it.smartRouteVerified)
                }?.address.orEmpty()
                appConfigRepository.setDnsServers(chosen.address, backup)
            }
            Toast.makeText(context, "DNS сохранён. Применится при следующем подключении.", Toast.LENGTH_SHORT).show()
        }
    }

    fun useDefaultDns() {
        viewModelScope.launch { appConfigRepository.setDnsServers("", "") }
    }

    fun generateAndCopyDiagnosticReport() {
        viewModelScope.launch {
            val state = connectionState.value
            val splitMode = appConfigRepository.splitTunnelMode.first()
            val selectedPkgs = appConfigRepository.selectedPackages.first()
            val exitRes = (_exitCountryResult.value as? TestState.Success)?.data
            val dnsRes = (_dnsResults.value as? TestState.Success)?.data ?: emptyList()
            val serviceRes = (_serviceResults.value as? TestState.Success)?.data

            val report = diagnosticManager.generateReport(
                context = context,
                connectionState = state,
                splitTunnelMode = splitMode,
                selectedPackagesCount = selectedPkgs.size,
                exitCountryResult = exitRes,
                dnsResults = dnsRes,
                serviceDiagnostics = serviceRes,
                dpiEngine = null
            )

            _diagnosticReport.value = report

            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("GoyDPI Diagnostic Report", report)
            clipboard.setPrimaryClip(clip)
            Toast.makeText(context, "Отчёт диагностики скопирован в буфер обмена", Toast.LENGTH_SHORT).show()
        }
    }
}
