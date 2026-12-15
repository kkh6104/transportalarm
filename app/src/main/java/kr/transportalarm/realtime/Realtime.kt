package kr.transportalarm.realtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.transportalarm.BuildConfig
import kr.transportalarm.tracking.Geo
import kr.transportalarm.tracking.TripPlan
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 실시간 운행 정보. GPS 가 잡히는 동안에는 내가 탄 차량을 찾아 두고, GPS 가 약해지면 그 차량의 위치로 진행을 보완합니다.
 * 앱에는 API 키를 넣지 않고, Cloudflare Worker 프록시(worker/)를 거쳐 부릅니다.
 * - 버스: {프록시}/bus/positions?routeId=… → 서울시 버스위치정보조회(getBusPosByRtid)
 * - 지하철: {프록시}/subway/positions?line=… → 서울시 지하철 실시간 열차 위치정보(realtimePosition)
 * 프록시 주소(REALTIME_PROXY_URL)가 없으면 아무것도 하지 않습니다.
 */
interface RealtimeSource {
    /** 위치 목록을 한 번 받아 반영하고, 내가 탄 것으로 확정한 차량의 진행 위치(plan.stops 의 인덱스)를 돌려줍니다. */
    suspend fun poll(current: () -> RealtimeContext): Int?

    /** 확정한 차량(버스 차량 ID, 열차 번호). 서비스가 다시 시작될 때 복원하려고 저장합니다. */
    var vehicle: String?
    val diagnostic: String get() = ""

    companion object {
        private val proxy = BuildConfig.REALTIME_PROXY_URL.trimEnd('/')

        fun forPlan(plan: TripPlan): RealtimeSource? = when {
            proxy.isBlank() -> null
            plan.isSubway -> SubwayRealtime(plan, proxy)
            else -> BusRealtime(plan, proxy)
        }
    }
}

/**
 * @param lastPassed 지금까지 확인한 마지막 정류장
 * @param gpsFresh lastPassed 와 lat/lng 가 방금 GPS 로 확인한 값인지
 * @param sinceFixMs 마지막으로 GPS 로 확인한 뒤 지난 시간
 * @param sinceVehicleMs 확정한 차량을 마지막으로 확인한 뒤 지난 시간
 */
data class RealtimeContext(
    val lastPassed: Int,
    val gpsFresh: Boolean,
    val sinceFixMs: Long,
    val lat: Double? = null,
    val lng: Double? = null,
    val sinceVehicleMs: Long = 0,
) {
    fun maxAdvance(msPerStop: Long): Int =
        maxOf(3, 1 + (sinceVehicleMs.coerceIn(0, 24 * 60 * 60_000L) / msPerStop).toInt())
}

internal data class VehicleObservation(val index: Int?, val context: RealtimeContext) {
    val advanceTo get() = if (context.gpsFresh) null else index
}

/** 응답 대기 중 GPS가 복구되면 차량 식별 결과만 유지하고 진행 위치는 GPS에 맡깁니다. */
internal suspend fun RealtimeSource?.pollForProgress(current: () -> RealtimeContext): VehicleObservation {
    val index = this?.poll(current)
    return VehicleObservation(index, current())
}

private suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.connectTimeout = 8000
    conn.readTimeout = 8000
    try {
        conn.inputStream.bufferedReader().use { it.readText() }
    } finally {
        conn.disconnect()
    }
}

/**
 * 탑승한 버스를 차량 ID 로 따라갑니다. 처음에는 GPS 위치와 가까운 버스를 고르고,
 * 이후에는 위치 정보가 늦게 도착해도 정류장 순번이 맞는 동안 차량을 유지합니다.
 */
class BusRealtime(private val plan: TripPlan, private val proxy: String) : RealtimeSource {
    override var vehicle: String? = null
    override var diagnostic: String = ""
        private set

    internal data class Bus(val vehId: String, val sectOrd: Int, val lat: Double, val lng: Double)

    override suspend fun poll(current: () -> RealtimeContext): Int? = runCatching {
        diagnostic = "버스 목록 없음"
        val body = httpGet("$proxy/bus/positions?routeId=${URLEncoder.encode(plan.routeId, "UTF-8")}")
        val items = JSONObject(body).optJSONObject("msgBody")?.optJSONArray("itemList") ?: return@runCatching null
        val buses = (0 until items.length()).map { items.getJSONObject(it) }.mapNotNull {
            Bus(
                it.optString("vehId"),
                it.optString("sectOrd").toIntOrNull() ?: return@mapNotNull null,
                it.optString("gpsY").toDoubleOrNull() ?: return@mapNotNull null,
                it.optString("gpsX").toDoubleOrNull() ?: return@mapNotNull null,
            )
        }
        select(buses.filter { it.vehId.isNotBlank() }, current())
    }.onFailure { diagnostic = "조회 실패 ${it.javaClass.simpleName}" }.getOrNull()

    internal fun select(buses: List<Bus>, ctx: RealtimeContext): Int? {
        val known = vehicle?.let { id -> buses.firstOrNull { it.vehId == id } }
        val seq = plan.stops[ctx.lastPassed].srcSeq
        val bus = when {
            // 위치 API가 늦어도 정류장 순번이 맞으면 기존 차량을 유지합니다.
            ctx.gpsFresh && known != null && known.sectOrd - seq in NEARBY_SEQUENCE -> known
            !ctx.gpsFresh && vehicle != null -> known
            else -> pick(buses, seq, ctx.lat, ctx.lng)
        }
        if (bus == null) {
            diagnostic = when {
                vehicle != null -> "확정 차량 응답 누락 또는 순번 불일치"
                ctx.lat == null || ctx.lng == null -> "GPS 위치 대기"
                else -> "150m 이내 정류장 순번 일치 차량 없음"
            }
            if (ctx.gpsFresh) vehicle = null
            return null
        }
        diagnostic = "버스 순번 ${bus.sectOrd} · 이동 범위 이탈"
        if (bus.sectOrd > plan.stops.last().srcSeq) {
            vehicle = null
            return null
        }
        val index = plan.stops.indexOfLast { it.srcSeq in 1..bus.sectOrd }
        // 첫 탑승 정류장 직전의 차량은 잘라낸 경로에 아직 포함되지 않습니다.
        if (index < 0 && ctx.lastPassed == 0 && bus.sectOrd == seq - 1) {
            diagnostic = "탑승 정류장 직전"
            return null
        }
        if (index < 0 || index - ctx.lastPassed !in -1..ctx.maxAdvance(30_000L)) {
            vehicle = null
            return null
        }
        diagnostic = "버스 순번 ${bus.sectOrd} · " + if (bus == known) "유지" else "식별"
        vehicle = bus.vehId
        return index
    }

    private fun pick(buses: List<Bus>, seq: Int, lat: Double?, lng: Double?): Bus? {
        if (lat == null || lng == null) return null
        val near = buses.filter { it.sectOrd - seq in NEARBY_SEQUENCE }
        return near.minByOrNull { Geo.distanceM(lat, lng, it.lat, it.lng) }
            ?.takeIf { Geo.distanceM(lat, lng, it.lat, it.lng) < BUS_MATCH_M }
    }

    companion object {
        private val NEARBY_SEQUENCE = -1..3
        /** GPS 로 버스를 맞출 때 허용하는 거리 */
        const val BUS_MATCH_M = 150.0
    }
}

/**
 * 열차 번호로 탑승 열차를 따라갑니다.
 *
 * 방향: 2호선 순환은 고른 방향 이름으로 상하행 값(updnLine)을 정합니다(서울시 명세: 0 내선, 1 외선).
 * 그 밖의 노선은 종착역이 내 진행 방향 앞쪽에 있는 열차들의 상하행 값을 이번 탑승의 방향으로 배우고,
 * 다른 값의 열차는 후보에서 뺍니다.
 *
 * 식별:
 * - GPS 가 잡히는 동안: 열차 역이 내 마지막 정류장과 같은 순간을 셉니다. 앞·뒤 열차는 곧 두 정거장 이상 벌어져 빠집니다.
 *   서로 다른 두 정류장에서 맞은 열차가 하나뿐이면 확정합니다.
 * - GPS 가 끊긴 뒤: 지난 시간만큼 갈 수 있는 범위(1분에 약 1역) 안의 열차를 후보로 두고,
 *   후보가 하나뿐이고 앞으로 두 번 이상 움직였을 때만 확정합니다. 둘 이상이면 확정하지 않습니다.
 * 한 번에 너무 많이 건너뛰거나 뒤로 가는 열차는 빼고, 확정한 열차가 GPS 위치와 어긋나면 확정을 풉니다.
 */
class SubwayRealtime(private val plan: TripPlan, private val proxy: String) : RealtimeSource {
    internal data class Train(val station: String, val updn: String, val terminal: String = "")
    private data class Candidate(val index: Int, val forwardMoves: Int)
    private data class Match(val hits: Set<Int>)

    override var vehicle: String? = null
    override var diagnostic: String = ""
        private set
    internal var learnedUpdn: String? = null
    private var pendingUpdn: String? = null
    private var lastIndex: Int? = null
    private val gpsMatches = mutableMapOf<String, Match>()
    private val blind = mutableMapOf<String, Candidate>()

    /** 고른 방향 이름으로 정한 상하행(서울시 명세: 0 상행·내선, 1 하행·외선) */
    private val namedUpdn: String? = when {
        "내선" in plan.direction -> "0"
        "외선" in plan.direction -> "1"
        else -> null
    }

    override suspend fun poll(current: () -> RealtimeContext): Int? = runCatching {
        diagnostic = "열차 목록 없음"
        val line = URLEncoder.encode(realtimeLineName(plan.routeName), "UTF-8")
        val body = httpGet("$proxy/subway/positions?line=$line")
        val arr = JSONObject(body).optJSONArray("realtimePositionList") ?: return@runCatching null
        val trains = (0 until arr.length()).map { arr.getJSONObject(it) }.associate {
            it.optString("trainNo") to Train(
                normalize(it.optString("statnNm")), it.optString("updnLine"), normalize(it.optString("statnTnm")),
            )
        }
        select(trains, current())
    }.onFailure { diagnostic = "조회 실패 ${it.javaClass.simpleName}" }.getOrNull()

    private fun indexOf(station: String, from: Int) =
        (from.coerceAtLeast(0) until plan.stops.size).firstOrNull { normalize(plan.stops[it].name) == station }

    /** 종착역이 열차 위치보다 앞(내 진행 방향)에 있는 열차들의 상하행이 모두 같으면 그 값을 돌려줍니다. */
    private fun learnUpdn(trains: Map<String, Train>, from: Int): String? {
        val seen = trains.values.mapNotNull { tr ->
            if (tr.updn !in listOf("0", "1") || tr.terminal.isBlank()) return@mapNotNull null
            val idx = indexOf(tr.station, from) ?: return@mapNotNull null
            val t = indexOf(tr.terminal, idx + 1) ?: return@mapNotNull null
            tr.updn.takeIf { t > idx }
        }.toSet()
        return seen.singleOrNull()
    }

    private fun clearTrain() {
        vehicle = null
        lastIndex = null
        gpsMatches.clear()
        blind.clear()
    }

    private fun resolveDirection(trains: Map<String, Train>, from: Int): String? {
        val observed = learnUpdn(trains, from)
        // 상하행이 두 번 연속 다르게 관측되면 기존 열차와 후보를 버리고 다시 찾습니다.
        if (observed != null && learnedUpdn != null && observed != learnedUpdn) {
            if (pendingUpdn != observed) {
                pendingUpdn = observed
                return null
            }
            clearTrain()
        }
        pendingUpdn = null
        if (observed != null) learnedUpdn = observed
        return learnedUpdn
    }

    internal fun select(trains: Map<String, Train>, ctx: RealtimeContext): Int? {
        val lp = ctx.lastPassed
        // 2호선 순환은 펼친 목록에서 양방향 종착역이 모두 앞에 보이므로 방향 이름을 먼저 씁니다.
        val expected = namedUpdn ?: resolveDirection(trains, lp - 1)
        if (expected == null) {
            diagnostic = pendingUpdn?.let { "방향 변경 재확인 중 · $it" } ?: "방향 판별 대기"
            return null
        }
        diagnostic = "상하행 $expected"
        val usable = trains.filter { (no, tr) -> no.isNotBlank() && tr.updn == expected }
            .mapNotNull { (no, tr) -> indexOf(tr.station, lp - 1)?.let { no to it } }.toMap()

        // 확정한 열차 따라가기
        vehicle?.let { no ->
            val idx = usable[no]
            // 복원 직후에는 저장된 진행 위치를 기준으로 검사합니다.
            val prev = lastIndex ?: lp
            if (idx != null && idx >= prev && idx - prev <= ctx.maxAdvance(MS_PER_STATION) &&
                (!ctx.gpsFresh || idx - lp in -1..1)) {
                lastIndex = idx
                return idx
            }
            clearTrain()
            if (idx != null) {
                diagnostic += " · 위치 불일치로 확정 해제"
                return null
            }
        }

        if (ctx.gpsFresh) {
            blind.clear()
            // 내 마지막 정류장과 같은 역에 있는 열차를 셉니다. 두 정거장 이상 벌어지면 다른 열차입니다.
            val next = mutableMapOf<String, Match>()
            usable.forEach { (no, idx) ->
                val off = idx - lp
                if (off !in -1..1) return@forEach
                val m = gpsMatches[no] ?: Match(emptySet())
                next[no] = if (off == 0) Match(m.hits + lp) else m
            }
            gpsMatches.clear(); gpsMatches.putAll(next)
            diagnostic += " · GPS 후보 ${next.size}대"
            val confirmed = next.filterValues { it.hits.size >= GPS_MATCH_STOPS }
            if (confirmed.size == 1 && next.count { it.value.hits.isNotEmpty() } == 1) {
                vehicle = confirmed.keys.first()
                lastIndex = usable[vehicle]
            }
            return null
        }

        // GPS 가 끊긴 상태: 시간상 갈 수 있는 범위 안의 열차만 후보로 둡니다.
        gpsMatches.clear()
        val reach = lp + 1 + (ctx.sinceFixMs / MS_PER_STATION).toInt()
        val next = mutableMapOf<String, Candidate>()
        usable.forEach { (no, idx) ->
            if (idx > reach) return@forEach
            val prev = blind[no]
            when {
                prev == null -> if (idx >= lp - 1) next[no] = Candidate(idx, 0)
                idx < prev.index || idx - prev.index > MAX_STEP -> Unit
                else -> next[no] = Candidate(idx, prev.forwardMoves + if (idx > prev.index) 1 else 0)
            }
        }
        blind.clear(); blind.putAll(next)
        diagnostic += " · 후보 ${next.size}대"
        val only = next.entries.singleOrNull() ?: return null
        diagnostic += " · 전진 ${only.value.forwardMoves}회"
        if (only.value.forwardMoves < CONFIRM_MOVES) return null
        vehicle = only.key
        lastIndex = only.value.index
        return only.value.index
    }

    /** 노선 데이터의 호선 이름을 실시간 위치 API 가 쓰는 이름으로 바꿉니다. */
    private fun realtimeLineName(name: String) = when (name) {
        "경의선" -> "경의중앙선"
        "우이신설경전철" -> "우이신설선"
        else -> name
    }

    private fun normalize(name: String) = name.substringBefore("(").removeSuffix("역").trim()

    companion object {
        /** GPS 없이 확정하려면 필요한 앞으로 움직인 횟수 */
        const val CONFIRM_MOVES = 2
        /** GPS 로 확정하려면 열차가 내 위치와 맞아야 하는 서로 다른 정류장 수 */
        const val GPS_MATCH_STOPS = 2
        /** 한 번 조회 사이에 열차가 움직일 수 있는 최대 정거장 수 */
        const val MAX_STEP = 3
        /** GPS 가 끊긴 뒤 열차가 한 정거장 가는 데 걸린다고 보는 가장 짧은 시간 */
        const val MS_PER_STATION = 60_000L
    }
}
