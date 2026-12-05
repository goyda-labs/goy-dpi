package com.freeroot.zapret.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.ConnectionProfile
import com.freeroot.zapret.data.model.TgWsProxyProfile
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.data.parser.AmneziaWgConfigParser
import com.freeroot.zapret.data.repository.AmneziaWgRepository
import com.freeroot.zapret.data.repository.ConnectionProfileRepository
import com.freeroot.zapret.data.repository.TgWsProxyRepository
import com.freeroot.zapret.data.repository.ZapretRepository
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class ProfilesViewModel(
    private val amneziaWgRepository: AmneziaWgRepository,
    private val zapretRepository: ZapretRepository,
    private val tgWsProxyRepository: TgWsProxyRepository,
    private val connectionProfileRepository: ConnectionProfileRepository
) : ViewModel() {

    val amneziaProfiles: StateFlow<List<AmneziaWgProfile>> = amneziaWgRepository.getAllProfiles()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val zapretProfiles: StateFlow<List<ZapretProfile>> = zapretRepository.getAllProfiles()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val tgWsProfiles: StateFlow<List<TgWsProxyProfile>> = tgWsProxyRepository.getAllProfiles()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val connectionProfiles: StateFlow<List<ConnectionProfile>> = connectionProfileRepository.getAllProfiles()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    // --- AmneziaWG ---
    fun saveAmneziaProfile(profile: AmneziaWgProfile) {
        viewModelScope.launch {
            amneziaWgRepository.saveProfile(profile)
        }
    }

    fun deleteAmneziaProfile(id: String) {
        viewModelScope.launch {
            amneziaWgRepository.deleteProfile(id)
        }
    }

    fun importAmneziaConfig(rawConfigText: String, profileName: String = "Импортированный AmneziaWG") {
        viewModelScope.launch {
            val parsed = AmneziaWgConfigParser.parseConfig(rawConfigText, profileName)
            amneziaWgRepository.saveProfile(parsed)
        }
    }

    // --- Zapret ---
    fun saveZapretProfile(profile: ZapretProfile) {
        viewModelScope.launch {
            zapretRepository.saveProfile(profile)
        }
    }

    fun deleteZapretProfile(id: String) {
        viewModelScope.launch {
            zapretRepository.deleteProfile(id)
        }
    }

    // --- TG-WS-Proxy ---
    fun saveTgWsProfile(profile: TgWsProxyProfile) {
        viewModelScope.launch {
            tgWsProxyRepository.saveProfile(profile)
        }
    }

    fun deleteTgWsProfile(id: String) {
        viewModelScope.launch {
            tgWsProxyRepository.deleteProfile(id)
        }
    }

    // --- Connection Profile ---
    fun saveConnectionProfile(profile: ConnectionProfile) {
        viewModelScope.launch {
            connectionProfileRepository.saveProfile(profile)
        }
    }

    fun deleteConnectionProfile(id: String) {
        viewModelScope.launch {
            connectionProfileRepository.deleteProfile(id)
        }
    }
}
