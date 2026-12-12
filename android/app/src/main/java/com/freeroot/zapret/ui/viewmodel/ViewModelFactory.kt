package com.freeroot.zapret.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.freeroot.zapret.data.local.GoyDPIDatabase
import com.freeroot.zapret.data.repository.AmneziaWgRepositoryImpl
import com.freeroot.zapret.data.repository.AppConfigRepositoryImpl
import com.freeroot.zapret.data.repository.ConnectionProfileRepositoryImpl
import com.freeroot.zapret.data.repository.ConnectionStateRepositoryImpl
import com.freeroot.zapret.data.repository.RoutingRuleRepositoryImpl
import com.freeroot.zapret.data.repository.TachyonRepositoryImpl
import com.freeroot.zapret.data.repository.TgWsProxyRepositoryImpl
import com.freeroot.zapret.data.repository.ZapretRepositoryImpl

class ViewModelFactory(
    private val context: Context,
    private val networkProfileId: String
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        val appContext = context.applicationContext
        val db = GoyDPIDatabase.getInstance(appContext, networkProfileId)
        val connStateRepo = ConnectionStateRepositoryImpl.getInstance()
        val appConfigRepo = AppConfigRepositoryImpl(appContext, connStateRepo, networkProfileId)
        val profileRepo = ConnectionProfileRepositoryImpl(db.connectionProfileDao())
        val amneziaRepo = AmneziaWgRepositoryImpl(db.amneziaWgDao(), appContext, connStateRepo)
        val zapretRepo = ZapretRepositoryImpl(db.zapretDao(), appContext, connStateRepo)
        val tgProxyRepo = TgWsProxyRepositoryImpl(db.tgWsProxyDao())
        val routingRuleRepo = RoutingRuleRepositoryImpl(db.routingRuleDao())
        val tachyonRepo = TachyonRepositoryImpl(db.tachyonListDao())

        return when {
            modelClass.isAssignableFrom(DashboardViewModel::class.java) -> {
                DashboardViewModel(connStateRepo, profileRepo, appConfigRepo) as T
            }
            modelClass.isAssignableFrom(ProfilesViewModel::class.java) -> {
                ProfilesViewModel(amneziaRepo, zapretRepo, tgProxyRepo, profileRepo) as T
            }
            modelClass.isAssignableFrom(StrategiesViewModel::class.java) -> {
                StrategiesViewModel(zapretRepo, appContext) as T
            }
            modelClass.isAssignableFrom(RoutesAndListsViewModel::class.java) -> {
                RoutesAndListsViewModel(appConfigRepo, routingRuleRepo, tachyonRepo, appContext) as T
            }
            modelClass.isAssignableFrom(TestsViewModel::class.java) -> {
                TestsViewModel(appConfigRepo, connStateRepo, appContext) as T
            }
            modelClass.isAssignableFrom(SettingsViewModel::class.java) -> {
                SettingsViewModel(appConfigRepo, amneziaRepo) as T
            }
            modelClass.isAssignableFrom(TgMtprotoProxiesViewModel::class.java) -> {
                TgMtprotoProxiesViewModel() as T
            }
            else -> throw IllegalArgumentException("Неизвестный класс ViewModel: ${modelClass.name}")
        }
    }
}
