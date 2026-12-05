package com.freeroot.zapret.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.freeroot.zapret.data.model.TachyonList

@Entity(tableName = "tachyon_lists")
data class TachyonListEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    val category: String,
    val itemCount: Int,
    val isEnabled: Boolean,
    val domains: List<String>,
    val ips: List<String>,
    val isCustomImport: Boolean,
    val lastUpdated: Long
) {
    fun toDomain(): TachyonList {
        return TachyonList(
            id = id,
            name = name,
            category = category,
            itemCount = itemCount,
            isEnabled = isEnabled,
            domains = domains,
            ips = ips,
            isCustomImport = isCustomImport,
            lastUpdated = lastUpdated
        )
    }

    companion object {
        fun fromDomain(list: TachyonList): TachyonListEntity {
            return TachyonListEntity(
                id = list.id,
                name = list.name,
                category = list.category,
                itemCount = list.itemCount,
                isEnabled = list.isEnabled,
                domains = list.domains,
                ips = list.ips,
                isCustomImport = list.isCustomImport,
                lastUpdated = list.lastUpdated
            )
        }
    }
}
