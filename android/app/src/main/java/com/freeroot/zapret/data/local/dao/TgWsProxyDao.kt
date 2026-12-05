package com.freeroot.zapret.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.freeroot.zapret.data.local.entity.TgWsProxyProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TgWsProxyDao {
    @Query("SELECT * FROM tg_ws_proxy_profiles ORDER BY name ASC")
    fun getAllProfiles(): Flow<List<TgWsProxyProfileEntity>>

    @Query("SELECT * FROM tg_ws_proxy_profiles WHERE id = :id")
    fun getProfileById(id: String): Flow<TgWsProxyProfileEntity?>

    @Query("SELECT * FROM tg_ws_proxy_profiles WHERE id = :id")
    suspend fun getProfileByIdOneShot(id: String): TgWsProxyProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(profile: TgWsProxyProfileEntity)

    @Query("DELETE FROM tg_ws_proxy_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM tg_ws_proxy_profiles")
    suspend fun deleteAll()
}
