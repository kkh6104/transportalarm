package kr.transportalarm.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat

/** 출발 전에 확인할 권한·기기 설정 하나. */
data class Check(
    val title: String,
    val detail: String,
    val ok: Boolean,
    /** 필수가 아니면 경고만 */
    val required: Boolean,
    val fix: Fix?,
)

sealed interface Fix {
    data class Permissions(val perms: List<String>) : Fix
    data class OpenSettings(val intent: Intent) : Fix
}

object Checks {
    fun hasLocation(c: Context) =
        ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun all(c: Context): List<Check> {
        val list = mutableListOf<Check>()
        list += Check(
            "정확한 위치 권한", "탑승 중 정류장 순서와 위치를 대조합니다. 탑승을 끝내면 추적도 멈춥니다.",
            hasLocation(c), true,
            Fix.Permissions(listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)),
        )
        val lm = c.getSystemService(LocationManager::class.java)
        list += Check(
            "기기 위치 켜기", "설정에서 위치(GPS)가 꺼져 있으면 추적할 수 없습니다.",
            LocationManagerCompat.isLocationEnabled(lm), true, Fix.OpenSettings(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)),
        )
        if (Build.VERSION.SDK_INT >= 33) {
            list += Check(
                "알림 권한", "탑승 중 알림과 하차 알람을 보여 줍니다.",
                ContextCompat.checkSelfPermission(c, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
                true, Fix.Permissions(listOf(Manifest.permission.POST_NOTIFICATIONS)),
            )
        }
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 34) {
            list += Check(
                "전체 화면 알람", "잠금 화면에서도 하차 알람 화면을 띄웁니다. 꺼져 있으면 알림으로만 표시됩니다.",
                nm.canUseFullScreenIntent(), false,
                Fix.OpenSettings(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${c.packageName}"))),
            )
        }
        val alarmChannelOn = nm.getNotificationChannel(kr.transportalarm.alarm.Notifications.CH_ALARM)
            ?.importance != NotificationManager.IMPORTANCE_NONE
        list += Check(
            "하차 알람 알림 채널", "알림 설정에서 '하차 알람'을 끄면 알람 화면이 뜨지 않습니다.",
            nm.areNotificationsEnabled() && alarmChannelOn, false,
            Fix.OpenSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, c.packageName)),
        )
        val pm = c.getSystemService(PowerManager::class.java)
        list += Check(
            "배터리 최적화 제외", "일부 기기는 화면이 꺼지면 앱을 멈춥니다. 제외해 두면 더 안정적입니다.",
            pm.isIgnoringBatteryOptimizations(c.packageName), false,
            Fix.OpenSettings(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${c.packageName}"))),
        )
        return list
    }
}
