package kr.transportalarm.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kr.transportalarm.alarm.*
import kr.transportalarm.tracking.*

@Composable
internal fun AudioStatus(config: AlarmConfig, onChange: ((AlarmConfig) -> Unit)? = null) {
    val app = LocalContext.current.applicationContext
    val manager = remember(app) { AudioRouteManager(app) }
    val owner = LocalLifecycleOwner.current
    val policy by produceState(remember(manager) { manager.policy() }, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = manager.policy()
                delay(1000)
            }
        }
    }
    val playing by AlarmPlayer.output.collectAsStateWithLifecycle()
    val target = policy.target(config)
    val expected = when (target) {
        OutputTarget.HEADSET -> policy.headset.orEmpty()
        OutputTarget.SYSTEM -> "시스템 알람"
        OutputTarget.VIBRATION -> if (policy.canVibrate) "진동" else "소리와 진동 사용 불가"
    }
    val reason = policy.fallbackReason(config)
    val small = MaterialTheme.typography.bodySmall
    if (onChange == null) {
        Text(playing?.let { "알람 재생 중 · $it" } ?: "예상 출력 · $expected" + (reason?.let { " ($it)" } ?: ""), style = small)
        return
    }
    if (config.mode != AlarmMode.VIBRATE) {
        Text("소리 출력", fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AudioOutput.entries.forEach { item ->
                FilterChip(config.output == item, { onChange(config.copy(output = item)) }, { Text(item.label) })
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val stream = if (policy.usesAlarm(config)) "알람" else "미디어"
                Text("${policy.headset ?: "이어폰 미연결"} · $stream 음량 ${policy.volume(config)}%", fontWeight = FontWeight.SemiBold)
                Text(when (config.output) {
                    AudioOutput.PREFER -> if (!policy.routingSupported)
                        "Android 8에서는 시스템 알람으로 울립니다. 이어폰과 휴대폰에서 함께 울릴 수 있어요."
                    else "이어폰이 없으면 시스템 알람으로 울려요. 이어폰 재생 중 연결이 끊기면 진동으로 바뀝니다."
                    AudioOutput.ONLY -> "이어폰 출력을 확인할 수 없거나 연결이 끊기면 진동으로 바뀝니다."
                    AudioOutput.SYSTEM -> "기기 설정에 따라 휴대폰과 이어폰에서 함께 울릴 수 있어요."
                }, style = small)
                if (policy.headset == "블루투스 오디오" && config.output != AudioOutput.SYSTEM)
                    Text("차량이나 스피커일 수 있어요. 연결 기기를 확인하세요.", style = small)
                if (reason != null) Text("$reason · 현재 예상 출력은 $expected", style = small, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (!policy.canVibrate) Text("이 기기는 진동을 지원하지 않습니다.", color = MaterialTheme.colorScheme.error, style = small)
}
