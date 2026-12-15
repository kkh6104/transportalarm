package kr.transportalarm.alarm

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.AlarmMode
import kr.transportalarm.tracking.TripLog

/** 미리 듣기와 실제 알람 모두 메인 스레드에서 한 번에 하나만 재생합니다. */
object AlarmPlayer {
    private val label = MutableStateFlow<String?>(null)
    val output = label.asStateFlow()
    private var current: Session? = null
    val isPlaying get() = current != null

    fun preview(context: Context, config: AlarmConfig) {
        if (current?.preview == false) return
        if (isPlaying) stop() else start(context, config, 5_000)
    }

    fun stopPreview() {
        if (current?.preview == true) stop()
    }

    fun start(
        context: Context, config: AlarmConfig, durationMs: Long,
        onFallback: () -> Unit = {}, onHeadset: () -> Unit = {}, onStopped: (() -> Unit)? = null,
    ) {
        stop()
        val session = Session(context.applicationContext as Application, config, onFallback, onHeadset, onStopped)
        current = session
        session.begin(durationMs)
    }

    fun stop(completed: Boolean = true) {
        val session = current ?: return
        current = null
        session.close()
        label.value = null
        if (completed) session.onStopped?.invoke()
    }

    private class Session(
        val app: Application, val config: AlarmConfig, val onFallback: () -> Unit,
        val onHeadset: () -> Unit, val onStopped: (() -> Unit)?,
    ) {
        val preview = onStopped == null
        private val handler = Handler(Looper.getMainLooper())
        private val route = AudioRouteManager(app)
        private var player: MediaPlayer? = null
        private var focus: AudioFocusRequest? = null
        private var expected: AudioDeviceInfo? = null
        private var vibrating = false
        private var silent = false
        private var verified = false
        private var focusState = FocusState.ACTIVE
        private lateinit var playback: AlarmConfig
        private var watching = false
        private var listening = false
        private fun log(text: String) = TripLog.get(app).record(if (preview) "미리 듣기" else "오디오", text)

        private val noisy = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) fallback("출력 장치 분리")
            }
        }
        private val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
                if (removed.any { it.id == expected?.id }) fallback("출력 장치 연결 해제")
            }
        }
        private val routing = AudioRouting.OnRoutingChangedListener {
            if (verified && player === it) verify(0)
        }

        fun begin(ms: Long) {
            handler.postDelayed({ if (current === this) stop() }, ms)
            if (config.mode != AlarmMode.SOUND) vibrate()
            if (config.mode == AlarmMode.VIBRATE) {
                showVibration()
                return
            }
            label.value = "소리 준비 중"
            runCatching { prepare() }.onFailure { fallback(it.javaClass.simpleName) }
        }

        private fun audioMode() = runCatching {
            when (val mode = route.audio.mode) {
                AudioManager.MODE_NORMAL -> "일반"
                AudioManager.MODE_IN_CALL -> "전화"
                AudioManager.MODE_IN_COMMUNICATION -> "음성 통신"
                AudioManager.MODE_RINGTONE -> "벨소리"
                else -> mode.toString()
            }
        }.getOrDefault("확인 불가")

        private fun prepare() {
            val outputs = route.outputs()
            val policy = route.policy(outputs)
            // 재생 후 장치가 추가되어도 포커스 요청과 음량 검사는 같은 스트림을 사용합니다.
            playback = policy.lockOutput(config)
            log("${config.output.label} · ${playback.output.label} · 음량 ${policy.volume(config)}% · 모드 ${audioMode()}")
            val target = policy.target(config)
            expected = when (target) {
                OutputTarget.VIBRATION -> return fallback(policy.fallbackReason(config) ?: "소리 사용 불가")
                OutputTarget.SYSTEM -> null
                OutputTarget.HEADSET -> route.headset(outputs) ?: return fallback("이어폰 없음")
            }
            val attrs = AudioAttributes.Builder()
                .setUsage(if (expected == null) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(attrs)
            mp.setDataSource(app, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            expected?.let {
                onHeadset()
                ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_NOT_EXPORTED)
                listening = true
                route.audio.registerAudioDeviceCallback(devices, handler)
                watching = true
                if (Build.VERSION.SDK_INT < 28 || !mp.setPreferredDevice(it)) return fallback("출력 지정 실패")
            }
            if (Build.VERSION.SDK_INT >= 28) mp.addOnRoutingChangedListener(routing, handler)
            mp.setOnErrorListener { _, _, _ -> fallback("재생 오류"); true }
            mp.setOnPreparedListener {
                if (player === mp) runCatching {
                    if (route.inCall) return@setOnPreparedListener fallback("통화 중")
                    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(attrs).setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener({ change ->
                            if (player === mp) onFocusChange(mp, change)
                        }, handler).build()
                    focus = request
                    if (route.audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                        return@setOnPreparedListener fallback("오디오 포커스 거절")
                    log("오디오 포커스 획득")
                    mp.start()
                    verify(10)
                }.onFailure { fallback(it.javaClass.simpleName) }
            }
            handler.postDelayed({ if (!verified && focusState == FocusState.ACTIVE) fallback("준비 시간 초과") }, 3500)
            mp.prepareAsync()
        }

        private fun onFocusChange(mp: MediaPlayer, change: Int) {
            val next = focusState.changed(change)
            if (next == focusState) return
            focusState = next
            when (next) {
                FocusState.LOST -> fallback("오디오 포커스 영구 상실")
                FocusState.MUTED -> runCatching {
                    mp.setVolume(0f, 0f)
                    vibrate()
                    label.value = if (vibrating) "일시 음소거 · 진동" else "일시 음소거"
                    log("일시 음소거 · 포커스 $change")
                }.onFailure { fallback(it.javaClass.simpleName) }
                FocusState.ACTIVE -> {
                    log("오디오 포커스 복귀")
                    verify(10, resuming = true)
                }
            }
        }

        // 지정 장치는 실제 경로와 다를 수 있어, 무음으로 시작하고 확인한 뒤에만 소리를 냅니다.
        private fun verify(retries: Int, resuming: Boolean = false) {
            if (focusState != FocusState.ACTIVE) return
            val mp = player ?: return
            runCatching {
                val actual = route.routed(mp)
                val device = expected
                if (device != null && !routeMatches(device.id, actual.map { it.id })) {
                    if (retries > 0 && !verified) {
                        handler.postDelayed({ verify(retries - 1, resuming) }, 50)
                        return
                    }
                    return fallback("경로 불일치 · ${actual.joinToString { it.outputLabel() }.ifEmpty { "미확인" }}")
                }
                route.policy().fallbackReason(playback)?.let { return fallback(it) }
                if (!verified || resuming) {
                    mp.setVolume(1f, 1f)
                    if (config.mode == AlarmMode.SOUND && vibrating) {
                        route.vibrator.cancel()
                        vibrating = false
                    }
                }
                if (!verified) {
                    verified = true
                    monitor()
                }
                val result = actual.joinToString { it.outputLabel() }.ifEmpty { "시스템 알람" }
                val next = result + if (vibrating) " · 진동" else ""
                if (label.value != next) log("재생 · $next")
                label.value = next
            }.onFailure { fallback(it.javaClass.simpleName) }
        }

        private fun monitor() {
            handler.postDelayed({
                if (player != null) {
                    verify(0)
                    if (player != null) monitor()
                }
            }, 1000)
        }

        private fun fallback(reason: String) {
            if (current !== this || silent) return
            silent = true
            releaseSound()
            onFallback()
            log("소리 중지 · $reason · 모드 ${audioMode()}")
            vibrate()
            showVibration()
        }

        private fun vibrate() {
            if (vibrating || !route.vibrator.hasVibrator()) return
            vibrating = runCatching {
                val effect = VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 0)
                if (Build.VERSION.SDK_INT >= 33) {
                    route.vibrator.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_ALARM))
                } else {
                    @Suppress("DEPRECATION")
                    route.vibrator.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                }
            }.isSuccess
        }

        private fun showVibration() {
            val text = if (vibrating) "진동" else "소리와 진동 사용 불가"
            label.value = text
            log(text)
        }

        private fun releaseSound() {
            val mp = player
            player = null
            runCatching { mp?.setVolume(0f, 0f) }
            if (Build.VERSION.SDK_INT >= 28) runCatching { mp?.removeOnRoutingChangedListener(routing) }
            runCatching { mp?.release() }
            if (listening) runCatching { app.unregisterReceiver(noisy) }
            if (watching) runCatching { route.audio.unregisterAudioDeviceCallback(devices) }
            listening = false
            watching = false
            focus?.let {
                runCatching { route.audio.abandonAudioFocusRequest(it) }
                log("오디오 포커스 요청 해제")
            }
            focus = null
        }

        fun close() {
            handler.removeCallbacksAndMessages(null)
            releaseSound()
            if (vibrating) runCatching { route.vibrator.cancel() }
        }
    }
}
