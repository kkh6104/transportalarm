package kr.transportalarm.tracking

import kr.transportalarm.data.PatternWithRoute
import kr.transportalarm.data.TransitDao

data class RouteCandidate(
    val pattern: PatternWithRoute,
    /** 가장 가까운 정류장의 seq (탑승 정류장 후보) */
    val boardSeq: Int,
    val boardStopName: String,
    val nextStopName: String,
    val distanceM: Double,
    /** 이동 방향과 노선 진행 방향의 차이(°). 방향을 모르면 null */
    val headingDiff: Double?,
)

/**
 * 현재 위치(와 이동 방향)를 주변 노선의 정류장 순서와 비교해 탑승 노선 후보를 고릅니다.
 * 같은 길을 달리는 노선이 여럿이면 모두 보여 주고 사용자가 노선 번호·방면으로 고릅니다.
 */
class CandidateFinder(private val dao: TransitDao) {

    suspend fun find(lat: Double, lng: Double, heading: Double?, radiusM: Double = 300.0): List<RouteCandidate> {
        val dLat = radiusM / 111_320.0
        val dLng = radiusM / Geo.mPerDegLng(lat)
        val near = dao.stopsInBox(lat - dLat, lat + dLat, lng - dLng, lng + dLng)
        if (near.isEmpty()) return emptyList()

        val nearestByPattern = near.groupBy { it.patternId }
            .mapValues { (_, list) -> list.minBy { Geo.distanceM(lat, lng, it.lat, it.lng) } }
        val ids = nearestByPattern.keys.toList()
        val patterns = ids.chunked(500).flatMap { dao.patterns(it) }.associateBy { it.patternId }
        val allStops = ids.chunked(500).flatMap { dao.stopsFor(it) }.groupBy { it.patternId }

        return nearestByPattern.mapNotNull { (pid, nearest) ->
            val pattern = patterns[pid] ?: return@mapNotNull null
            val stops = allStops[pid] ?: return@mapNotNull null
            val idx = stops.indexOfFirst { it.seq == nearest.seq }
            if (idx < 0) return@mapNotNull null
            val nextIdx = when {
                idx + 1 < stops.size -> idx + 1
                pattern.circular == 1 -> 0
                else -> return@mapNotNull null // 종점: 더 갈 곳이 없음
            }
            val cur = stops[idx]; val next = stops[nextIdx]
            val routeBearing = Geo.bearing(cur.lat, cur.lng, next.lat, next.lng)
            RouteCandidate(
                pattern = pattern,
                boardSeq = cur.seq,
                boardStopName = cur.name,
                nextStopName = next.name,
                distanceM = Geo.distanceM(lat, lng, cur.lat, cur.lng),
                headingDiff = heading?.let { Geo.angleDiff(it, routeBearing) },
            )
        }
            // 이동 방향을 알면 반대 방향(90° 초과) 노선은 뒤로 보냅니다.
            .sortedWith(compareBy({ (it.headingDiff ?: 0.0) > 90 }, { score(it) }))
            .take(40)
    }

    private fun score(c: RouteCandidate) = c.distanceM + (c.headingDiff ?: 0.0) * 2
}
