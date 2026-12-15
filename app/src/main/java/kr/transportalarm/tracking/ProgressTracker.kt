package kr.transportalarm.tracking

data class TripStop(val name: String, val lat: Double, val lng: Double, val srcSeq: Int)

/**
 * 위치를 노선의 정류장 순서와 대조해 "마지막으로 지난(또는 정차 중인) 정류장" 위치를 갱신합니다.
 * 진행은 앞으로만 움직이며(되돌아가지 않음), 한 번에 살펴보는 구간은 현재 위치 근처로 제한합니다.
 */
class ProgressTracker(
    private val stops: List<TripStop>,
    startIndex: Int,
) {
    var lastPassed: Int = startIndex
        private set

    enum class Match { ON_ROUTE, OFF_ROUTE }

    /** 위치 한 번을 반영하고 노선 위에 있다고 판단했는지 돌려줍니다. */
    fun update(lat: Double, lng: Double, accuracyM: Float): Match {
        if (stops.size < 2) return Match.OFF_ROUTE
        val from = (lastPassed - 1).coerceAtLeast(0)
        val to = (lastPassed + LOOKAHEAD_SEGMENTS).coerceAtMost(stops.size - 2)
        var bestK = -1
        var best: Geo.Projection? = null
        for (k in from..to) {
            val a = stops[k]; val b = stops[k + 1]
            val p = Geo.project(lat, lng, a.lat, a.lng, b.lat, b.lng)
            if (best == null || p.distanceM < best.distanceM) { best = p; bestK = k }
        }
        val limit = maxOf(MAX_OFF_ROUTE_M, accuracyM * 1.5)
        if (best == null || best.distanceM > limit) return Match.OFF_ROUTE

        val next = stops[bestK + 1]
        val nearNext = Geo.distanceM(lat, lng, next.lat, next.lng) < AT_STOP_M
        val passed = if (best.t >= PASS_RATIO || nearNext) bestK + 1 else bestK
        if (passed > lastPassed) lastPassed = passed
        return Match.ON_ROUTE
    }

    /** 실시간 운행 정보로 확인한 진행 위치를 반영합니다(앞으로만). */
    fun advanceTo(index: Int) {
        if (index in (lastPassed + 1) until stops.size) lastPassed = index
    }

    companion object {
        const val LOOKAHEAD_SEGMENTS = 10
        const val MAX_OFF_ROUTE_M = 250.0
        const val AT_STOP_M = 50.0
        const val PASS_RATIO = 0.85
    }
}
