package com.freeroot.zapret.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.freeroot.zapret.data.local.entity.ZapretProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ZapretDao {
    @Query("SELECT * FROM zapret_profiles ORDER BY name ASC")
    fun getAllProfiles(): Flow<List<ZapretProfileEntity>>

    @Query("SELECT * FROM zapret_profiles WHERE id = :id")
    fun getProfileById(id: String): Flow<ZapretProfileEntity?>

    @Query("SELECT * FROM zapret_profiles WHERE id = :id")
    suspend fun getProfileByIdOneShot(id: String): ZapretProfileEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(profile: ZapretProfileEntity)

    @Query("DELETE FROM zapret_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM zapret_profiles")
    suspend fun deleteAll()
}
