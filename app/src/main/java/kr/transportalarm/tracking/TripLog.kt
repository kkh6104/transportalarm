package kr.transportalarm.tracking

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 단일 작업 스레드에서 기록, 조회, 삭제 순서를 보장합니다. */
internal class LogFiles(directory: File, private val limit: Int = 128 * 1024) {
    private val current = File(directory, "trip.log")
    private val previous = File(directory, "trip.previous.log")

    fun append(line: String) {
        val bytes = (line + "\n").toByteArray()
        require(bytes.size <= limit)
        if (current.length() + bytes.size > limit) {
            Files.move(current.toPath(), previous.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        current.appendBytes(bytes)
    }

    fun read(): String = listOf(previous, current).filter { it.exists() }.joinToString("") { it.readText() }

    fun clear() {
        for (file in listOf(previous, current)) check(!file.exists() || file.delete())
    }
}

internal class TripLog private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE)
    private val files = LogFiles(context.filesDir)
    private val worker = Executors.newSingleThreadExecutor()
    private val dispatcher = worker.asCoroutineDispatcher()
    private val active = MutableStateFlow(prefs.getBoolean("enabled", false))
    private val recent = MutableStateFlow<List<String>>(emptyList())
    private val failed = MutableStateFlow(false)
    val enabled = active.asStateFlow()
    val lines = recent.asStateFlow()
    val storageError = failed.asStateFlow()

    init {
        enqueue { recent.value = files.read().lineSequence().filter { it.isNotBlank() }.toList().takeLast(PREVIEW) }
    }

    private fun enqueue(action: () -> Unit) {
        worker.execute {
            failed.value = runCatching(action).isFailure
        }
    }

    fun setEnabled(value: Boolean) {
        if (active.value == value) return
        prefs.edit().putBoolean("enabled", value).apply()
        active.value = value
        if (value) {
            val status = TripStore.status.value
            record("기록 시작", status?.let {
                "${it.plan.routeName} ${it.plan.direction} · ${it.lastStop.name} → ${it.plan.destination.name} · ${it.remaining}정거장 남음"
            } ?: "탑승 대기")
        }
    }

    fun record(event: String, detail: String) {
        if (!enabled.value) return
        val time = OffsetDateTime.now().format(timestamp)
        val line = "$time  [$event]  ${detail.take(500).replace('\n', ' ').replace('\r', ' ')}"
        enqueue {
            files.append(line)
            recent.value = (recent.value + line).takeLast(PREVIEW)
        }
    }

    fun clear() = enqueue {
        files.clear()
        recent.value = emptyList()
    }

    // 내보내는 동안에도 추적 로그를 쓸 수 있도록 스냅샷만 넘깁니다.
    suspend fun snapshot(): String = withContext(dispatcher) { files.read() }

    companion object {
        private const val PREVIEW = 200
        private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSXXX")
        @Volatile private var instance: TripLog? = null

        fun get(context: Context): TripLog = instance ?: synchronized(this) {
            instance ?: TripLog(context.applicationContext).also { instance = it }
        }
    }
}
