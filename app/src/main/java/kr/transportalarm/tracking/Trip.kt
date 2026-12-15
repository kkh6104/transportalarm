package kr.transportalarm.tracking

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class AlarmMode(val label: String) { SOUND("소리"), VIBRATE("진동"), BOTH("소리와 진동") }

data class AlarmConfig(
    val stopsBefore: Int = 2,
    val mode: AlarmMode = AlarmMode.BOTH,
    val durationMin: Int = 1,
)

/** 탑승 한 번의 설정. 서비스가 다시 시작돼도 복원할 수 있게 저장합니다. */
data class TripPlan(
    val routeId: String,
    val routeType: String,
    val routeName: String,
    val direction: String,
    /** 탑승 정류장부터 시작하는 정류장 목록(순환선은 한 바퀴 펼친 목록) */
    val stops: List<TripStop>,
    val destIndex: Int,
    val alarm: AlarmConfig,
    val startedAt: Long = System.currentTimeMillis(),
) {
    val destination get() = stops[destIndex]
    val isSubway get() = routeType == "SUBWAY"

    fun toJson(): String = JSONObject().apply {
        put("routeId", routeId); put("routeType", routeType); put("routeName", routeName)
        put("direction", direction); put("destIndex", destIndex); put("startedAt", startedAt)
        put("stopsBefore", alarm.stopsBefore); put("mode", alarm.mode.name); put("durationMin", alarm.durationMin)
        put("stops", JSONArray().apply {
            stops.forEach { s -> put(JSONObject().put("n", s.name).put("a", s.lat).put("o", s.lng).put("q", s.srcSeq)) }
        })
    }.toString()

    companion object {
        fun fromJson(json: String): TripPlan {
            val o = JSONObject(json)
            val arr = o.getJSONArray("stops")
            val stops = (0 until arr.length()).map {
                val s = arr.getJSONObject(it)
                TripStop(s.getString("n"), s.getDouble("a"), s.getDouble("o"), s.getInt("q"))
            }
            return TripPlan(
                routeId = o.getString("routeId"), routeType = o.getString("routeType"),
                routeName = o.getString("routeName"), direction = o.getString("direction"),
                stops = stops, destIndex = o.getInt("destIndex"),
                alarm = AlarmConfig(o.getInt("stopsBefore"), AlarmMode.valueOf(o.getString("mode")), o.getInt("durationMin")),
                startedAt = o.getLong("startedAt"),
            )
        }
    }
}

enum class Signal { GOOD, WEAK, LOST, REALTIME }

data class TripStatus(
    val plan: TripPlan,
    val lastPassed: Int,
    val signal: Signal,
    /** 마지막으로 위치를 확인한 시각(ms) */
    val lastFixAt: Long?,
    val lastFixAccuracyM: Float?,
    val alarmFired: Boolean,
    val alarmRinging: Boolean,
    val arrived: Boolean,
) {
    val remaining get() = (plan.destIndex - lastPassed).coerceAtLeast(0)
    val nextStop get() = plan.stops.getOrNull(lastPassed + 1)
    val lastStop get() = plan.stops[lastPassed]
}

/** 진행 중인 탑승 상태. 서비스가 갱신하고 화면이 구독합니다. */
object TripStore {
    private val _status = MutableStateFlow<TripStatus?>(null)
    val status: StateFlow<TripStatus?> = _status.asStateFlow()

    fun set(status: TripStatus?) { _status.value = status }

    private const val PREFS = "trip"
    fun savePlan(context: Context, plan: TripPlan?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (plan == null) remove("plan") else putString("plan", plan.toJson())
            remove("progress")
        }.apply()
    }

    /** 진행 위치와 알람 발동 여부. 서비스가 다시 시작돼도 처음부터 세거나 알람을 다시 울리지 않게 합니다. */
    data class Progress(val lastPassed: Int, val alarmFired: Boolean)

    fun saveProgress(context: Context, plan: TripPlan, progress: Progress) {
        val json = JSONObject().put("startedAt", plan.startedAt)
            .put("lastPassed", progress.lastPassed).put("alarmFired", progress.alarmFired)
        // 알람 발동 직후 프로세스가 죽어도 남도록 바로 기록합니다.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("progress", json.toString()).commit()
    }

    fun loadProgress(context: Context, plan: TripPlan): Progress? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("progress", null)?.let {
            runCatching {
                val o = JSONObject(it)
                if (o.getLong("startedAt") != plan.startedAt) null
                else Progress(o.getInt("lastPassed").coerceIn(0, plan.stops.size - 1), o.getBoolean("alarmFired"))
            }.getOrNull()
        }

    fun loadPlan(context: Context): TripPlan? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("plan", null)
            ?.let { runCatching { TripPlan.fromJson(it) }.getOrNull() }
}

/** 마지막으로 쓴 알람 설정을 기억합니다. */
object AlarmPrefs {
    private const val PREFS = "alarm"
    fun load(context: Context): AlarmConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AlarmConfig(
            p.getInt("stopsBefore", 2),
            runCatching { AlarmMode.valueOf(p.getString("mode", "BOTH")!!) }.getOrDefault(AlarmMode.BOTH),
            p.getInt("durationMin", 1),
        )
    }
    fun save(context: Context, c: AlarmConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("stopsBefore", c.stopsBefore).putString("mode", c.mode.name).putInt("durationMin", c.durationMin)
            .apply()
    }
}
