package com.freeroot.zapret.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.freeroot.zapret.data.local.entity.ConnectionProfileEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ConnectionProfileDao {
    @Query("SELECT * FROM connection_profiles ORDER BY name ASC")
    fun getAllProfiles(): Flow<List<ConnectionProfileEntity>>

    @Query("SELECT * FROM connection_profiles WHERE id = :id")
    fun getProfileById(id: String): Flow<ConnectionProfileEntity?>

    @Query("SELECT * FROM connection_profiles WHERE id = :id")
    suspend fun getProfileByIdOneShot(id: String): ConnectionProfileEntity?

    @Query("SELECT * FROM connection_profiles WHERE isDefault = 1 LIMIT 1")
    fun getDefaultProfile(): Flow<ConnectionProfileEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(profile: ConnectionProfileEntity)

    @Query("UPDATE connection_profiles SET isDefault = 0")
    suspend fun clearDefaults()

    @Transaction
    suspend fun setDefaultProfile(id: String) {
        clearDefaults()
        setProfileDefault(id)
    }

    @Query("UPDATE connection_profiles SET isDefault = 1 WHERE id = :id")
    suspend fun setProfileDefault(id: String)

    @Query("DELETE FROM connection_profiles WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM connection_profiles")
    suspend fun deleteAll()
}
