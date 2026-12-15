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
 * 노선 진행 방향과 반대로 움직이는 열차를 걸러 냅니다.
 */
class SubwayRealtime(private val plan: TripPlan, private val proxy: String) : RealtimeSource {
    private val candidates = mutableMapOf<String, Int>() // trainNo -> index
    private var myTrain: String? = null

    override suspend fun locate(lastPassed: Int, lastLat: Double?, lastLng: Double?): Int? = runCatching {
        val line = URLEncoder.encode(realtimeLineName(plan.routeName), "UTF-8")
        val body = httpGet("$proxy/subway/positions?line=$line")
        val arr = JSONObject(body).optJSONArray("realtimePositionList") ?: return@runCatching null
        val trains = (0 until arr.length()).map { arr.getJSONObject(it) }
            .associate { it.optString("trainNo") to normalize(it.optString("statnNm")) }

        fun indexOf(station: String, from: Int) =
            (from.coerceAtLeast(0) until plan.stops.size).firstOrNull { normalize(plan.stops[it].name) == station }

        myTrain?.let { t ->
            val st = trains[t] ?: run { myTrain = null; return@let }
            return@runCatching indexOf(st, lastPassed - 1)
        }

        // 후보 갱신: 뒤로 간 열차는 반대 방향이므로 제외
        val updated = mutableMapOf<String, Int>()
        trains.forEach { (no, st) ->
            val idx = indexOf(st, lastPassed - 1) ?: return@forEach
            if (idx > lastPassed + 2) return@forEach
            val prev = candidates[no]
            if (prev == null || idx >= prev) updated[no] = idx
        }
        candidates.clear(); candidates.putAll(updated)
        val moved = updated.filter { (no, idx) -> idx > lastPassed }
        if (updated.size == 1 || moved.size == 1) myTrain = (if (moved.size == 1) moved else updated).keys.first()
        myTrain?.let { updated[it] }
    }.getOrNull()

    /** 노선 데이터의 호선 이름을 실시간 위치 API 가 쓰는 이름으로 바꿉니다. */
    private fun realtimeLineName(name: String) = when (name) {
        "경의선" -> "경의중앙선"
        "우이신설경전철" -> "우이신설선"
        else -> name
    }

    private fun normalize(name: String) = name.substringBefore("(").removeSuffix("역").trim()
}
