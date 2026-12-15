package kr.transportalarm.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import kr.transportalarm.MainActivity
import kr.transportalarm.R
import kr.transportalarm.tracking.Signal
import kr.transportalarm.tracking.TripStatus
import kr.transportalarm.tracking.TripService

object Notifications {
    const val CH_TRIP = "trip"
    const val CH_ALARM = "dropoff_alarm"
    const val ID_TRIP = 1
    const val ID_ALARM = 2

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_TRIP, "탑승 중", NotificationManager.IMPORTANCE_LOW).apply {
                description = "탑승 중 남은 정거장을 보여 주는 알림"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALARM, "하차 알람", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "내릴 정류장에 가까워지면 울리는 알람"
                // 소리·진동은 AlarmPlayer 가 직접 재생합니다.
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    private fun openApp(context: Context) = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun service(context: Context, action: String, req: Int) = PendingIntent.getService(
        context, req, Intent(context, TripService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun trip(context: Context, s: TripStatus?): Notification {
        val title = s?.let { "${it.plan.routeName} · ${it.plan.destination.name}까지 ${it.remaining}정거장" } ?: "탑승 추적 준비 중"
        val text = s?.let {
            val next = it.nextStop?.name?.let { n -> "다음 $n" } ?: "도착"
            val sig = when (it.signal) {
                Signal.GOOD -> "GPS 수신 양호"
                Signal.REALTIME -> "운행 정보로 보완 중"
                Signal.WEAK -> "위치 수신 약함 · 마지막 확인 ${it.lastStop.name}"
                Signal.LOST -> "위치 확인 불가 · 마지막 확인 ${it.lastStop.name}"
            }
            "$next · $sig"
        } ?: "위치를 확인하고 있습니다"
        return NotificationCompat.Builder(context, CH_TRIP)
            .setSmallIcon(R.drawable.ic_stat_bus)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(openApp(context))
            .addAction(0, "탑승 종료", service(context, TripService.ACTION_STOP_TRIP, 11))
            .build()
    }

    fun alarm(context: Context, s: TripStatus): Notification {
        val full = PendingIntent.getActivity(
            context, 1, Intent(context, AlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val remainText = if (s.remaining == 0) "지금 내리세요" else "${s.remaining}정거장 남았습니다"
        return NotificationCompat.Builder(context, CH_ALARM)
            .setSmallIcon(R.drawable.ic_stat_bus)
            .setContentTitle("곧 ${s.plan.destination.name}")
            .setContentText("$remainText · 하차를 준비하세요")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .setAutoCancel(true)
            .setOngoing(true)
            .addAction(0, "알람 끄기", service(context, TripService.ACTION_STOP_ALARM, 12))
            .build()
    }
}
