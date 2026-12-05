package com.freeroot.zapret.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.freeroot.zapret.data.local.entity.AmneziaWgProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface AmneziaWgDao {
    @Query("SELECT * FROM amnezia_wg_profiles ORDER BY name ASC")
    fun getAllProfiles(): Flow<List<AmneziaWgProfileEntity>>

    @Query("SELECT * FROM amnezia_wg_profiles WHERE id = :id")
    fun getProfileById(id: String): Flow<AmneziaWgProfileEntity?>

    @Query("SELECT * FROM amnezia_wg_profiles WHERE id = :id")
    suspend fun getProfileByIdOneShot(id: String): AmneziaWgProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(profile: AmneziaWgProfileEntity)

    @Query("DELETE FROM amnezia_wg_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM amnezia_wg_profiles")
    suspend fun deleteAll()
}
