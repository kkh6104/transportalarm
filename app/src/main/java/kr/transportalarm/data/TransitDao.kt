package kr.transportalarm.data

import androidx.room.Dao
import androidx.room.Query

data class NearbyStop(
    @androidx.room.ColumnInfo(name = "pattern_id") val patternId: Long,
    val seq: Int,
    val name: String,
    val lat: Double,
    val lng: Double,
)

data class PatternWithRoute(
    @androidx.room.ColumnInfo(name = "pattern_id") val patternId: Long,
    @androidx.room.ColumnInfo(name = "route_id") val routeId: String,
    val type: String,
    @androidx.room.ColumnInfo(name = "route_name") val routeName: String,
    val detail: String,
    val direction: String,
    val circular: Int,
)

@Dao
interface TransitDao {
    @Query(
        """SELECT pattern_id, seq, name, lat, lng FROM pattern_stop
           WHERE lat BETWEEN :minLat AND :maxLat AND lng BETWEEN :minLng AND :maxLng"""
    )
    suspend fun stopsInBox(minLat: Double, maxLat: Double, minLng: Double, maxLng: Double): List<NearbyStop>

    @Query(
        """SELECT p.id AS pattern_id, r.id AS route_id, r.type, r.name AS route_name, r.detail,
                  p.direction, p.circular
           FROM pattern p JOIN route r ON r.id = p.route_id WHERE p.id IN (:ids)"""
    )
    suspend fun patterns(ids: List<Long>): List<PatternWithRoute>

    @Query(
        """SELECT p.id AS pattern_id, r.id AS route_id, r.type, r.name AS route_name, r.detail,
                  p.direction, p.circular
           FROM pattern p JOIN route r ON r.id = p.route_id
           WHERE r.name LIKE '%' || :q || '%'
           ORDER BY length(r.name), r.name, p.id LIMIT 60"""
    )
    suspend fun searchPatterns(q: String): List<PatternWithRoute>

    @Query("SELECT * FROM pattern_stop WHERE pattern_id IN (:ids) ORDER BY pattern_id, seq")
    suspend fun stopsFor(ids: List<Long>): List<PatternStopEntity>

    @Query("SELECT * FROM pattern_stop WHERE pattern_id = :patternId ORDER BY seq")
    suspend fun stops(patternId: Long): List<PatternStopEntity>

    @Query("SELECT value FROM meta WHERE `key` = :key")
    suspend fun meta(key: String): String?

    @Query("SELECT COUNT(*) FROM route")
    suspend fun routeCount(): Int
}
