package kr.transportalarm.alarm

import android.media.AudioManager
import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.AlarmMode
import kr.transportalarm.tracking.AudioOutput

internal enum class OutputTarget { HEADSET, SYSTEM, VIBRATION }

internal data class AudioPolicy(
    val headset: String?,
    val mediaVolume: Int,
    val alarmVolume: Int,
    val inCall: Boolean,
    val canVibrate: Boolean,
    val routingSupported: Boolean = true,
) {
    fun usesAlarm(config: AlarmConfig) = config.output == AudioOutput.SYSTEM ||
        (config.output == AudioOutput.PREFER && (headset == null || !routingSupported))

    fun lockOutput(config: AlarmConfig) =
        config.copy(output = if (usesAlarm(config)) AudioOutput.SYSTEM else AudioOutput.ONLY)

    fun volume(config: AlarmConfig) = if (usesAlarm(config)) alarmVolume else mediaVolume

    fun fallbackReason(config: AlarmConfig): String? = when {
        config.mode == AlarmMode.VIBRATE -> null
        !routingSupported && config.output == AudioOutput.ONLY -> "Android 8에서는 이어폰 전용을 지원하지 않음"
        inCall -> "통화·통신 모드 사용 중"
        config.output == AudioOutput.ONLY && headset == null -> "이어폰 미연결"
        volume(config) == 0 -> if (usesAlarm(config)) "알람 음량 0" else "미디어 음량 0"
        else -> null
    }

    fun target(config: AlarmConfig): OutputTarget = when {
        config.mode == AlarmMode.VIBRATE || fallbackReason(config) != null -> OutputTarget.VIBRATION
        usesAlarm(config) -> OutputTarget.SYSTEM
        else -> OutputTarget.HEADSET
    }
}

internal fun AlarmConfig.forPlayback(vibrationFallback: Boolean, headsetStarted: Boolean): AlarmConfig = when {
    vibrationFallback -> copy(mode = AlarmMode.VIBRATE)
    headsetStarted && output == AudioOutput.PREFER -> copy(output = AudioOutput.ONLY)
    else -> this
}

internal fun routeMatches(expectedId: Int, actualIds: List<Int>) =
    actualIds.isNotEmpty() && actualIds.all { it == expectedId }

internal enum class FocusState {
    ACTIVE, MUTED, LOST;

    fun changed(event: Int): FocusState = when {
        this == LOST || event == AudioManager.AUDIOFOCUS_LOSS -> LOST
        event == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ||
            event == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> MUTED
        event == AudioManager.AUDIOFOCUS_GAIN -> ACTIVE
        else -> this
    }
}
