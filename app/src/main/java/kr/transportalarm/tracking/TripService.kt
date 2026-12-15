package kr.transportalarm.tracking

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.os.Build
import android.os.Looper
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kr.transportalarm.alarm.AlarmPlayer
import kr.transportalarm.alarm.forPlayback
import kr.transportalarm.alarm.Notifications
import kr.transportalarm.realtime.RealtimeContext
import kr.transportalarm.realtime.RealtimeSource
import kr.transportalarm.realtime.SubwayRealtime
import kr.transportalarm.realtime.pollForProgress

/**
 * 탑승 중에만 도는 포그라운드 서비스. 화면이 꺼져도 위치를 받아 남은 정거장을 갱신하고,
 * 설정한 정거장 수 이내에 처음 들어오면 알람을 한 번 울립니다.
 */
class TripService : LifecycleService() {

    private val log by lazy { TripLog.get(this) }
    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var tracker: ProgressTracker? = null
    private var plan: TripPlan? = null
    private var realtime: RealtimeSource? = null
    private var lastGoodFix: Location? = null
    private var progress = TripProgress(0)
    private var savedProgress: TripProgress? = null
    private var savedAt = 0L
    private var watchdog: Job? = null

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let(::onLocation)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_ALARM -> {
                // 프로세스가 다시 시작된 직후 "알람 끄기"를 누른 경우: 추적은 이어 가고 알람은 다시 울리지 않습니다.
                if (plan == null) TripStore.loadPlan(this)?.let { startInForeground(); begin(it, alarmStopped = true) }
                stopAlarm()
                return START_STICKY
            }
            ACTION_STOP_TRIP -> { endTrip(); return START_NOT_STICKY }
        }
        val p = TripStore.loadPlan(this) ?: run { stopSelf(); return START_NOT_STICKY }
        startInForeground()
        if (plan?.startedAt != p.startedAt) begin(p)
        return START_STICKY
    }

    private fun startInForeground() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        ServiceCompat.startForeground(this, Notifications.ID_TRIP, Notifications.trip(this, TripStore.status.value), type)
    }

    @SuppressLint("MissingPermission") // 탑승 시작 전에 권한을 확인합니다.
    private fun begin(p: TripPlan, alarmStopped: Boolean = false) {
        plan = p
        val saved = TripStore.loadProgress(this, p)
        progress = saved ?: TripProgress(0)
        savedProgress = saved
        tracker = ProgressTracker(p.stops, progress.lastPassed)
        realtime = RealtimeSource.forPlan(p)?.also {
            it.vehicle = progress.vehicle
            if (it is SubwayRealtime) it.learnedUpdn = progress.updn
        }
        lastGoodFix = null
        log.beginTrip()
        log.record(if (saved == null) "탑승 시작" else "서비스 복원",
            "${p.routeName} ${p.direction} · ${p.stops.first().name} → ${p.destination.name} · " +
                "${p.alarm.stopsBefore}정거장 전 ${p.alarm.mode.label} ${p.alarm.durationMin}분 · " +
                "차량 ${progress.vehicle ?: "미확정"} · 실시간 ${if (realtime == null) "꺼짐" else "켜짐"}")
        if (alarmStopped) markUserStop()
        publish(Signal.LOST, restoring = true)

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000)
            .setMinUpdateIntervalMillis(2_000)
            .setWaitForAccurateLocation(false)
            .build()
        fused.removeLocationUpdates(callback)
        fused.requestLocationUpdates(req, callback, Looper.getMainLooper())

        watchdog?.cancel()
        watchdog = lifecycleScope.launch {
            while (true) {
                delay(REALTIME_POLL_MS)
                checkSignal()
            }
        }
    }

    private fun onLocation(loc: Location) {
        val t = tracker ?: return
        if (loc.accuracy > WEAK_ACCURACY_M) {
            log.recordGps("정확도 부족", loc.accuracy)
            publish(Signal.WEAK)
            return
        }
        if (t.update(loc.latitude, loc.longitude, loc.accuracy) == ProgressTracker.Match.ON_ROUTE) {
            log.recordGps("노선 일치", loc.accuracy)
            lastGoodFix = loc
            publish(Signal.GOOD)
        } else {
            log.recordGps("노선 이탈", loc.accuracy)
            publish(Signal.WEAK)
        }
    }

    private fun realtimeContext(t: ProgressTracker, p: TripPlan): RealtimeContext {
        val now = System.currentTimeMillis()
        val fix = lastGoodFix
        val age = (now - (fix?.time ?: progress.lastFixAt ?: p.startedAt)).coerceAtLeast(0)
        return RealtimeContext(
            t.lastPassed, fix != null && age < STALE_MS, age, fix?.latitude, fix?.longitude,
            sinceVehicleMs = progress.vehicleElapsedMs(now),
        )
    }

    private suspend fun checkSignal() {
        val t = tracker ?: return
        val p = plan ?: return
        val rt = realtime
        val before = realtimeContext(t, p)
        val lastVehicleAt = progress.vehicleAt
        if (before.gpsFresh && rt?.vehicle != null && lastVehicleAt != null &&
            System.currentTimeMillis() - lastVehicleAt in 0L until CONFIRMED_POLL_MS) return

        // HTTP 요청 중에도 GPS가 갱신되므로 응답 처리 시점의 위치로 차량을 대조합니다.
        val observation = rt.pollForProgress { realtimeContext(t, p) }
        val idx = observation.advanceTo
        if (t !== tracker || p !== plan) return
        val current = observation.context
        if (rt != null) {
            val position = observation.index?.let { p.stops.getOrNull(it)?.name } ?: "미확인"
            val vehicle = rt.vehicle ?: "미확정"
            val change = if (rt.vehicle != progress.vehicle) "${progress.vehicle ?: "미확정"} → $vehicle" else vehicle
            val gps = if (lastGoodFix == null && progress.lastFixAt == null) "GPS 미수신"
                else "GPS ${current.sinceFixMs / 1000}초 전"
            log.record("실시간", "${rt.diagnostic} · 차량 $change · $position · " +
                "$gps · ${if (current.gpsFresh) "GPS 우선" else "실시간 보완 시도"}")
            val observedAt = when {
                rt.vehicle == null -> null
                observation.index != null || rt.vehicle != progress.vehicle -> System.currentTimeMillis()
                else -> progress.vehicleAt
            }
            progress = progress.copy(vehicle = rt.vehicle, vehicleAt = observedAt, updn = (rt as? SubwayRealtime)?.learnedUpdn)
        }
        if (current.gpsFresh) {
            saveProgress()
            return
        }
        if (idx != null) {
            t.advanceTo(idx)
            publish(Signal.REALTIME)
        } else {
            publish(if (current.sinceFixMs < LOST_MS) Signal.WEAK else Signal.LOST)
        }
    }

    private fun publish(signal: Signal, restoring: Boolean = false) {
        val p = plan ?: return
        val t = tracker ?: return
        val prev = TripStore.status.value
        var status = TripStatus(
            plan = p,
            lastPassed = t.lastPassed,
            signal = signal,
            lastFixAt = lastGoodFix?.time,
            lastFixAccuracyM = lastGoodFix?.accuracy,
            alarmFired = progress.alarmFired,
            alarmRinging = prev?.alarmRinging == true && AlarmPlayer.isPlaying,
            arrived = t.lastPassed >= p.destIndex,
        )
        if (restoring || prev?.signal != signal || prev.lastPassed != t.lastPassed) {
            val source = when (signal) {
                Signal.GOOD -> "GPS 수신"
                Signal.WEAK -> "위치 수신 약함"
                Signal.LOST -> "위치 확인 불가"
                Signal.REALTIME -> "실시간 운행 정보"
            }
            log.record("진행", "${status.lastStop.name} · ${status.remaining}정거장 남음 · $source")
        }
        val duration = p.alarm.durationMin * 60_000L
        val now = System.currentTimeMillis()
        val savedAlarm = progress.alarmFired
        val playMs = progress.playbackMs(restoring, status.remaining <= p.alarm.stopsBefore, now, duration)
        progress = progress.copy(lastPassed = t.lastPassed, lastFixAt = lastGoodFix?.time ?: progress.lastFixAt)
        if (playMs != null) {
            progress = progress.copy(alarmFired = true, alarmStartedAt = progress.alarmStartedAt ?: now)
            status = status.copy(alarmFired = true, alarmRinging = true)
        } else if (restoring && progress.alarmFired) {
            progress = progress.copy(alarmDone = true)
            getSystemService(NotificationManager::class.java).cancel(Notifications.ID_ALARM)
        }
        saveProgress()
        TripStore.set(status)
        if (playMs != null) {
            log.record(if (restoring && savedAlarm) "알람 복원" else "알람 발동",
                "${status.remaining}정거장 남음 · ${p.alarm.mode.label} · ${playMs}ms")
            fireAlarm(status, playMs)
        }
        getSystemService(NotificationManager::class.java).notify(Notifications.ID_TRIP, Notifications.trip(this, status))
    }

    /**
     * 진행 상태를 바꾸고 저장합니다. 마지막 GPS 시각만 바뀐 경우는 30초에 한 번만 기록합니다.
     */
    private fun saveProgress() {
        val p = plan ?: return
        val now = System.currentTimeMillis()
        val prev = savedProgress
        if (prev == progress) return
        if (prev != null && prev.copy(lastFixAt = progress.lastFixAt) == progress && now - savedAt < SAVE_FIX_EVERY_MS) return
        TripStore.saveProgress(this, p, progress)
        savedProgress = progress
        savedAt = now
    }

    private fun fireAlarm(status: TripStatus, durationMs: Long) {
        getSystemService(NotificationManager::class.java).notify(Notifications.ID_ALARM, Notifications.alarm(this, status))
        val config = status.plan.alarm.forPlayback(progress.vibrationFallback, progress.headsetStarted)
        AlarmPlayer.start(this, config, durationMs,
            onFallback = {
                progress = progress.copy(vibrationFallback = true)
                saveProgress()
            },
            onHeadset = {
                progress = progress.copy(headsetStarted = true)
                saveProgress()
            },
        ) {
            if (!progress.alarmDone) log.record("알람 종료", "재생 시간 만료")
            markAlarmDone()
            getSystemService(NotificationManager::class.java).cancel(Notifications.ID_ALARM)
            TripStore.status.value?.let { TripStore.set(it.copy(alarmRinging = false)) }
        }
    }

    private fun markAlarmDone() {
        progress = progress.copy(alarmDone = true)
        saveProgress()
    }

    private fun markUserStop() {
        if (progress.alarmFired && !progress.alarmDone) {
            log.record("알람 종료", "사용자 정지")
            markAlarmDone()
        }
    }

    private fun stopAlarm() {
        markUserStop()
        AlarmPlayer.stop()
        getSystemService(NotificationManager::class.java).cancel(Notifications.ID_ALARM)
        TripStore.status.value?.let { TripStore.set(it.copy(alarmRinging = false)) }
    }

    private fun endTrip() {
        stopAlarm()
        fused.removeLocationUpdates(callback)
        watchdog?.cancel()
        log.record("탑승 종료", plan?.routeName.orEmpty())
        TripStore.savePlan(this, null)
        TripStore.set(null)
        plan = null
        tracker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (plan != null) log.record("서비스 종료", "탑승 상태 저장됨")
        fused.removeLocationUpdates(callback)
        if (plan != null) AlarmPlayer.stop(completed = false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP_ALARM = "kr.transportalarm.STOP_ALARM"
        const val ACTION_STOP_TRIP = "kr.transportalarm.STOP_TRIP"
        private const val WEAK_ACCURACY_M = 120f
        private const val STALE_MS = 45_000L
        private const val LOST_MS = 120_000L
        private const val REALTIME_POLL_MS = 20_000L
        private const val CONFIRMED_POLL_MS = 60_000L
        private const val SAVE_FIX_EVERY_MS = 30_000L

        fun start(context: Context, plan: TripPlan) {
            TripStore.savePlan(context, plan)
            TripStore.set(null)
            ContextCompat.startForegroundService(context, Intent(context, TripService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TripService::class.java).setAction(ACTION_STOP_TRIP))
        }
    }
}
