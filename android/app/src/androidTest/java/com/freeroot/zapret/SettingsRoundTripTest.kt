package com.freeroot.zapret

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.freeroot.zapret.data.local.GoyDPIDatabase
import com.freeroot.zapret.data.model.SplitTunnelMode
import com.freeroot.zapret.data.repository.AmneziaWgRepositoryImpl
import com.freeroot.zapret.data.repository.AppConfigRepositoryImpl
import com.freeroot.zapret.data.repository.ConnectionStateRepositoryImpl
import com.freeroot.zapret.ui.viewmodel.SettingsViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsRoundTripTest {
    @Test
    fun restoresSplitModeAndDnsAndKeepsLocalSecret() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ConnectionStateRepositoryImpl.getInstance()
        val config = AppConfigRepositoryImpl(context, state)
        val profiles = AmneziaWgRepositoryImpl(GoyDPIDatabase.getInstance(context).amneziaWgDao(), context, state)
        val viewModel = SettingsViewModel(config, profiles)
        val previousSettings = viewModel.exportSettings()
        val previousSecret = config.tgWsSecret.first()
        try {
            config.setSplitTunnelMode(SplitTunnelMode.ONLY_SELECTED)
            config.setSelectedPackages(setOf("com.example.route"))
            config.setDnsServers("192.0.2.1", "192.0.2.2")
            val exported = viewModel.exportSettings()
            assertEquals("ONLY_SELECTED", exported.getString("splitTunnelMode"))
            assertFalse(exported.has("tgWsSecret"))

            config.setSplitTunnelMode(SplitTunnelMode.ALL_APPS)
            config.setSelectedPackages(emptySet())
            config.setDnsServers("", "")
            viewModel.applyImportedSettings(exported.toString())

            assertEquals(SplitTunnelMode.ONLY_SELECTED, config.splitTunnelMode.first())
            assertEquals(setOf("com.example.route"), config.selectedPackages.first())
            assertEquals(listOf("192.0.2.1", "192.0.2.2"), config.dnsOverride.first())
            assertEquals(previousSecret, config.tgWsSecret.first())
            assertEquals(exported.getString("tgWsTargetServer"), config.tgWsTargetServer.first())
        } finally {
            viewModel.applyImportedSettings(previousSettings.toString())
        }
    }
}
