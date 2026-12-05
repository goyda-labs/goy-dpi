package com.freeroot.zapret.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.freeroot.zapret.data.local.entity.TachyonListEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TachyonListDao {
    @Query("SELECT * FROM tachyon_lists")
    fun getAllLists(): Flow<List<TachyonListEntity>>

    @Query("SELECT * FROM tachyon_lists WHERE id = :id LIMIT 1")
    suspend fun getListById(id: String): TachyonListEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(list: TachyonListEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(lists: List<TachyonListEntity>)

    @Query("DELETE FROM tachyon_lists WHERE id = :id")
    suspend fun deleteById(id: String)
}
