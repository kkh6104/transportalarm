package kr.transportalarm.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kr.transportalarm.tracking.TripLog

@Composable
internal fun DiagnosticDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val log = remember { TripLog.get(context) }
    val enabled by log.enabled.collectAsStateWithLifecycle()
    val lines by log.lines.collectAsStateWithLifecycle()
    val failed by log.storageError.collectAsStateWithLifecycle()
    var deleting by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val success = withContext(Dispatchers.IO) {
                runCatching {
                    val text = log.snapshot()
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(text) }
                }.isSuccess
            }
            Toast.makeText(context, if (success) "로그를 저장했습니다" else "로그 저장에 실패했습니다", Toast.LENGTH_LONG).show()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("진단 로그", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = onDismiss) { Text("닫기") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("탑승 기록", Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = log::setEnabled)
                }
                Text("노선·정류장, 차량 번호, GPS 상태와 알람 시각을 기기에 저장합니다. 내보낸 파일에는 이동 기록이 포함됩니다.",
                    style = MaterialTheme.typography.bodySmall)
                if (failed) Text("기기에서 로그를 읽거나 저장할 수 없습니다.", color = MaterialTheme.colorScheme.error)
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                if (lines.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(if (enabled) "다음 탑승 기록을 기다리고 있습니다." else "탑승 기록을 켜면 여기에 표시됩니다.")
                    }
                } else {
                    Text("최근 ${lines.size}건 · 최신순", style = MaterialTheme.typography.labelMedium)
                    LazyColumn(Modifier.weight(1f)) {
                        items(lines.asReversed()) { line ->
                            val display = if (line.length >= 24 && line[10] == ' ' && "  [" in line)
                                line.substring(11, 19) + "  [" + line.substringAfter("  [") else line
                            Text(display, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                            HorizontalDivider()
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(enabled = lines.isNotEmpty() || failed, onClick = { deleting = true }) { Text("전체 삭제") }
                    Button(enabled = lines.isNotEmpty(), onClick = {
                        val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                        export.launch("transportalarm-$time.txt")
                    }) { Text("전체 내보내기") }
                }
            }
        }
    }
    if (deleting) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("기기에 저장한 로그를 모두 삭제할까요?") },
        confirmButton = { TextButton(onClick = { log.clear(); deleting = false }) { Text("삭제") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("취소") } },
    )
}
