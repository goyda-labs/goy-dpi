package com.freeroot.zapret.data.repository

import android.content.Context
import android.content.Intent
import com.freeroot.zapret.data.local.dao.AmneziaWgDao
import com.freeroot.zapret.data.local.entity.AmneziaWgProfileEntity
import com.freeroot.zapret.data.model.AmneziaWgProfile
import com.freeroot.zapret.data.model.ConnectionState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface AmneziaWgRepository {
    fun getAllProfiles(): Flow<List<AmneziaWgProfile>>
    fun getProfileById(id: String): Flow<AmneziaWgProfile?>
    suspend fun getProfileByIdOneShot(id: String): AmneziaWgProfile?
    suspend fun saveProfile(profile: AmneziaWgProfile)
    suspend fun deleteProfile(id: String)
    suspend fun deleteAllProfiles()
}

class AmneziaWgRepositoryImpl(
    private val dao: AmneziaWgDao,
    private val context: Context,
    private val connectionStateRepository: ConnectionStateRepository
) : AmneziaWgRepository {

    private fun notifyConfigUpdated() {
        if (connectionStateRepository.state.value.status == com.freeroot.zapret.data.model.ConnectionStatus.CONNECTED) {
            val intent = Intent(context, Class.forName("com.freeroot.zapret.service.ZapretVpnService")).apply {
                action = "com.freeroot.zapret.ACTION_UPDATE_CONFIG"
            }
            context.startService(intent)
        }
    }

    override fun getAllProfiles(): Flow<List<AmneziaWgProfile>> {
        return dao.getAllProfiles().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override fun getProfileById(id: String): Flow<AmneziaWgProfile?> {
        return dao.getProfileById(id).map { it?.toDomain() }
    }

    override suspend fun getProfileByIdOneShot(id: String): AmneziaWgProfile? {
        return dao.getProfileByIdOneShot(id)?.toDomain()
    }

    override suspend fun saveProfile(profile: AmneziaWgProfile) {
        dao.insertOrUpdate(AmneziaWgProfileEntity.fromDomain(profile))
        notifyConfigUpdated()
    }

    override suspend fun deleteProfile(id: String) {
        dao.deleteById(id)
        notifyConfigUpdated()
    }

    override suspend fun deleteAllProfiles() {
        dao.deleteAll()
        notifyConfigUpdated()
    }
}
