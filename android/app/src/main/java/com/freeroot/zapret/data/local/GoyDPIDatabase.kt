package com.freeroot.zapret.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.freeroot.zapret.data.local.dao.AmneziaWgDao
import com.freeroot.zapret.data.local.dao.ConnectionProfileDao
import com.freeroot.zapret.data.local.dao.RoutingRuleDao
import com.freeroot.zapret.data.local.dao.TachyonListDao
import com.freeroot.zapret.data.local.dao.TgWsProxyDao
import com.freeroot.zapret.data.local.dao.ZapretDao
import com.freeroot.zapret.data.local.entity.AmneziaWgProfileEntity
import com.freeroot.zapret.data.local.entity.ConnectionProfileEntity
import com.freeroot.zapret.data.local.entity.Converters
import com.freeroot.zapret.data.local.entity.RoutingRuleEntity
import com.freeroot.zapret.data.local.entity.TachyonListEntity
import com.freeroot.zapret.data.local.entity.TgWsProxyProfileEntity
import com.freeroot.zapret.data.local.entity.ZapretProfileEntity

@Database(
    entities = [
        AmneziaWgProfileEntity::class,
        ZapretProfileEntity::class,
        TgWsProxyProfileEntity::class,
        ConnectionProfileEntity::class,
        RoutingRuleEntity::class,
        TachyonListEntity::class
    ],
    version = 5,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class GoyDPIDatabase : RoomDatabase() {

    abstract fun amneziaWgDao(): AmneziaWgDao
    abstract fun zapretDao(): ZapretDao
    abstract fun tgWsProxyDao(): TgWsProxyDao
    abstract fun connectionProfileDao(): ConnectionProfileDao
    abstract fun routingRuleDao(): RoutingRuleDao
    abstract fun tachyonListDao(): TachyonListDao

    companion object {
        private val migration4To5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE amnezia_wg_profiles ADD COLUMN noiseHeaderRanges TEXT")
                db.execSQL("ALTER TABLE amnezia_wg_profiles ADD COLUMN noiseI5 TEXT")
            }
        }

        private val instances = mutableMapOf<String, GoyDPIDatabase>()

        @Synchronized
        fun getInstance(context: Context, networkProfileId: String): GoyDPIDatabase =
            instances.getOrPut(networkProfileId) {
                Room.databaseBuilder(
                    context.applicationContext,
                    GoyDPIDatabase::class.java,
                    if (networkProfileId == NetworkProfiles.HOME) "zapret_database.db"
                    else "zapret_database_$networkProfileId.db"
                )
                .addMigrations(migration4To5)
                .fallbackToDestructiveMigration(true)
                .build()
            }
    }
}
