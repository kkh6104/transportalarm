package kr.transportalarm.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kr.transportalarm.BuildConfig
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 매월 GitHub Releases 에 올라오는 노선 데이터를 확인하고 내려받습니다.
 *
 * 1. transit-data.json 의 version 이 지금 쓰는 데이터보다 크고 표 구조 해시가 같으면
 * 2. transit.db 를 내려받아 크기·SHA-256·표 구조를 확인한 뒤 "대기" 상태로 둡니다.
 * 3. 다음에 앱 프로세스가 시작될 때 대기 중인 파일로 바꿉니다(TransitDatabase.open).
 * 내려받은 파일이 없거나 문제가 있으면 앱에 넣어 둔 DB 를 씁니다.
 */
object TransitDataStore {
    private const val PREFS = "transit_data"
    private const val K_ACTIVE = "active"
    private const val K_ACTIVE_VERSION = "active_version"
    private const val K_PENDING = "pending"
    private const val K_PENDING_VERSION = "pending_version"
    private const val K_LAST_CHECK = "last_check"
    private const val K_LAST_CHECK_APP = "last_check_app"
    private const val CHECK_INTERVAL_MS = 20 * 60 * 60 * 1000L

    sealed interface Result {
        data object Skipped : Result
        data object UpToDate : Result
        data class Downloaded(val version: Long, val builtAt: String) : Result
        data class Failed(val reason: String) : Result
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 지금 쓰는 내려받은 DB 의 파일 이름, 없으면 null(앱에 넣은 DB 사용). */
    fun activeDownloaded(c: Context): String? =
        prefs(c).getString(K_ACTIVE, null)?.takeIf { c.getDatabasePath(it).exists() }

    fun hasPending(c: Context): Boolean =
        prefs(c).getString(K_PENDING, null)?.let { c.getDatabasePath(it).exists() } == true

    fun applyPending(c: Context) {
        val p = prefs(c)
        val pending = p.getString(K_PENDING, null) ?: return
        if (!c.getDatabasePath(pending).exists()) {
            p.edit().remove(K_PENDING).remove(K_PENDING_VERSION).apply()
            return
        }
        val old = p.getString(K_ACTIVE, null)
        p.edit()
            .putString(K_ACTIVE, pending)
            .putLong(K_ACTIVE_VERSION, p.getLong(K_PENDING_VERSION, 0))
            .remove(K_PENDING).remove(K_PENDING_VERSION)
            .commit()
        if (old != null && old != pending) c.deleteDatabase(old)
    }

    /**
     * 새 데이터가 있으면 내려받습니다. force 가 아니면 하루에 한 번만 확인합니다.
     * 지금 쓰는 데이터의 버전은 currentVersion 으로 넘깁니다(앱에 넣은 DB 는 meta.version).
     */
    suspend fun checkForUpdate(c: Context, currentVersion: Long, force: Boolean = false): Result =
        withContext(Dispatchers.IO) {
            val p = prefs(c)
            val now = System.currentTimeMillis()
            // 앱이 업데이트되면(형식이 달라 못 받던 데이터를 이제 받을 수 있으므로) 바로 다시 확인합니다.
            val sameApp = p.getInt(K_LAST_CHECK_APP, -1) == BuildConfig.VERSION_CODE
            if (!force && sameApp && now - p.getLong(K_LAST_CHECK, 0) < CHECK_INTERVAL_MS) return@withContext Result.Skipped
            runCatching {
                val manifest = JSONObject(httpText(BuildConfig.TRANSIT_DATA_URL + "transit-data.json"))
                // 확인 시각은 결론이 난 경우(최신, 형식 다름, 내려받기 성공)에만 남깁니다.
                // 내려받기가 실패하면 다음 실행 때 다시 시도합니다.
                fun checked() = p.edit().putLong(K_LAST_CHECK, now).putInt(K_LAST_CHECK_APP, BuildConfig.VERSION_CODE).apply()

                val version = manifest.getLong("version")
                val known = maxOf(currentVersion, p.getLong(K_ACTIVE_VERSION, 0), p.getLong(K_PENDING_VERSION, 0))
                if (version <= known) { checked(); return@runCatching Result.UpToDate }
                val schema = manifest.optString("schema_hash")
                if (schema != BuildConfig.TRANSIT_SCHEMA_HASH) {
                    checked()
                    return@runCatching Result.Failed("데이터 형식이 이 앱 버전과 다릅니다. 앱을 업데이트해 주세요.")
                }

                val name = "transit-$version.db"
                val tmp = File(c.cacheDir, "$name.part")
                try {
                    download(BuildConfig.TRANSIT_DATA_URL + "transit.db", tmp)
                    if (tmp.length() != manifest.getLong("size")) error("크기가 다릅니다")
                    if (sha256(tmp) != manifest.getString("sha256")) error("해시가 다릅니다")
                    verifyDatabase(tmp, version)
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }

                val target = c.getDatabasePath(name)
                target.parentFile?.mkdirs()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true); tmp.delete()
                }
                // 대기 중이던 더 오래된 파일은 지웁니다.
                p.getString(K_PENDING, null)?.takeIf { it != name && it != p.getString(K_ACTIVE, null) }
                    ?.let { c.deleteDatabase(it) }
                p.edit().putString(K_PENDING, name).putLong(K_PENDING_VERSION, version).commit()
                checked()
                Result.Downloaded(version, manifest.optString("built_at"))
            }.getOrElse { Result.Failed(it.message ?: it.javaClass.simpleName) }
        }

    /** 내려받은 파일이 Room 이 기대하는 표 구조와 같은지, 버전이 맞는지 확인합니다. */
    private fun verifyDatabase(file: File, version: Long) {
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT identity_hash FROM room_master_table WHERE id = 42", null).use {
                check(it.moveToFirst() && it.getString(0) == BuildConfig.TRANSIT_SCHEMA_HASH) { "표 구조가 다릅니다" }
            }
            db.rawQuery("SELECT value FROM meta WHERE `key` = 'version'", null).use {
                check(it.moveToFirst() && it.getString(0).toLongOrNull() == version) { "버전 정보가 다릅니다" }
            }
            db.rawQuery("SELECT COUNT(*) FROM pattern_stop", null).use {
                check(it.moveToFirst() && it.getLong(0) > 0) { "정류장이 없습니다" }
            }
        }
    }

    private fun connect(url: String): HttpURLConnection {
        var current = URL(url)
        // GitHub Releases 는 다른 호스트로 넘겨 주므로 직접 따라갑니다(https 만).
        repeat(5) {
            val conn = current.openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in 300..399) {
                val next = URL(current, conn.getHeaderField("Location"))
                conn.disconnect()
                check(next.protocol == "https") { "https 가 아닌 주소로 넘어갑니다" }
                current = next
                return@repeat
            }
            check(code == 200) { "HTTP $code" }
            return conn
        }
        error("너무 많이 넘어갑니다")
    }

    private fun httpText(url: String): String {
        val conn = connect(url)
        try {
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun download(url: String, to: File) {
        val conn = connect(url)
        try {
            conn.inputStream.use { input -> to.outputStream().use { input.copyTo(it) } }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
