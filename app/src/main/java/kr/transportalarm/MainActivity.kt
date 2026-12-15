package kr.transportalarm

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kr.transportalarm.alarm.AlarmPlayer
import kr.transportalarm.alarm.Notifications
import kr.transportalarm.tracking.TripService
import kr.transportalarm.tracking.TripStore
import kr.transportalarm.ui.AppTheme
import kr.transportalarm.ui.Checks
import kr.transportalarm.ui.DiagnosticDialog
import kr.transportalarm.ui.Fix
import kr.transportalarm.ui.MainViewModel
import kr.transportalarm.ui.SetupScreen
import kr.transportalarm.ui.DirectionScreen
import kr.transportalarm.ui.StartScreen
import kr.transportalarm.ui.TrackingScreen

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Notifications.createChannels(this)
        // 앱이 강제 종료된 뒤에도 탑승이 남아 있으면 추적을 이어 갑니다.
        TripStore.loadPlan(this)?.let { if (TripStore.status.value == null && Checks.hasLocation(this)) {
            runCatching { androidx.core.content.ContextCompat.startForegroundService(this,
                android.content.Intent(this, TripService::class.java)) }
        } }

        setContent {
            AppTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.safeDrawingPadding()) { App() }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun App() {
        // 설정 화면에서 돌아올 때마다 권한 상태를 다시 읽습니다.
        var checkTick by remember { mutableIntStateOf(0) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        DisposableEffect(lifecycle) {
            val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) checkTick++ }
            lifecycle.addObserver(obs)
            onDispose { lifecycle.removeObserver(obs) }
        }
        val checks = remember(checkTick) { Checks.all(this) }
        val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { checkTick++ }
        val onFix: (Fix) -> Unit = { f ->
            when (f) {
                is Fix.Permissions -> permLauncher.launch(f.perms.toTypedArray())
                is Fix.OpenSettings -> runCatching { startActivity(f.intent) }
            }
        }

        val trip by TripStore.status.collectAsStateWithLifecycle()
        val hasPlan = trip != null || TripStore.loadPlan(this) != null
        val start by vm.start.collectAsStateWithLifecycle()
        val setup by vm.setup.collectAsStateWithLifecycle()

        var showLog by rememberSaveable { mutableStateOf(false) }
        LaunchedEffect(trip?.alarmRinging) {
            if (trip?.alarmRinging == true) showLog = false
        }
        if (showLog) DiagnosticDialog { showLog = false }

        val locationOk = checks.firstOrNull()?.ok == true
        LaunchedEffect(locationOk, hasPlan) {
            if (locationOk && !hasPlan) vm.startLocating() else vm.stopLocating()
        }

        when {
            hasPlan -> TrackingScreen(
                status = trip,
                onLog = { showLog = true },
                onStopAlarm = { startService(android.content.Intent(this, TripService::class.java).setAction(TripService.ACTION_STOP_ALARM)) },
                onEnd = { TripService.stop(this) },
            )
            setup != null -> {
                BackHandler { vm.closeSetup() }
                SetupScreen(
                    state = setup!!,
                    checks = checks,
                    onFix = onFix,
                    onDest = vm::setDest,
                    onAlarm = vm::setAlarm,
                    onTest = { AlarmPlayer.preview(this, setup!!.alarm) },
                    onStart = {
                        AlarmPlayer.stopPreview()
                        if (!vm.startTrip()) Toast.makeText(this, "내릴 정류장을 골라 주세요", Toast.LENGTH_SHORT).show()
                    },
                    onBack = vm::closeSetup,
                )
            }
            start.selectedRoute != null -> {
                BackHandler { vm.closeDirections() }
                DirectionScreen(start, vm::setBoarding, vm::setDestination, vm::chooseBoarding, vm::closeDirections)
            }
            else -> {
                if (start.searching) BackHandler { vm.setSearching(false) }
                StartScreen(
                    state = start,
                    onLog = { showLog = true },
                    checks = checks,
                    onFix = onFix,
                    onChoose = vm::choose,
                    onChoosePattern = vm::selectRoute,
                    onSearchToggle = vm::setSearching,
                    onQuery = vm::search,
                    onRetryData = { vm.retryDataDownload() },
                )
            }
        }
    }
}
