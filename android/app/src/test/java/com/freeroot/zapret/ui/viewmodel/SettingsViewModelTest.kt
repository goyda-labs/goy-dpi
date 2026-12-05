package com.freeroot.zapret.ui.viewmodel

import com.freeroot.zapret.data.repository.AppThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var appConfigRepo: FakeAppConfigRepository
    private lateinit var amneziaRepo: FakeAmneziaWgRepository
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        appConfigRepo = FakeAppConfigRepository()
        amneziaRepo = FakeAmneziaWgRepository()
        viewModel = SettingsViewModel(appConfigRepo, amneziaRepo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testSetThemeMode() = runTest {
        viewModel.setThemeMode(AppThemeMode.DARK)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(AppThemeMode.DARK, viewModel.themeMode.value)
    }

    @Test
    fun testSetAutoConnectOnBoot() = runTest {
        viewModel.setAutoConnectOnBoot(true)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(true, viewModel.autoConnectOnBoot.value)
    }

    @Test
    fun testSaveTgWsSettings() = runTest {
        viewModel.saveTgWsSettings(8080, "wss://myproxy.com/ws", "myhost.com")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(8080, viewModel.tgWsPort.value)
        assertEquals("wss://myproxy.com/ws", viewModel.tgWsTargetServer.value)
        assertEquals("myhost.com", viewModel.tgWsHostHeader.value)
    }
}
