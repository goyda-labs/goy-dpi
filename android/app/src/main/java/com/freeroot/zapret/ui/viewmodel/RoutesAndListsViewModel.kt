package com.freeroot.zapret.ui.viewmodel

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.RoutingRule
import com.freeroot.zapret.data.model.RuleTarget
import com.freeroot.zapret.data.model.RuleType
import com.freeroot.zapret.data.model.SplitTunnelMode
import com.freeroot.zapret.data.model.TachyonList
import com.freeroot.zapret.data.repository.AppConfigRepository
import com.freeroot.zapret.data.repository.RoutingRuleRepository
import com.freeroot.zapret.data.repository.TachyonRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val icon: Drawable?,
    val isSelected: Boolean
)

class RoutesAndListsViewModel(
    private val appConfigRepository: AppConfigRepository,
    private val routingRuleRepository: RoutingRuleRepository,
    private val tachyonRepository: TachyonRepository,
    private val context: Context
) : ViewModel() {

    val splitTunnelMode: StateFlow<SplitTunnelMode> = appConfigRepository.splitTunnelMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, SplitTunnelMode.ALL_APPS)

    val selectedPackages: StateFlow<Set<String>> = appConfigRepository.selectedPackages
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppItem>> = _installedApps.asStateFlow()

    private val _appSearchQuery = MutableStateFlow("")
    val appSearchQuery: StateFlow<String> = _appSearchQuery.asStateFlow()

    val filteredApps: StateFlow<List<InstalledAppItem>> = combine(
        _installedApps,
        _appSearchQuery,
        selectedPackages
    ) { apps, query, selected ->
        apps.map { app -> app.copy(isSelected = selected.contains(app.packageName)) }
            .filter { app ->
                if (query.isBlank()) true
                else app.appName.contains(query, ignoreCase = true) || app.packageName.contains(query, ignoreCase = true)
            }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val routingRules: StateFlow<List<RoutingRule>> = routingRuleRepository.getAllRules()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val tachyonLists: StateFlow<List<TachyonList>> = tachyonRepository.getAllLists()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _tachyonCategory = MutableStateFlow("Все")
    val tachyonCategory: StateFlow<String> = _tachyonCategory.asStateFlow()

    private val _tachyonSearchQuery = MutableStateFlow("")
    val tachyonSearchQuery: StateFlow<String> = _tachyonSearchQuery.asStateFlow()

    val filteredTachyonLists: StateFlow<List<TachyonList>> = combine(
        tachyonLists,
        _tachyonCategory,
        _tachyonSearchQuery
    ) { lists, category, query ->
        lists.filter { list ->
            val matchCat = if (category == "Все") true else list.category == category
            val matchQuery = if (query.isBlank()) true else list.name.contains(query, ignoreCase = true) || list.category.contains(query, ignoreCase = true)
            matchCat && matchQuery
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init {
        loadInstalledApps()
        viewModelScope.launch {
            routingRuleRepository.initDefaultRulesIfEmpty()
            if (tachyonRepository.getAllLists().first().isEmpty()) tachyonRepository.initDefaultListsIfEmpty()
        }
    }

    private fun loadInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            val pm = context.packageManager
            val launcherPackages = try {
                val mainIntent = android.content.Intent(android.content.Intent.ACTION_MAIN, null).apply {
                    addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                }
                pm.queryIntentActivities(mainIntent, 0).map { it.activityInfo.packageName }.toSet()
            } catch (_: Exception) {
                emptySet()
            }

            val packages = pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
            val appList = mutableListOf<InstalledAppItem>()

            for (appInfo in packages) {
                if (appInfo.packageName == context.packageName) continue

                val isLauncher = launcherPackages.contains(appInfo.packageName)
                val isUserApp = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                        (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

                if (isLauncher || isUserApp) {
                    val label = pm.getApplicationLabel(appInfo).toString()
                    val icon = try { pm.getApplicationIcon(appInfo.packageName) } catch (_: Exception) { null }

                    appList.add(
                        InstalledAppItem(
                            packageName = appInfo.packageName,
                            appName = label,
                            icon = icon,
                            isSelected = false
                        )
                    )
                }
            }

            appList.sortBy { it.appName.lowercase() }
            _installedApps.value = appList
        }
    }

    fun setSplitTunnelMode(mode: SplitTunnelMode) {
        viewModelScope.launch {
            appConfigRepository.setSplitTunnelMode(mode)
        }
    }

    fun toggleAppSelected(packageName: String) {
        viewModelScope.launch {
            appConfigRepository.togglePackageSelected(packageName)
        }
    }

    fun setAppSearchQuery(query: String) {
        _appSearchQuery.value = query
    }

    fun addRoutingRule(pattern: String, type: RuleType, target: RuleTarget) {
        viewModelScope.launch {
            val rule = RoutingRule(
                id = "rule_${UUID.randomUUID().toString().take(8)}",
                pattern = pattern.trim(),
                type = type,
                target = target,
                isEnabled = true
            )
            routingRuleRepository.saveRule(rule)
        }
    }

    fun deleteRoutingRule(id: String) {
        viewModelScope.launch {
            routingRuleRepository.deleteRule(id)
        }
    }

    internal suspend fun enableRecommendedList(): Boolean {
        if (tachyonRepository.getAllLists().first().isEmpty()) tachyonRepository.initDefaultListsIfEmpty()
        val list = tachyonRepository.getAllLists().first().firstOrNull { it.id == "tachyon_social_media" } ?: return false
        if (!list.isEnabled) tachyonRepository.saveList(list.copy(isEnabled = true))
        return true
    }

    fun toggleTachyonList(id: String) {
        viewModelScope.launch {
            tachyonRepository.toggleListEnabled(id)
        }
    }

    fun setTachyonCategory(category: String) {
        _tachyonCategory.value = category
    }

    fun setTachyonSearchQuery(query: String) {
        _tachyonSearchQuery.value = query
    }

    private val _isUpdatingTachyon = MutableStateFlow(false)
    val isUpdatingTachyon: StateFlow<Boolean> = _isUpdatingTachyon.asStateFlow()

    fun updateTachyonCatalog(context: Context) {
        viewModelScope.launch {
            _isUpdatingTachyon.value = true
            val res = tachyonRepository.fetchAndUpdateTachyonCatalogFromServer()
            _isUpdatingTachyon.value = false
            res.fold(
                onSuccess = { count ->
                    Toast.makeText(context, "Обновлено списков Tachyon: $count", Toast.LENGTH_SHORT).show()
                },
                onFailure = { err ->
                    Toast.makeText(context, "Ошибка обновления Tachyon: ${err.message}", Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    fun importTachyonCustomList(name: String, category: String, content: String) {
        viewModelScope.launch {
            tachyonRepository.importCustomList(name, category, content)
        }
    }
}
