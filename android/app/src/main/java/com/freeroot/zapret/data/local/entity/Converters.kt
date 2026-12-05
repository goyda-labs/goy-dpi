package com.freeroot.zapret.data.local.entity

import androidx.room.TypeConverter
import com.freeroot.zapret.data.model.ConnectionMode
import com.freeroot.zapret.data.model.StrategyMode
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

class Converters {
    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val stringListType = Types.newParameterizedType(List::class.java, String::class.java)
    private val stringListAdapter = moshi.adapter<List<String>>(stringListType)

    @TypeConverter
    fun fromStringList(list: List<String>?): String {
        return stringListAdapter.toJson(list ?: emptyList())
    }

    @TypeConverter
    fun toStringList(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            stringListAdapter.fromJson(json) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    @TypeConverter
    fun fromStrategyMode(mode: StrategyMode?): String = mode?.name ?: StrategyMode.ZAPRET.name

    @TypeConverter
    fun toStrategyMode(name: String?): StrategyMode = try {
        if (name != null) StrategyMode.valueOf(name) else StrategyMode.ZAPRET
    } catch (e: Exception) {
        StrategyMode.ZAPRET
    }

    @TypeConverter
    fun fromConnectionMode(mode: ConnectionMode?): String = mode?.name ?: ConnectionMode.VPN_ONLY.name

    @TypeConverter
    fun toConnectionMode(name: String?): ConnectionMode = try {
        if (name != null) ConnectionMode.valueOf(name) else ConnectionMode.VPN_ONLY
    } catch (e: Exception) {
        ConnectionMode.VPN_ONLY
    }
}
