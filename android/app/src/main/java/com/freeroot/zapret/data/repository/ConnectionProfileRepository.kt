package com.freeroot.zapret.data.repository

import com.freeroot.zapret.data.local.dao.ConnectionProfileDao
import com.freeroot.zapret.data.local.entity.ConnectionProfileEntity
import com.freeroot.zapret.data.model.ConnectionProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface ConnectionProfileRepository {
    fun getAllProfiles(): Flow<List<ConnectionProfile>>
    fun getProfileById(id: String): Flow<ConnectionProfile?>
    suspend fun getProfileByIdOneShot(id: String): ConnectionProfile?
    fun getDefaultProfile(): Flow<ConnectionProfile?>
    suspend fun saveProfile(profile: ConnectionProfile)
    suspend fun setDefaultProfile(id: String)
    suspend fun deleteProfile(id: String)
    suspend fun deleteAllProfiles()
}

class ConnectionProfileRepositoryImpl(
    private val dao: ConnectionProfileDao
) : ConnectionProfileRepository {

    override fun getAllProfiles(): Flow<List<ConnectionProfile>> {
        return dao.getAllProfiles().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override fun getProfileById(id: String): Flow<ConnectionProfile?> {
        return dao.getProfileById(id).map { it?.toDomain() }
    }

    override suspend fun getProfileByIdOneShot(id: String): ConnectionProfile? {
        return dao.getProfileByIdOneShot(id)?.toDomain()
    }

    override fun getDefaultProfile(): Flow<ConnectionProfile?> {
        return dao.getDefaultProfile().map { it?.toDomain() }
    }

    override suspend fun saveProfile(profile: ConnectionProfile) {
        dao.insertOrUpdate(ConnectionProfileEntity.fromDomain(profile))
    }

    override suspend fun setDefaultProfile(id: String) {
        dao.setDefaultProfile(id)
    }

    override suspend fun deleteProfile(id: String) {
        dao.deleteById(id)
    }

    override suspend fun deleteAllProfiles() {
        dao.deleteAll()
    }
}
