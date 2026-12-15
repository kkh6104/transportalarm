package kr.transportalarm.ui

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kr.transportalarm.alarm.AlarmPlayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kr.transportalarm.data.PatternWithRoute
import kr.transportalarm.tracking.AlarmMode
import kr.transportalarm.tracking.RouteCandidate
import kr.transportalarm.tracking.Signal
import kr.transportalarm.tracking.TripStatus

// ───────────────────────── 공통 ─────────────────────────

@Composable
private fun RouteBadge(type: String, name: String) {
    val color = if (type != "SUBWAY") Color(0xFF1B64DA) else when (name) {
        "1호선" -> Color(0xFF0052A4)
        "2호선" -> Color(0xFF00A84D)
        "3호선" -> Color(0xFFD65400)
        "4호선" -> Color(0xFF007DB3)
        "5호선" -> Color(0xFF8851A8)
        "6호선" -> Color(0xFFA65B1A)
        "7호선" -> Color(0xFF687000)
        "8호선" -> Color(0xFFCB3667)
        "9호선" -> Color(0xFF89713C)
        "신분당선" -> Color(0xFFD4003B)
        "수인분당선" -> Color(0xFF986E00)
        "경의중앙선" -> Color(0xFF307C6D)
        else -> Color(0xFF516175)
    }
    Box(
        Modifier.background(color, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp),
    ) { Text(name, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp) }
}

@Composable
fun ChecksCard(checks: List<Check>, onFix: (Fix) -> Unit) {
    val bad = checks.filter { !it.ok }
    if (bad.isEmpty()) return
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("출발 전에 확인해 주세요", fontWeight = FontWeight.Bold)
            bad.forEach { c ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text((if (c.required) "필수 · " else "권장 · ") + c.title, fontWeight = FontWeight.SemiBold)
                        Text(c.detail, style = MaterialTheme.typography.bodySmall)
                    }
                    c.fix?.let { f -> TextButton(onClick = { onFix(f) }) { Text("설정") } }
                }
            }
        }
    }
}

// ───────────────────────── 탑승 시작 ─────────────────────────

@Composable
fun StartScreen(
    state: StartState,
    onLog: () -> Unit,
    checks: List<Check>,
    onFix: (Fix) -> Unit,
    onChoose: (RouteCandidate) -> Unit,
    onChoosePattern: (PatternWithRoute) -> Unit,
    onSearchToggle: (Boolean) -> Unit,
    onQuery: (String) -> Unit,
    onRetryData: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("내리기 전에", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            TextButton(onClick = onLog) { Text("진단 로그") }
        }
        if (!state.searching) ChecksCard(checks, onFix)

        if (!state.hasData) {
            Text(
                state.updateInfo.ifEmpty { "노선 데이터가 없습니다. 인터넷에 연결한 뒤 다시 시도해 주세요." },
                color = MaterialTheme.colorScheme.error,
            )
            if (!state.updateInfo.endsWith("…")) OutlinedButton(onClick = onRetryData) { Text("다시 시도") }
            return@Column
        }
        if (state.updateInfo.isNotEmpty()) Text(state.updateInfo, style = MaterialTheme.typography.bodySmall)

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (state.searching) "노선 번호로 찾기" else "주변 노선 후보",
                style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onSearchToggle(!state.searching) }) {
                Text(if (state.searching) "주변 후보 보기" else "직접 찾기")
            }
        }

        if (state.searching) {
            OutlinedTextField(
                value = state.query, onValueChange = onQuery, singleLine = true,
                placeholder = { Text("예: 146, 2호선") }, modifier = Modifier.fillMaxWidth(),
            )
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.searchResults.distinctBy { it.routeId }, key = { it.routeId }) { p ->
                    PatternRow(p.type, p.routeName, "탑승 정류장과 방향 선택", p.detail) { onChoosePattern(p) }
                }
            }
            return@Column
        }

        val loc = state.location
        Text(
            when {
                loc == null -> "현재 위치를 확인하고 있습니다…"
                state.heading == null -> "위치 확인됨(±${loc.accuracy.toInt()}m) · 이동을 시작하면 방향으로 후보를 좁힙니다"
                else -> "위치 확인됨(±${loc.accuracy.toInt()}m) · 이동 방향 반영 중"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        if (loc != null && state.candidates.isEmpty()) {
            Text("300m 안에 노선 정류장이 없습니다. '직접 찾기'로 노선을 골라 주세요.")
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.candidates, key = { it.pattern.patternId }) { c ->
                val dir = c.headingDiff?.let { if (it <= 60) " · 진행 방향 일치" else if (it > 90) " · 반대 방향" else "" } ?: ""
                PatternRow(
                    c.pattern.type, c.pattern.routeName, c.pattern.direction,
                    "${c.boardStopName}(${c.distanceM.toInt()}m) → 다음 ${c.nextStopName}$dir",
                ) { onChoose(c) }
            }
        }
        if (state.dataInfo.isNotEmpty()) Text(state.dataInfo, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun PatternRow(type: String, name: String, direction: String, detail: String, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RouteBadge(type, name)
                Spacer(Modifier.width(8.dp))
                Text(direction, fontWeight = FontWeight.SemiBold)
            }
            if (detail.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(detail, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun DirectionScreen(
    state: StartState,
    onBoarding: (String) -> Unit,
    onDestination: (String) -> Unit,
    onChoose: (BoardingChoice) -> Unit,
    onBack: () -> Unit,
) {
    val route = state.selectedRoute ?: return
    val paths = state.paths
    val location = state.location?.let { it.latitude to it.longitude }
    val choices = remember(paths, state.boarding, state.destination, location) {
        boardingChoices(paths.orEmpty(), state.boarding, state.destination, location)
    }
    val list = rememberLazyListState()
    LaunchedEffect(state.boarding, state.destination) { list.scrollToItem(0) }
    Column(Modifier.fillMaxSize().imePadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 노선 검색") }
            RouteBadge(route.type, route.routeName)
        }
        OutlinedTextField(
            value = state.boarding, onValueChange = onBoarding, singleLine = true,
            label = { Text("탑승 정류장") }, placeholder = { Text("현재 정류장이나 역 이름") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = state.destination, onValueChange = onDestination, singleLine = true,
            label = { Text("하차 정류장 (선택)") }, placeholder = { Text("이곳을 지나는 방향만 보기") },
            modifier = Modifier.fillMaxWidth(),
        )
        Text(when {
            paths == null -> "정류장을 불러오는 중입니다…"
            paths.isEmpty() -> "노선을 불러오지 못했습니다. 노선 검색에서 다시 선택해 주세요."
            choices.isEmpty() -> "이 순서로 가는 경로가 없습니다. 정류장 이름을 확인해 주세요."
            location != null && state.boarding.isBlank() -> "가까운 순서입니다. 안내 방송의 다음 정류장과 비교하세요."
            else -> "탑승할 곳과 다음 정류장이 맞는 카드를 선택하세요."
        }, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(choices, key = { "${it.path.pattern.patternId}-${it.board.seq}" }) { choice ->
                val next = choice.following
                val distance = choice.distance?.let {
                    if (it < 1000) " · ${it.toInt()}m" else " · ${(it / 100).toInt() / 10.0}km"
                }.orEmpty()
                Card(Modifier.fillMaxWidth().clickable { onChoose(choice) }) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("탑승  ${choice.board.name}$distance", style = MaterialTheme.typography.bodyMedium)
                        Text("다음  ${next.first().name}", fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                        val via = next.drop(1).take(2).joinToString(" → ") { it.name }
                        if (via.isNotEmpty()) Text("이후  $via", style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                        Text(choice.path.pattern.direction, style = MaterialTheme.typography.labelLarge)
                        if (choice.multipleDestinations) Text("일치하는 하차 지점이 여러 곳입니다. 눌러서 선택하세요.",
                            style = MaterialTheme.typography.bodySmall)
                        choice.destinationOffset?.let {
                            Text("하차  ${next[it - 1].name} · ${it}정거장 뒤", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

// ───────────────────────── 하차 알람 설정 ─────────────────────────

@Composable
fun SetupScreen(
    state: SetupState,
    checks: List<Check>,
    onFix: (Fix) -> Unit,
    onDest: (Int) -> Unit,
    onAlarm: (kr.transportalarm.tracking.AlarmConfig) -> Unit,
    onTest: () -> Unit,
    onStart: () -> Unit,
    onBack: () -> Unit,
) {
    var pickingDest by remember { mutableStateOf(state.destIndex == null) }
    val a = state.alarm
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← 노선 다시 고르기") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RouteBadge(state.pattern.type, state.pattern.routeName)
            Spacer(Modifier.width(8.dp))
            Text(state.pattern.direction, style = MaterialTheme.typography.titleMedium)
        }
        Text("탑승: ${state.stops.first().name}" + (state.stops.getOrNull(1)?.let { " → 다음 ${it.name}" } ?: ""),
            style = MaterialTheme.typography.bodySmall)

        if (pickingDest) {
            Text("내릴 정류장을 고르세요", style = MaterialTheme.typography.titleMedium)
            LazyColumn(Modifier.weight(1f)) {
                itemsIndexed(state.stops) { i, s ->
                    if (i == 0) return@itemsIndexed
                    Row(
                        Modifier.fillMaxWidth().clickable { onDest(i); pickingDest = false }.padding(vertical = 12.dp),
                    ) {
                        Text("${i}정거장", Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
                        Text(s.name)
                    }
                    HorizontalDivider()
                }
            }
            return@Column
        }

        DisposableEffect(a) { onDispose { AlarmPlayer.stopPreview() } }
        val preview by AlarmPlayer.output.collectAsStateWithLifecycle()
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val dest = state.destIndex!!
            Card(Modifier.fillMaxWidth().clickable { pickingDest = true }) {
                Column(Modifier.padding(14.dp)) {
                    Text("하차", style = MaterialTheme.typography.labelMedium)
                    Text("${state.stops[dest].name} · ${dest}정거장 뒤", fontWeight = FontWeight.Bold)
                    Text("바꾸려면 누르세요", style = MaterialTheme.typography.bodySmall)
                }
            }

            Text("몇 정거장 전에 알릴까요?", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1, 2, 3, 4, 5).forEach { n ->
                    FilterChip(selected = a.stopsBefore == n, onClick = { onAlarm(a.copy(stopsBefore = n)) }, label = { Text("$n") })
                }
            }
            if (a.stopsBefore >= dest) {
                Text("남은 정거장이 ${dest}개라 출발하자마자 알람이 울립니다.", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }

            Text("알람 방식", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AlarmMode.entries.forEach { m ->
                    FilterChip(selected = a.mode == m, onClick = { onAlarm(a.copy(mode = m)) }, label = { Text(m.label) })
                }
            }

            AudioStatus(a, onAlarm)
            Text("울리는 시간", fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1, 2, 3, 5).forEach { m ->
                    FilterChip(selected = a.durationMin == m, onClick = { onAlarm(a.copy(durationMin = m)) }, label = { Text("${m}분") })
                }
            }

            ChecksCard(checks, onFix)
        }
        OutlinedButton(onClick = onTest, modifier = Modifier.fillMaxWidth()) {
            Text(preview?.let { "미리 듣기 중지 · $it" } ?: "알람 미리 듣기 (5초)")
        }
        Button(
            onClick = onStart, modifier = Modifier.fillMaxWidth().height(52.dp),
            enabled = checks.none { it.required && !it.ok },
        ) { Text("탑승 시작") }
    }
}

// ───────────────────────── 탑승 중 ─────────────────────────

@Composable
fun TrackingScreen(status: TripStatus?, onLog: () -> Unit, onStopAlarm: () -> Unit, onEnd: () -> Unit) {
    var confirmEnd by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (status == null) {
            Text("위치를 확인하고 있습니다…")
            OutlinedButton(onClick = onEnd) { Text("탑승 종료") }
            return@Column
        }
        val p = status.plan
        Row(verticalAlignment = Alignment.CenterVertically) {
            RouteBadge(p.routeType, p.routeName)
            Spacer(Modifier.width(8.dp))
            Text(p.direction, Modifier.weight(1f))
            TextButton(onClick = onLog) { Text("진단 로그") }
        }
        Text("${p.destination.name}까지", style = MaterialTheme.typography.titleMedium)
        Text(
            if (status.arrived) "도착" else "${status.remaining}정거장",
            fontSize = 56.sp, fontWeight = FontWeight.Bold,
        )
        Text("다음: ${status.nextStop?.name ?: "-"}")
        Text("알람: ${p.alarm.stopsBefore}정거장 전 · ${p.alarm.mode.label} · ${p.alarm.durationMin}분" +
            if (status.alarmFired && !status.alarmRinging) " · 울림 완료" else "",
            style = MaterialTheme.typography.bodySmall)
        if (!status.alarmFired || status.alarmRinging) AudioStatus(p.alarm)
        SignalRow(status)

        if (status.alarmRinging) {
            Button(onClick = onStopAlarm, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("알람 끄기") }
        }

        val listState = rememberLazyListState()
        LaunchedEffect(status.lastPassed) { listState.animateScrollToItem((status.lastPassed - 1).coerceAtLeast(0)) }
        LazyColumn(Modifier.weight(1f), state = listState) {
            itemsIndexed(p.stops.take(p.destIndex + 1)) { i, s ->
                val color = when {
                    i < status.lastPassed -> MaterialTheme.colorScheme.outline
                    i == status.lastPassed -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                val line = MaterialTheme.colorScheme.outlineVariant
                Row(Modifier.drawBehind {
                    val x = 5.dp.toPx()
                    drawLine(line, Offset(x, if (i == 0) center.y else 0f),
                        Offset(x, if (i == p.destIndex) center.y else size.height), 2.dp.toPx())
                }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(color, CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Text(s.name, color = color, fontWeight = if (i == p.destIndex) FontWeight.Bold else FontWeight.Normal)
                    if (i == p.destIndex) Text("  하차", color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        OutlinedButton(onClick = { confirmEnd = true }, modifier = Modifier.fillMaxWidth()) { Text("탑승 종료") }
    }
    if (confirmEnd) {
        AlertDialog(
            onDismissRequest = { confirmEnd = false },
            title = { Text("탑승을 끝낼까요?") },
            text = { Text("위치 추적과 알람이 모두 멈춥니다.") },
            confirmButton = { TextButton(onClick = { confirmEnd = false; onEnd() }) { Text("끝내기") } },
            dismissButton = { TextButton(onClick = { confirmEnd = false }) { Text("계속") } },
        )
    }
}

@Composable
private fun SignalRow(s: TripStatus) {
    val ago = s.lastFixAt?.let { ((System.currentTimeMillis() - it) / 1000).toInt() }
    val (color, text) = when (s.signal) {
        Signal.GOOD -> Color(0xFF2E7D32) to "GPS 수신 양호" + (s.lastFixAccuracyM?.let { " (±${it.toInt()}m)" } ?: "")
        Signal.REALTIME -> Color(0xFF1565C0) to "GPS 약함 · 실시간 운행 정보로 보완 중"
        Signal.WEAK -> Color(0xFFEF6C00) to "위치 수신 약함"
        Signal.LOST -> Color(0xFFC62828) to "위치 확인 불가"
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(color, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(text, color = color)
        }
        if (s.signal != Signal.GOOD) {
            Text(
                "마지막 확인 지점: ${s.lastStop.name}" + (ago?.let { " · ${formatAgo(it)}" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun formatAgo(sec: Int) = if (sec < 60) "${sec}초 전" else "${sec / 60}분 전"

// ───────────────────────── 하차 알림 ─────────────────────────

@Composable
fun AlarmScreen(status: TripStatus?, onStopAlarm: () -> Unit, onEndTrip: () -> Unit) {
    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val onPrimary = MaterialTheme.colorScheme.onPrimary
        Text("곧 내릴 정류장입니다", color = onPrimary, fontSize = 20.sp)
        Spacer(Modifier.height(12.dp))
        Text(status?.plan?.destination?.name ?: "", color = onPrimary, fontSize = 34.sp,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            status?.let { if (it.remaining == 0) "지금 내리세요" else "${it.remaining}정거장 남음" } ?: "",
            color = onPrimary, fontSize = 22.sp,
        )
        val playing by AlarmPlayer.output.collectAsStateWithLifecycle()
        playing?.let {
            Spacer(Modifier.height(12.dp))
            Text(it, color = onPrimary)
        }
        Spacer(Modifier.height(36.dp))
        Button(
            onClick = onStopAlarm, modifier = Modifier.fillMaxWidth().height(64.dp),
            colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = onPrimary,
                contentColor = MaterialTheme.colorScheme.primary),
        ) { Text("알람 끄기", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onEndTrip) { Text("알람 끄고 탑승 종료", color = onPrimary) }
    }
}
