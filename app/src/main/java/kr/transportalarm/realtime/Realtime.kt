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
 * GPS 가 약할 때 쓰는 실시간 운행 정보.
 * 앱에는 API 키를 넣지 않고, Cloudflare Worker 프록시(worker/)를 거쳐 부릅니다.
 * - 버스: {프록시}/bus/positions?routeId=… → 서울시 버스위치정보조회(getBusPosByRtid)
 * - 지하철: {프록시}/subway/positions?line=… → 서울시 지하철 실시간 열차 위치정보(realtimePosition)
 * 프록시 주소(REALTIME_PROXY_URL)가 없으면 아무것도 하지 않습니다.
 */
interface RealtimeSource {
    /** 확인된 진행 위치(plan.stops 의 인덱스) 또는 null */
    suspend fun locate(lastPassed: Int, lastLat: Double?, lastLng: Double?): Int?

    companion object {
        private val proxy = BuildConfig.REALTIME_PROXY_URL.trimEnd('/')

        fun forPlan(plan: TripPlan): RealtimeSource? = when {
            proxy.isBlank() -> null
            plan.isSubway -> SubwayRealtime(plan, proxy)
            else -> BusRealtime(plan, proxy)
        }
    }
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

/** 탑승한 버스를 차량 ID 로 따라갑니다. 처음에는 마지막 확인 위치에 가장 가까운 버스를 고릅니다. */
class BusRealtime(private val plan: TripPlan, private val proxy: String) : RealtimeSource {
    private var vehId: String? = null

    private data class Bus(val vehId: String, val sectOrd: Int, val lat: Double, val lng: Double)

    override suspend fun locate(lastPassed: Int, lastLat: Double?, lastLng: Double?): Int? = runCatching {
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
        val myBus = buses.firstOrNull { it.vehId == vehId } ?: pick(buses, lastPassed, lastLat, lastLng)?.also { vehId = it.vehId }
        myBus ?: return@runCatching null
        // sectOrd 는 노선 전체 순번 기준이므로, 이 방향 정류장 중 srcSeq 가 sectOrd 이하인 마지막 정류장으로 맞춥니다.
        plan.stops.indexOfLast { it.srcSeq in 1..myBus.sectOrd }.takeIf { it >= 0 }
    }.getOrNull()

    private fun pick(buses: List<Bus>, lastPassed: Int, lat: Double?, lng: Double?): Bus? {
        val mySeq = plan.stops[lastPassed].srcSeq
        val near = buses.filter { it.sectOrd in (mySeq - 1)..(mySeq + 3) }
        if (lat == null || lng == null) return near.minByOrNull { it.sectOrd - mySeq }
        return near.minByOrNull { Geo.distanceM(lat, lng, it.lat, it.lng) }
    }
}

/**
 * 열차 번호로 탑승 열차를 따라갑니다. 처음에는 같은 역 근처의 열차를 모두 후보로 두고,
 * 뒤로 가거나 상하행이 바뀐 열차를 걸러 냅니다. 같은 상하행으로 앞으로 두 번 이상 움직인 후보가
 * 하나뿐일 때만 탑승 열차로 확정합니다(반대 방향 열차를 잘못 고르지 않도록).
 */
class SubwayRealtime(private val plan: TripPlan, private val proxy: String) : RealtimeSource {
    internal data class Train(val station: String, val updn: String)
    private data class Candidate(val index: Int, val updn: String, val forwardMoves: Int)

    private val candidates = mutableMapOf<String, Candidate>() // trainNo -> 후보
    private var myTrain: String? = null
    private var myUpdn: String? = null

    override suspend fun locate(lastPassed: Int, lastLat: Double?, lastLng: Double?): Int? = runCatching {
        val line = URLEncoder.encode(realtimeLineName(plan.routeName), "UTF-8")
        val body = httpGet("$proxy/subway/positions?line=$line")
        val arr = JSONObject(body).optJSONArray("realtimePositionList") ?: return@runCatching null
        val trains = (0 until arr.length()).map { arr.getJSONObject(it) }
            .associate { it.optString("trainNo") to Train(normalize(it.optString("statnNm")), it.optString("updnLine")) }
        select(trains, lastPassed)
    }.getOrNull()

    /** 한 번의 위치 목록을 반영하고, 확정된 탑승 열차의 위치(정류장 순번)를 돌려줍니다. */
    internal fun select(trains: Map<String, Train>, lastPassed: Int): Int? {
        fun indexOf(station: String, from: Int) =
            (from.coerceAtLeast(0) until plan.stops.size).firstOrNull { normalize(plan.stops[it].name) == station }

        myTrain?.let { t ->
            val tr = trains[t]
            if (tr != null && tr.updn == myUpdn) {
                indexOf(tr.station, lastPassed - 1)?.let { return it }
            }
            // 열차가 사라졌거나 상하행이 바뀌었으면(종착 후 회차 등) 다시 찾습니다.
            myTrain = null
            candidates.clear()
        }

        val updated = mutableMapOf<String, Candidate>()
        trains.forEach { (no, tr) ->
            if (myUpdn != null && tr.updn != myUpdn) return@forEach
            val idx = indexOf(tr.station, lastPassed - 1) ?: return@forEach
            val prev = candidates[no]
            when {
                prev == null -> if (idx <= lastPassed + 2) updated[no] = Candidate(idx, tr.updn, 0)
                prev.updn != tr.updn || idx < prev.index -> Unit // 반대 방향
                else -> updated[no] = prev.copy(index = idx, forwardMoves = prev.forwardMoves + if (idx > prev.index) 1 else 0)
            }
        }
        candidates.clear(); candidates.putAll(updated)

        val confirmed = updated.filterValues { it.forwardMoves >= CONFIRM_MOVES }
        if (confirmed.size != 1) return null
        val (no, c) = confirmed.entries.first()
        myTrain = no
        myUpdn = c.updn
        return c.index
    }

    /** 노선 데이터의 호선 이름을 실시간 위치 API 가 쓰는 이름으로 바꿉니다. */
    private fun realtimeLineName(name: String) = when (name) {
        "경의선" -> "경의중앙선"
        "우이신설경전철" -> "우이신설선"
        else -> name
    }

    private fun normalize(name: String) = name.substringBefore("(").removeSuffix("역").trim()

    companion object {
        /** 탑승 열차로 확정하기 위해 필요한 앞으로 움직인 횟수 */
        const val CONFIRM_MOVES = 2
    }
}
