package kr.transportalarm.alarm

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import kr.transportalarm.tracking.TripService
import kr.transportalarm.tracking.TripStore
import kr.transportalarm.ui.AlarmScreen
import kr.transportalarm.ui.AppTheme

/** 잠금 화면 위에 뜨는 하차 알림 화면. */
class AlarmActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            AppTheme {
                val status by TripStore.status.collectAsState()
                LaunchedEffect(status?.alarmRinging) {
                    if (status?.alarmRinging != true && !AlarmPlayer.isPlaying) finish()
                }
                AlarmScreen(
                    status = status,
                    onStopAlarm = {
                        startService(Intent(this, TripService::class.java).setAction(TripService.ACTION_STOP_ALARM))
                        finish()
                    },
                    onEndTrip = {
                        startService(Intent(this, TripService::class.java).setAction(TripService.ACTION_STOP_TRIP))
                        finish()
                    },
                )
            }
        }
    }
}
