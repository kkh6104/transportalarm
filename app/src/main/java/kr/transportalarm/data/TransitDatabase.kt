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
        /** 앱에 넣어 둔 DB 를 복사해 쓰는 파일 이름 */
        // 같은 Room 스키마의 지하철 전용 복사본과 구분해 업데이트 설치 시에도 새 DB를 엽니다.
        const val BUNDLED_NAME = "transit-bundled-v2.db"

        @Volatile private var instance: TransitDatabase? = null

        fun hasBundledData(context: Context): Boolean =
            context.assets.list("databases")?.contains("transit.db") == true

        /** 쓸 수 있는 노선 데이터가 있는지(앱에 넣은 것 또는 내려받은 것). */
        fun hasData(context: Context): Boolean =
            hasBundledData(context) || TransitDataStore.activeDownloaded(context) != null ||
                TransitDataStore.hasPending(context)

        fun get(context: Context): TransitDatabase =
            instance ?: synchronized(this) {
                instance ?: open(context.applicationContext).also { instance = it }
            }

        private fun open(context: Context): TransitDatabase {
            // 프로세스가 새로 시작될 때만 내려받은 새 데이터로 바꿉니다(탑승 중에는 바꾸지 않음).
            TransitDataStore.applyPending(context)
            val downloaded = TransitDataStore.activeDownloaded(context)
            val builder = if (downloaded != null) {
                Room.databaseBuilder(context, TransitDatabase::class.java, downloaded)
            } else {
                Room.databaseBuilder(context, TransitDatabase::class.java, BUNDLED_NAME).createFromAsset(ASSET)
            }
            // 노선 데이터는 읽기 전용이므로, 앱 업데이트로 DB 버전이 바뀌면 다시 복사합니다.
            return builder.fallbackToDestructiveMigration(true).build()
        }
    }
}
