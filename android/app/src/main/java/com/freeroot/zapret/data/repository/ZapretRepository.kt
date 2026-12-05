package com.freeroot.zapret.data.repository

import android.content.Context
import android.content.Intent
import com.freeroot.zapret.data.local.dao.ZapretDao
import com.freeroot.zapret.data.local.entity.ZapretProfileEntity
import com.freeroot.zapret.data.model.ZapretProfile
import com.freeroot.zapret.data.model.ConnectionState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface ZapretRepository {
    fun getAllProfiles(): Flow<List<ZapretProfile>>
    fun getProfileById(id: String): Flow<ZapretProfile?>
    suspend fun getProfileByIdOneShot(id: String): ZapretProfile?
    suspend fun saveProfile(profile: ZapretProfile)
    suspend fun deleteProfile(id: String)
    suspend fun deleteAllProfiles()
}

class ZapretRepositoryImpl(
    private val dao: ZapretDao,
    private val context: Context,
    private val connectionStateRepository: ConnectionStateRepository
) : ZapretRepository {

    private fun notifyConfigUpdated() {
        if (connectionStateRepository.state.value.status == com.freeroot.zapret.data.model.ConnectionStatus.CONNECTED) {
            val intent = Intent(context, Class.forName("com.freeroot.zapret.service.ZapretVpnService")).apply {
                action = "com.freeroot.zapret.ACTION_UPDATE_CONFIG"
            }
            context.startService(intent)
        }
    }

    override fun getAllProfiles(): Flow<List<ZapretProfile>> {
        return dao.getAllProfiles().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override fun getProfileById(id: String): Flow<ZapretProfile?> {
        return dao.getProfileById(id).map { it?.toDomain() }
    }

    override suspend fun getProfileByIdOneShot(id: String): ZapretProfile? {
        return dao.getProfileByIdOneShot(id)?.toDomain()
    }

    override suspend fun saveProfile(profile: ZapretProfile) {
        dao.insertOrUpdate(ZapretProfileEntity.fromDomain(profile))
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
