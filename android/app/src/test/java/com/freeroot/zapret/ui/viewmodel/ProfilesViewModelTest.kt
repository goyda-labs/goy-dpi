package com.freeroot.zapret.ui.viewmodel

import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.data.repository.AmneziaWgRepository
import com.freeroot.zapret.data.repository.TgWsProxyRepository
import com.freeroot.zapret.data.repository.ZapretRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProfilesViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var amneziaRepo: FakeAmneziaWgRepository
    private lateinit var zapretRepo: FakeZapretRepository
    private lateinit var tgWsRepo: FakeTgWsProxyRepository
    private lateinit var connProfileRepo: FakeConnectionProfileRepository
    private lateinit var viewModel: ProfilesViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        amneziaRepo = FakeAmneziaWgRepository()
        zapretRepo = FakeZapretRepository()
        tgWsRepo = FakeTgWsProxyRepository()
        connProfileRepo = FakeConnectionProfileRepository()

        viewModel = ProfilesViewModel(amneziaRepo, zapretRepo, tgWsRepo, connProfileRepo)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testSaveAmneziaProfile() = runTest {
        val profile = AmneziaWgProfile(
            id = "wg1",
            name = "Test WG",
            endpoints = listOf("1.1.1.1:51820"),
            addresses = listOf("10.0.0.2/32"),
            privateKey = "priv",
            publicKey = "pub"
        )
        viewModel.saveAmneziaProfile(profile)
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.amneziaProfiles.value.size)
        assertEquals("Test WG", viewModel.amneziaProfiles.value.first().name)
    }

    @Test
    fun testImportAmneziaConfig() = runTest {
        val conf = """
            [Interface]
            PrivateKey = PRIV123
            Address = 10.0.0.5/32
            [Peer]
            PublicKey = PUB456
            Endpoint = 2.2.2.2:51820
        """.trimIndent()

        viewModel.importAmneziaConfig(conf, "Imported WG")
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, viewModel.amneziaProfiles.value.size)
        assertEquals("Imported WG", viewModel.amneziaProfiles.value.first().name)
    }
}

class FakeAmneziaWgRepository : AmneziaWgRepository {
    private val profiles = MutableStateFlow<List<AmneziaWgProfile>>(emptyList())
    override fun getAllProfiles(): Flow<List<AmneziaWgProfile>> = profiles
    override fun getProfileById(id: String): Flow<AmneziaWgProfile?> = MutableStateFlow(profiles.value.find { it.id == id })
    override suspend fun getProfileByIdOneShot(id: String): AmneziaWgProfile? = profiles.value.find { it.id == id }
    override suspend fun saveProfile(profile: AmneziaWgProfile) {
        val list = profiles.value.toMutableList()
        list.removeAll { it.id == profile.id }
        list.add(profile)
        profiles.value = list
    }
    override suspend fun deleteProfile(id: String) {
        profiles.value = profiles.value.filter { it.id != id }
    }
    override suspend fun deleteAllProfiles() { profiles.value = emptyList() }
}

class FakeZapretRepository : ZapretRepository {
    private val profiles = MutableStateFlow<List<ZapretProfile>>(emptyList())
    override fun getAllProfiles(): Flow<List<ZapretProfile>> = profiles
    override fun getProfileById(id: String): Flow<ZapretProfile?> = MutableStateFlow(profiles.value.find { it.id == id })
    override suspend fun getProfileByIdOneShot(id: String): ZapretProfile? = profiles.value.find { it.id == id }
    override suspend fun saveProfile(profile: ZapretProfile) {
        val list = profiles.value.toMutableList()
        list.removeAll { it.id == profile.id }
        list.add(profile)
        profiles.value = list
    }
    override suspend fun deleteProfile(id: String) {
        profiles.value = profiles.value.filter { it.id != id }
    }
    override suspend fun deleteAllProfiles() { profiles.value = emptyList() }
}

class FakeTgWsProxyRepository : TgWsProxyRepository {
    private val profiles = MutableStateFlow<List<TgWsProxyProfile>>(emptyList())
    override fun getAllProfiles(): Flow<List<TgWsProxyProfile>> = profiles
    override fun getProfileById(id: String): Flow<TgWsProxyProfile?> = MutableStateFlow(profiles.value.find { it.id == id })
    override suspend fun getProfileByIdOneShot(id: String): TgWsProxyProfile? = profiles.value.find { it.id == id }
    override suspend fun saveProfile(profile: TgWsProxyProfile) {
        val list = profiles.value.toMutableList()
        list.removeAll { it.id == profile.id }
        list.add(profile)
        profiles.value = list
    }
    override suspend fun deleteProfile(id: String) {
        profiles.value = profiles.value.filter { it.id != id }
    }
    override suspend fun deleteAllProfiles() { profiles.value = emptyList() }
}
