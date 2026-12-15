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
import kr.transportalarm.alarm.Notifications
import kr.transportalarm.realtime.RealtimeSource

/**
 * 탑승 중에만 도는 포그라운드 서비스. 화면이 꺼져도 위치를 받아 남은 정거장을 갱신하고,
 * 설정한 정거장 수 이내에 처음 들어오면 알람을 한 번 울립니다.
 */
class TripService : LifecycleService() {

    private val fused by lazy { LocationServices.getFusedLocationProviderClient(this) }
    private var tracker: ProgressTracker? = null
    private var plan: TripPlan? = null
    private var realtime: RealtimeSource? = null
    private var lastGoodFix: Location? = null
    private var alarmFired = false
    private var savedProgress: TripStore.Progress? = null
    private var watchdog: Job? = null

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let(::onLocation)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_ALARM -> { stopAlarm(); return START_STICKY }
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
    private fun begin(p: TripPlan) {
        plan = p
        val saved = TripStore.loadProgress(this, p)
        tracker = ProgressTracker(p.stops, saved?.lastPassed ?: 0)
        realtime = RealtimeSource.forPlan(p)
        alarmFired = saved?.alarmFired ?: false
        savedProgress = saved
        lastGoodFix = null
        publish(Signal.LOST)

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
            publish(Signal.WEAK)
            return
        }
        if (t.update(loc.latitude, loc.longitude, loc.accuracy) == ProgressTracker.Match.ON_ROUTE) {
            lastGoodFix = loc
            publish(Signal.GOOD)
        } else {
            publish(Signal.WEAK)
        }
    }

    /** 일정 시간 위치를 못 받으면 실시간 운행 정보로 보완합니다(지하 구간 등). */
    private suspend fun checkSignal() {
        val t = tracker ?: return
        val age = lastGoodFix?.let { System.currentTimeMillis() - it.time } ?: Long.MAX_VALUE
        if (age < STALE_MS) return
        val rt = realtime
        val idx = rt?.locate(t.lastPassed, lastGoodFix?.latitude, lastGoodFix?.longitude)
        if (idx != null) {
            t.advanceTo(idx)
            publish(Signal.REALTIME)
        } else {
            publish(if (age < LOST_MS) Signal.WEAK else Signal.LOST)
        }
    }

    private fun publish(signal: Signal) {
        val p = plan ?: return
        val t = tracker ?: return
        val prev = TripStore.status.value
        var status = TripStatus(
            plan = p,
            lastPassed = t.lastPassed,
            signal = signal,
            lastFixAt = lastGoodFix?.time,
            lastFixAccuracyM = lastGoodFix?.accuracy,
            alarmFired = alarmFired,
            alarmRinging = prev?.alarmRinging == true && AlarmPlayer.isPlaying,
            arrived = t.lastPassed >= p.destIndex,
        )
        if (!alarmFired && status.remaining <= p.alarm.stopsBefore) {
            alarmFired = true
            saveProgress(p, t.lastPassed)
            status = status.copy(alarmFired = true, alarmRinging = true)
            TripStore.set(status)
            fireAlarm(status)
        } else {
            saveProgress(p, t.lastPassed)
            TripStore.set(status)
        }
        getSystemService(NotificationManager::class.java).notify(Notifications.ID_TRIP, Notifications.trip(this, status))
    }

    private fun saveProgress(p: TripPlan, lastPassed: Int) {
        val now = TripStore.Progress(lastPassed, alarmFired)
        if (now == savedProgress) return
        TripStore.saveProgress(this, p, now)
        savedProgress = now
    }

    private fun fireAlarm(status: TripStatus) {
        getSystemService(NotificationManager::class.java).notify(Notifications.ID_ALARM, Notifications.alarm(this, status))
        AlarmPlayer.start(this, status.plan.alarm.mode, status.plan.alarm.durationMin * 60_000L) {
            getSystemService(NotificationManager::class.java).cancel(Notifications.ID_ALARM)
            TripStore.status.value?.let { TripStore.set(it.copy(alarmRinging = false)) }
        }
    }

    private fun stopAlarm() {
        AlarmPlayer.stop()
        getSystemService(NotificationManager::class.java).cancel(Notifications.ID_ALARM)
        TripStore.status.value?.let { TripStore.set(it.copy(alarmRinging = false)) }
    }

    private fun endTrip() {
        stopAlarm()
        fused.removeLocationUpdates(callback)
        watchdog?.cancel()
        TripStore.savePlan(this, null)
        TripStore.set(null)
        plan = null
        tracker = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        fused.removeLocationUpdates(callback)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP_ALARM = "kr.transportalarm.STOP_ALARM"
        const val ACTION_STOP_TRIP = "kr.transportalarm.STOP_TRIP"
        private const val WEAK_ACCURACY_M = 120f
        private const val STALE_MS = 45_000L
        private const val LOST_MS = 120_000L
        private const val REALTIME_POLL_MS = 20_000L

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
