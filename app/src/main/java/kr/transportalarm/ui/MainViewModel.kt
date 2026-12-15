package kr.transportalarm.ui

import android.annotation.SuppressLint
import android.app.Application
import android.location.Location
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kr.transportalarm.data.PatternWithRoute
import kr.transportalarm.data.TransitDataStore
import kr.transportalarm.data.TransitDatabase
import kr.transportalarm.tracking.AlarmConfig
import kr.transportalarm.tracking.AlarmPrefs
import kr.transportalarm.tracking.CandidateFinder
import kr.transportalarm.tracking.Geo
import kr.transportalarm.tracking.RouteCandidate
import kr.transportalarm.tracking.TripPlan
import kr.transportalarm.tracking.TripService
import kr.transportalarm.tracking.TripStop

data class StartState(
    val hasData: Boolean = true,
    val dataInfo: String = "",
    /** 노선 데이터 갱신 상태 안내 */
    val updateInfo: String = "",
    val location: Location? = null,
    val heading: Double? = null,
    val candidates: List<RouteCandidate> = emptyList(),
    val searching: Boolean = false,
    val query: String = "",
    val searchResults: List<PatternWithRoute> = emptyList(),
    val selectedRoute: PatternWithRoute? = null,
    val paths: List<RoutePath>? = null,
    val boarding: String = "",
    val destination: String = "",
)

data class SetupState(
    val pattern: PatternWithRoute,
    /** 탑승 정류장부터 시작하는 정류장 목록 */
    val stops: List<TripStop>,
    val destIndex: Int? = null,
    val alarm: AlarmConfig,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private var hasData = TransitDatabase.hasData(app)
    private val dao by lazy { TransitDatabase.get(app).dao() }
    private val fused = LocationServices.getFusedLocationProviderClient(app)

    private val _start = MutableStateFlow(StartState(hasData = hasData))
    val start = _start.asStateFlow()

    private val _setup = MutableStateFlow<SetupState?>(null)
    val setup = _setup.asStateFlow()

    private var prevFix: Location? = null
    private var refreshJob: Job? = null

    init {
        viewModelScope.launch {
            if (hasData) loadDataInfo()
            checkDataUpdate()
        }
    }

    private suspend fun loadDataInfo() {
        val routes = runCatching { dao.routeCount() }.getOrDefault(0)
        val built = runCatching { dao.meta("built_at") }.getOrNull() ?: "?"
        _start.update { it.copy(hasData = true, dataInfo = "노선 ${routes}개 · 데이터 기준 $built") }
    }

    /** 매월 올라오는 새 노선 데이터를 확인합니다. 데이터가 하나도 없으면 바로 받아서 씁니다. */
    private suspend fun checkDataUpdate() {
        val app = getApplication<Application>()
        val current = if (hasData) runCatching { dao.meta("version")?.toLongOrNull() }.getOrNull() ?: 0L else 0L
        if (!hasData) _start.update { it.copy(updateInfo = "노선 데이터를 내려받는 중입니다…") }
        when (val r = TransitDataStore.checkForUpdate(app, current, force = !hasData)) {
            is TransitDataStore.Result.Downloaded -> {
                if (!hasData) {
                    hasData = true
                    _start.update { it.copy(updateInfo = "") }
                    loadDataInfo()
                    refreshCandidates()
                } else {
                    _start.update { it.copy(updateInfo = "새 노선 데이터(${r.builtAt})를 받았습니다. 앱을 완전히 닫았다 열면 적용됩니다.") }
                }
            }
            is TransitDataStore.Result.Failed ->
                if (!hasData) _start.update { it.copy(updateInfo = "노선 데이터를 받지 못했습니다: ${r.reason}") }
            else -> if (!hasData) _start.update { it.copy(updateInfo = "") }
        }
    }

    fun retryDataDownload() = viewModelScope.launch { checkDataUpdate() }

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            result.lastLocation?.let(::onFix)
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocating() {
        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 3_000).setMinUpdateIntervalMillis(1_000).build()
        fused.requestLocationUpdates(req, callback, Looper.getMainLooper())
    }

    fun stopLocating() = fused.removeLocationUpdates(callback)

    private fun onFix(loc: Location) {
        // 이동 방향: 기기가 주는 bearing(움직일 때) 또는 직전 위치와의 방위
        val heading = when {
            loc.hasBearing() && loc.hasSpeed() && loc.speed > 1.5f -> loc.bearing.toDouble()
            else -> prevFix?.let { p ->
                if (Geo.distanceM(p.latitude, p.longitude, loc.latitude, loc.longitude) > 25)
                    Geo.bearing(p.latitude, p.longitude, loc.latitude, loc.longitude) else null
            } ?: _start.value.heading
        }
        if (prevFix == null || Geo.distanceM(prevFix!!.latitude, prevFix!!.longitude, loc.latitude, loc.longitude) > 25) prevFix = loc
        _start.update { it.copy(location = loc, heading = heading) }
        refreshCandidates()
    }

    private fun refreshCandidates() {
        if (!hasData || refreshJob?.isActive == true) return
        val s = _start.value
        val loc = s.location ?: return
        refreshJob = viewModelScope.launch {
            val list = runCatching { CandidateFinder(dao).find(loc.latitude, loc.longitude, s.heading) }.getOrDefault(emptyList())
            _start.update { it.copy(candidates = list) }
            delay(4_000) // 너무 자주 다시 계산하지 않음
        }
    }

    fun setSearching(on: Boolean) = _start.update { it.copy(searching = on, query = "", searchResults = emptyList()) }

    fun search(q: String) {
        _start.update { it.copy(query = q, searchResults = emptyList()) }
        if (!hasData || q.isBlank()) { _start.update { it.copy(searchResults = emptyList()) }; return }
        viewModelScope.launch {
            val r = runCatching { dao.searchPatterns(q.trim()) }.getOrDefault(emptyList())
            if (_start.value.query == q) _start.update { it.copy(searchResults = r) }
        }
    }

    fun selectRoute(route: PatternWithRoute) {
        _start.update { it.copy(selectedRoute = route, paths = null, boarding = "", destination = "") }
        viewModelScope.launch {
            val paths = runCatching {
                val patterns = dao.directions(route.routeId)
                val stops = dao.stopsFor(patterns.map { it.patternId }).groupBy { it.patternId }
                patterns.map { RoutePath(it, stops[it.patternId].orEmpty()) }
            }.getOrDefault(emptyList())
            _start.update { if (it.selectedRoute == route) it.copy(paths = paths) else it }
        }
    }

    fun closeDirections() = _start.update { it.copy(selectedRoute = null, paths = null) }
    fun setBoarding(name: String) = _start.update { it.copy(boarding = name) }
    fun setDestination(name: String) = _start.update { it.copy(destination = name) }

    fun choose(c: RouteCandidate) = viewModelScope.launch {
        val path = RoutePath(c.pattern, dao.stops(c.pattern.patternId))
        val index = path.stops.indexOfFirst { it.seq == c.boardSeq }
        if (index >= 0) chooseBoarding(BoardingChoice(path, index, null, null))
    }

    fun chooseBoarding(choice: BoardingChoice) {
        val ordered = choice.path.from(choice.index)
        _setup.value = SetupState(
            pattern = choice.path.pattern,
            stops = ordered.map { TripStop(it.name, it.lat, it.lng, it.srcSeq) },
            destIndex = choice.destinationOffset,
            alarm = AlarmPrefs.load(getApplication()),
        )
    }

    fun closeSetup() { _setup.value = null }

    fun setDest(i: Int) = _setup.update { it?.copy(destIndex = i) }
    fun setAlarm(c: AlarmConfig) = _setup.update { it?.copy(alarm = c) }

    fun startTrip(): Boolean {
        val s = _setup.value ?: return false
        val dest = s.destIndex ?: return false
        AlarmPrefs.save(getApplication(), s.alarm)
        TripService.start(
            getApplication(),
            TripPlan(
                routeId = s.pattern.routeId,
                routeType = s.pattern.type,
                routeName = s.pattern.routeName,
                direction = s.pattern.direction,
                stops = s.stops,
                destIndex = dest,
                alarm = s.alarm,
            ),
        )
        _setup.value = null
        stopLocating()
        return true
    }

    override fun onCleared() {
        stopLocating()
        super.onCleared()
    }
}
