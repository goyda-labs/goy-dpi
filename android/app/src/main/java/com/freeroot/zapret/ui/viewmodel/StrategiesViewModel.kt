package com.freeroot.zapret.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.data.repository.ZapretRepository
import com.freeroot.zapret.engine.dpi.DpiStrategyParser
import com.freeroot.zapret.engine.dpi.StrategyAutoSelector
import com.freeroot.zapret.engine.dpi.StrategyAutoSelectorState
import com.freeroot.zapret.engine.dpi.StrategyBenchmarkResult
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import java.util.UUID

class StrategiesViewModel(
    private val zapretRepository: ZapretRepository,
    context: Context
) : ViewModel() {

    private val autoSelector = StrategyAutoSelector(context)
    val autoSelectorState: StateFlow<StrategyAutoSelectorState> = autoSelector.state
    private var autoSelectionJob: Job? = null

    private val builtInProfiles = autoSelector.presetStrategies.map { item ->
        ZapretProfile(
            id = item.strategy.customFlags,
            name = item.name,
            strategyMode = item.strategy.mode,
            customCommandFlags = item.strategy.customFlags,
            isEnabled = true
        )
    }

    val allStrategies: StateFlow<List<ZapretProfile>> = zapretRepository.getAllProfiles()
        .map { profiles ->
            builtInProfiles + profiles.filter { it.id !in legacyPresetIds }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, builtInProfiles)

    val selectedStrategy: StateFlow<ZapretProfile?> =
        zapretRepository.getProfileById(StrategyAutoSelector.SELECTED_PROFILE_ID)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun selectStrategy(profile: ZapretProfile) {
        viewModelScope.launch {
            zapretRepository.saveProfile(profile.copy(id = StrategyAutoSelector.SELECTED_PROFILE_ID))
        }
    }

    fun deleteStrategy(id: String) {
        viewModelScope.launch {
            zapretRepository.deleteProfile(id)
        }
    }

    fun importCustomFlags(name: String, flags: String) {
        viewModelScope.launch {
            val parsed = DpiStrategyParser.parseFlags(flags)
            val newProfile = ZapretProfile(
                id = "strat_custom_${UUID.randomUUID().toString().take(8)}",
                name = name.ifBlank { "Пользовательская стратегия" },
                strategyMode = parsed.mode,
                splitPosition = parsed.splitPosition,
                ttl = parsed.fakeTtl,
                customCommandFlags = flags,
                isEnabled = true
            )
            zapretRepository.saveProfile(newProfile)
            zapretRepository.saveProfile(newProfile.copy(id = StrategyAutoSelector.SELECTED_PROFILE_ID))
        }
    }

    fun startAutoSelection() {
        if (autoSelectionJob?.isActive == true) return
        autoSelectionJob = viewModelScope.launch {
            chooseStrategy()
        }
    }

    internal suspend fun chooseStrategy(): StrategyBenchmarkResult? {
        val previous = zapretRepository.getProfileByIdOneShot(StrategyAutoSelector.SELECTED_PROFILE_ID)?.let {
            StrategyAutoSelector.StrategyBenchmarkItem(it.name.removePrefix("Авто: "), DpiStrategyParser.parse(it))
        }
        val result = autoSelector.startAutoSelection(previous) ?: return null
        saveBenchmarkStrategy(result)
        return result
    }

    internal suspend fun savedStrategy() =
        zapretRepository.getProfileByIdOneShot(StrategyAutoSelector.SELECTED_PROFILE_ID)?.let(DpiStrategyParser::parse)

    fun applyBenchmarkStrategy(result: StrategyBenchmarkResult) {
        if (!result.isWorking) return
        viewModelScope.launch {
            saveBenchmarkStrategy(result)
        }
    }

    private suspend fun saveBenchmarkStrategy(result: StrategyBenchmarkResult) {
        val profile = ZapretProfile(
                id = StrategyAutoSelector.SELECTED_PROFILE_ID,
                name = "Авто: ${result.strategyName}",
                strategyMode = result.strategy.mode,
                splitPosition = result.strategy.splitPosition,
                ttl = result.strategy.fakeTtl,
                customCommandFlags = result.strategy.customFlags,
                isEnabled = true
        )
        zapretRepository.saveProfile(profile)
    }
    private companion object {
        val legacyPresetIds = setOf(
            "strat_yt_boost",
            "strat_standard_split",
            "strat_telegram_fast",
            "strat_fake_sni_desync",
            "strat_tls_sni_split2",
            "strat_disorder2",
            "strat_oob_basic",
            "strat_oob_disorder",
            "strat_tls_desync_payload",
            "strat_tls_desync_split2",
            "strat_fake_payload_hostlist",
            "strat_heavy_fake",
            "strat_zapret_hybrid",
            "strat_ultra_desync",
            "strat_split2_hostlist",
            "strat_byedpi_sni_swap",
        )
    }
}
