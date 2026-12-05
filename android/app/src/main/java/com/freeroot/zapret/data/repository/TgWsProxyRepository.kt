package com.freeroot.zapret.data.repository

import com.freeroot.zapret.data.local.dao.TgWsProxyDao
import com.freeroot.zapret.data.local.entity.TgWsProxyProfileEntity
import com.freeroot.zapret.data.model.TgWsProxyProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

interface TgWsProxyRepository {
    fun getAllProfiles(): Flow<List<TgWsProxyProfile>>
    fun getProfileById(id: String): Flow<TgWsProxyProfile?>
    suspend fun getProfileByIdOneShot(id: String): TgWsProxyProfile?
    suspend fun saveProfile(profile: TgWsProxyProfile)
    suspend fun deleteProfile(id: String)
    suspend fun deleteAllProfiles()
}

class TgWsProxyRepositoryImpl(
    private val dao: TgWsProxyDao
) : TgWsProxyRepository {

    override fun getAllProfiles(): Flow<List<TgWsProxyProfile>> {
        return dao.getAllProfiles().map { entities ->
            entities.map { it.toDomain() }
        }
    }

    override fun getProfileById(id: String): Flow<TgWsProxyProfile?> {
        return dao.getProfileById(id).map { it?.toDomain() }
    }

    override suspend fun getProfileByIdOneShot(id: String): TgWsProxyProfile? {
        return dao.getProfileByIdOneShot(id)?.toDomain()
    }

    override suspend fun saveProfile(profile: TgWsProxyProfile) {
        dao.insertOrUpdate(TgWsProxyProfileEntity.fromDomain(profile))
    }

    override suspend fun deleteProfile(id: String) {
        dao.deleteById(id)
    }

    override suspend fun deleteAllProfiles() {
        dao.deleteAll()
    }
}
