package kr.transportalarm.alarm

import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.AlarmMode
import kr.transportalarm.tracking.AudioOutput

internal enum class OutputTarget { HEADSET, SPEAKER, SYSTEM, VIBRATION }

internal data class AudioPolicy(
    val headset: String?,
    val mediaVolume: Int,
    val alarmVolume: Int,
    val inCall: Boolean,
    val canVibrate: Boolean,
    val routingSupported: Boolean = true,
) {
    fun volume(config: AlarmConfig) = if (config.output == AudioOutput.SYSTEM) alarmVolume else mediaVolume

    fun fallbackReason(config: AlarmConfig): String? = when {
        config.mode == AlarmMode.VIBRATE -> null
        !routingSupported && config.output != AudioOutput.SYSTEM -> "Android 8에서는 시스템 알람만 재생 가능"
        inCall -> "통화 중"
        config.output == AudioOutput.ONLY && headset == null -> "이어폰 미연결"
        volume(config) == 0 -> if (config.output == AudioOutput.SYSTEM) "알람 음량 0" else "미디어 음량 0"
        else -> null
    }

    fun target(config: AlarmConfig): OutputTarget = when {
        config.mode == AlarmMode.VIBRATE || fallbackReason(config) != null -> OutputTarget.VIBRATION
        config.output == AudioOutput.SYSTEM -> OutputTarget.SYSTEM
        headset != null -> OutputTarget.HEADSET
        else -> OutputTarget.SPEAKER
    }
}

internal fun AlarmConfig.forPlayback(vibrationFallback: Boolean, headsetStarted: Boolean): AlarmConfig = when {
    vibrationFallback -> copy(mode = AlarmMode.VIBRATE)
    headsetStarted && output == AudioOutput.PREFER -> copy(output = AudioOutput.ONLY)
    else -> this
}

internal fun routeMatches(expectedId: Int, actualIds: List<Int>) =
    actualIds.isNotEmpty() && actualIds.all { it == expectedId }
