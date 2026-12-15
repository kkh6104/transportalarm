package kr.transportalarm.tracking

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class AlarmMode(val label: String) { SOUND("소리"), VIBRATE("진동"), BOTH("소리와 진동") }

enum class AudioOutput(val label: String) {
    PREFER("이어폰 우선"), ONLY("이어폰 전용"), SYSTEM("시스템 알람");

    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.name == value } ?: PREFER
    }
}

data class AlarmConfig(
    val stopsBefore: Int = 2,
    val mode: AlarmMode = AlarmMode.BOTH,
    val durationMin: Int = 1,
    val output: AudioOutput = AudioOutput.PREFER,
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
        put("line2DirectionFixed", true)
        put("direction", direction); put("destIndex", destIndex); put("startedAt", startedAt)
        put("output", alarm.output.name)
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
            val direction = o.getString("direction")
            val legacyLoop = o.getString("routeId") == "SUBWAY_2호선" && !o.optBoolean("line2DirectionFixed")
            return TripPlan(
                routeId = o.getString("routeId"), routeType = o.getString("routeType"),
                routeName = o.getString("routeName"), direction = when {
                    legacyLoop && direction == "외선순환" -> "내선순환"
                    legacyLoop && direction == "내선순환" -> "외선순환"
                    else -> direction
                },
                stops = stops, destIndex = o.getInt("destIndex"),
                alarm = AlarmConfig(o.getInt("stopsBefore"), AlarmMode.valueOf(o.getString("mode")), o.getInt("durationMin"),
                    AudioOutput.parse(o.optString("output"))),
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

    fun loadPlan(context: Context): TripPlan? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("plan", null)
            ?.let { runCatching { TripPlan.fromJson(it) }.getOrNull() }

    fun saveProgress(context: Context, plan: TripPlan, progress: TripProgress) {
        val o = JSONObject().put("startedAt", plan.startedAt)
            .put("lastPassed", progress.lastPassed).put("alarmFired", progress.alarmFired)
            .put("alarmDone", progress.alarmDone)
            .put("vibrationFallback", progress.vibrationFallback)
            .put("headsetStarted", progress.headsetStarted)
        progress.alarmStartedAt?.let { o.put("alarmStartedAt", it) }
        progress.vehicle?.let { o.put("vehicle", it) }
        progress.vehicleAt?.let { o.put("vehicleAt", it) }
        progress.updn?.let { o.put("updn", it) }
        progress.lastFixAt?.let { o.put("lastFixAt", it) }
        // 알람 발동 직후 프로세스가 죽어도 남도록 바로 기록합니다.
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("progress", o.toString()).commit()
    }

    fun loadProgress(context: Context, plan: TripPlan): TripProgress? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("progress", null)?.let {
            runCatching {
                val o = JSONObject(it)
                if (o.getLong("startedAt") != plan.startedAt) null
                else TripProgress(
                    lastPassed = o.getInt("lastPassed").coerceIn(0, plan.stops.size - 1),
                    alarmFired = o.getBoolean("alarmFired"),
                    alarmStartedAt = if (o.has("alarmStartedAt")) o.getLong("alarmStartedAt") else null,
                    alarmDone = o.optBoolean("alarmDone", o.getBoolean("alarmFired")),
                    vibrationFallback = o.optBoolean("vibrationFallback"),
                    headsetStarted = o.optBoolean("headsetStarted"),
                    vehicle = o.optString("vehicle").ifBlank { null },
                    vehicleAt = o.optLong("vehicleAt").takeIf { it > 0 },
                    updn = o.optString("updn").takeIf { it == "0" || it == "1" },
                    lastFixAt = if (o.has("lastFixAt")) o.getLong("lastFixAt") else null,
                )
            }.getOrNull()
        }
}

/**
 * 서비스가 다시 시작돼도 이어 가기 위해 저장하는 탑승 진행 상태.
 * @param alarmStartedAt 알람을 울리기 시작한 시각. 재생 전에 기록합니다.
 * @param alarmDone 알람이 끝났는지(사용자가 껐거나 지정 시간이 지남)
 * @param vehicle 실시간 정보로 확정한 차량(버스 차량 ID, 열차 번호)
 * @param lastFixAt 마지막으로 GPS 로 노선 위를 확인한 시각
 */
data class TripProgress(
    val lastPassed: Int,
    val alarmFired: Boolean = false,
    val alarmStartedAt: Long? = null,
    val alarmDone: Boolean = false,
    val vibrationFallback: Boolean = false,
    val headsetStarted: Boolean = false,
    val vehicle: String? = null,
    val vehicleAt: Long? = null,
    val updn: String? = null,
    val lastFixAt: Long? = null,
) {
    // GPS 갱신과 차량 API의 관측 시각은 독립적입니다.
    fun vehicleElapsedMs(now: Long): Long = vehicleAt?.let { (now - it).coerceAtLeast(0) } ?: 0L

    /** 새 발동과 복원을 한 번의 결정으로 처리합니다. */
    fun playbackMs(restoring: Boolean, due: Boolean, now: Long, durationMs: Long): Long? = when {
        !alarmFired && due -> durationMs
        restoring -> alarmRemainingMs(now, durationMs)
        else -> null
    }

    /** 복원했을 때 알람을 이어서 울려야 하면 남은 시간(ms), 아니면 null */
    fun alarmRemainingMs(now: Long, durationMs: Long): Long? {
        if (!alarmFired || alarmDone) return null
        val start = alarmStartedAt ?: return durationMs // 시작 시각을 남기기 전에 멈췄으면 처음부터
        return (start + durationMs - now).takeIf { it > 0 }
    }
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
            AudioOutput.parse(p.getString("output", null)),
        )
    }
    fun save(context: Context, c: AlarmConfig) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("output", c.output.name)
            .putInt("stopsBefore", c.stopsBefore).putString("mode", c.mode.name).putInt("durationMin", c.durationMin)
            .apply()
    }
}
