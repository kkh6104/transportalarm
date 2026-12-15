package kr.transportalarm.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [RouteEntity::class, PatternEntity::class, PatternStopEntity::class, MetaEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class TransitDatabase : RoomDatabase() {
    abstract fun dao(): TransitDao

    companion object {
        const val ASSET = "databases/transit.db"

        @Volatile private var instance: TransitDatabase? = null

        /** tools/build_transit_db.py 로 만든 DB가 assets 에 없으면 null. */
        fun hasBundledData(context: Context): Boolean =
            context.assets.list("databases")?.contains("transit.db") == true

        fun get(context: Context): TransitDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context.applicationContext, TransitDatabase::class.java, "transit.db")
                    .createFromAsset(ASSET)
                    // 노선 데이터는 읽기 전용이므로, 앱 업데이트로 DB 버전이 바뀌면 assets 에서 다시 복사합니다.
                    .fallbackToDestructiveMigration(true)
                    .build()
                    .also { instance = it }
            }
    }
}
