package kr.transportalarm.alarm

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Vibrator
import android.os.VibratorManager

internal fun AudioDeviceInfo.personalLabel(): String? = when (type) {
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "유선 이어폰"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 이어폰"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "블루투스 오디오"
    else -> if (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET) "블루투스 LE 이어폰" else null
}

internal fun AudioDeviceInfo.outputLabel(): String = personalLabel() ?: when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "휴대폰 스피커"
    else -> "기타 오디오"
}

internal class AudioRouteManager(context: Context) {
    val audio = context.getSystemService(AudioManager::class.java)
    @Suppress("DEPRECATION")
    val vibrator = if (Build.VERSION.SDK_INT >= 31)
        context.getSystemService(VibratorManager::class.java).defaultVibrator
    else context.getSystemService(Vibrator::class.java)

    val inCall get() = audio.mode != AudioManager.MODE_NORMAL

    private fun volume(stream: Int): Int {
        val value = audio.getStreamVolume(stream)
        if (value == 0 || audio.isStreamMute(stream)) return 0
        return (100 * value / audio.getStreamMaxVolume(stream).coerceAtLeast(1)).coerceIn(1, 100)
    }

    fun outputs(): List<AudioDeviceInfo> = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()

    fun headset(devices: List<AudioDeviceInfo>): AudioDeviceInfo? =
        devices.filter { it.personalLabel() != null }.minByOrNull {
            if (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) 1 else 0
        }

    fun policy(devices: List<AudioDeviceInfo> = outputs()) = AudioPolicy(
        headset(devices)?.personalLabel(), volume(AudioManager.STREAM_MUSIC),
        volume(AudioManager.STREAM_ALARM), inCall, vibrator.hasVibrator(), Build.VERSION.SDK_INT >= 28,
    )

    fun routed(player: MediaPlayer): List<AudioDeviceInfo> =
        when {
            Build.VERSION.SDK_INT >= 36 -> player.routedDevices
            Build.VERSION.SDK_INT >= 28 -> listOfNotNull(player.routedDevice)
            else -> emptyList()
        }
}
