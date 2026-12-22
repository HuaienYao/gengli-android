package work.macau.shift

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

val MACAU: ZoneId = ZoneId.of("Asia/Macau")
fun todayMacau(): LocalDate = LocalDate.now(MACAU)
val DF: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
fun fmtNum(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
fun fmtHours(min: Int): String {
    val h = min / 60.0
    return if (h == h.toLong().toDouble()) "${h.toLong()}h" else "${(Math.round(h * 10) / 10.0)}h"
}

fun JsonObject.s(k: String, def: String = ""): String =
    if (has(k) && !get(k).isJsonNull) get(k).asString else def
fun JsonObject.d(k: String, def: Double = 0.0): Double =
    if (has(k) && !get(k).isJsonNull) runCatching { get(k).asDouble }.getOrDefault(def) else def
fun JsonObject.i(k: String, def: Int = 0): Int = d(k, def.toDouble()).toInt()
fun JsonObject.b(k: String, def: Boolean = false): Boolean =
    if (has(k) && !get(k).isJsonNull) runCatching { get(k).asBoolean }.getOrDefault(def) else def
fun JsonObject.o(k: String): JsonObject =
    if (has(k) && get(k).isJsonObject) getAsJsonObject(k) else JsonObject()
fun JsonObject.a(k: String): JsonArray =
    if (has(k) && get(k).isJsonArray) getAsJsonArray(k) else JsonArray()

data class Shift(
    val id: Long, val label: String, val name: String, val start: String, val end: String,
    val breakMin: Int, val color: String, val kind: String
) {
    companion object {
        fun from(j: JsonObject) = Shift(
            j.d("id").toLong(), j.s("label"), j.s("name"), j.s("startTime"), j.s("endTime"),
            j.i("breakMinutes"), j.s("color"), j.s("kind", "work")
        )
    }
}

data class DayEntry(
    val date: String, val shiftId: Long?, val shiftLabel: String, val shiftKind: String,
    val start: String, val end: String, val systemCode: String, val systemLabel: String,
    val deduction: Double, val actualStart: String, val actualEnd: String, val otMinutes: Int,
    val note: String, val holidayName: String, val holidayMandatory: Boolean, val holidayKind: String,
    val compEarn: Double, val compReason: String, val compAutoEarn: Double, val compAutoReason: String,
    val compOverride: Double?, val custom: Boolean, val customLabel: String,
    val customStart: String, val customEnd: String, val customBreak: Int
) {
    val isWork get() = custom || (shiftId != null && shiftKind != "leave")
    val isLeave get() = systemCode.isNotEmpty() || (shiftId != null && shiftKind == "leave")
    val displayLabel: String
        get() = when {
            custom -> customLabel
            shiftId != null -> shiftLabel
            systemCode.isNotEmpty() -> systemLabel.ifEmpty { systemCode }
            else -> ""
        }
    val effStart get() = if (custom) customStart else start
    val effEnd get() = if (custom) customEnd else end
    companion object {
        fun from(j: JsonObject) = DayEntry(
            j.s("date"),
            if (j.has("shiftId") && !j.get("shiftId").isJsonNull) j.d("shiftId").toLong() else null,
            j.s("shiftLabel"), j.s("shiftKind"), j.s("startTime"), j.s("endTime"),
            j.s("systemCode"), j.s("systemLabel"), j.d("deduction", 1.0),
            j.s("actualStart"), j.s("actualEnd"), j.i("otMinutes"), j.s("note"),
            j.s("holidayName"), j.b("holidayMandatory"), j.s("holidayKind"),
            j.d("compEarn"), j.s("compReason"), j.d("compAutoEarn"), j.s("compAutoReason"),
            if (j.has("compOverride") && !j.get("compOverride").isJsonNull) j.d("compOverride") else null,
            j.b("custom"), j.s("customLabel"), j.s("customStart"), j.s("customEnd"), j.i("customBreak")
        )
    }
}

class ApiException(val code: Int, msg: String) : Exception(msg)
class OfflineException : Exception("網絡不可用")

object Store {
    private lateinit var prefs: SharedPreferences
    private lateinit var cacheDir: File
    fun init(ctx: Context) {
        cacheDir = File(ctx.filesDir, "cache").apply { mkdirs() }
        prefs = runCatching {
            val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                ctx, "gengli_secure", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }.getOrElse { ctx.getSharedPreferences("gengli_plain", Context.MODE_PRIVATE) }
    }
    var server: String
        get() = prefs.getString("server", "https://shift.macau.work")!!
        set(v) = prefs.edit().putString("server", v.trimEnd('/')).apply()
    var token: String
        get() = prefs.getString("token", "")!!
        set(v) = prefs.edit().putString("token", v).apply()
    var username: String
        get() = prefs.getString("username", "")!!
        set(v) = prefs.edit().putString("username", v).apply()
    var themeId: String
        get() = prefs.getString("theme", "mint")!!
        set(v) = prefs.edit().putString("theme", v).apply()
    var displaySize: String
        get() = prefs.getString("displaySize", "standard")!!
        set(v) = prefs.edit().putString("displaySize", v).apply()
    var notifyShift: Boolean
        get() = prefs.getBoolean("notifyShift", true)
        set(v) = prefs.edit().putBoolean("notifyShift", v).apply()
    var notifyLeadHours: Int
        get() = prefs.getInt("notifyLeadHours", 24)
        set(v) = prefs.edit().putInt("notifyLeadHours", v).apply()
    var notifyClock: Boolean
        get() = prefs.getBoolean("notifyClock", false)
        set(v) = prefs.edit().putBoolean("notifyClock", v).apply()
    var clockInAdvance: Int
        get() = prefs.getInt("clockInAdvance", 10)
        set(v) = prefs.edit().putInt("clockInAdvance", v).apply()
    var clockOutAfter: Int
        get() = prefs.getInt("clockOutAfter", 1)
        set(v) = prefs.edit().putInt("clockOutAfter", v).apply()

    fun cachePut(key: String, json: String) {
        runCatching { File(cacheDir, key.replace(Regex("[^A-Za-z0-9_.-]"), "_")).writeText(json) }
    }
    fun cacheGet(key: String): String? =
        runCatching { File(cacheDir, key.replace(Regex("[^A-Za-z0-9_.-]"), "_")).takeIf { it.exists() }?.readText() }.getOrNull()

    // 離線寫隊列：[{method,path,body}]
    fun queueAdd(method: String, path: String, body: String?) {
        val arr = queueList().toMutableList()
        arr.add(JsonObject().apply {
            addProperty("method", method); addProperty("path", path)
            if (body != null) addProperty("body", body)
        })
        prefs.edit().putString("queue", Gson().toJson(arr)).apply()
    }
    fun queueList(): List<JsonObject> {
        val raw = prefs.getString("queue", "[]")!!
        return runCatching {
            JsonParser.parseString(raw).asJsonArray.map { it.asJsonObject }
        }.getOrDefault(emptyList())
    }
    fun queueClear() = prefs.edit().putString("queue", "[]").apply()
    fun queueCount() = queueList().size
}

object Api {
    suspend fun call(method: String, path: String, body: JsonObject? = null, auth: Boolean = true): JsonObject =
        withContext(Dispatchers.IO) {
            val conn = try {
                (URL(Store.server + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 12000; readTimeout = 20000
                    setRequestProperty("Content-Type", "application/json")
                    if (auth && Store.token.isNotEmpty())
                        setRequestProperty("Authorization", "Bearer ${Store.token}")
                    if (body != null) {
                        doOutput = true
                        outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    }
                }
            } catch (e: Exception) { throw OfflineException() }
            val code: Int
            val text: String
            try {
                code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                text = stream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
            } catch (e: Exception) { throw OfflineException() }
            val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrElse { JsonObject() }
            if (code !in 200..299) throw ApiException(code, json.s("error", "請求失敗（$code）"))
            json
        }

    /** GET 帶緩存：成功寫緩存，離線讀緩存（返回 pair 第二值=true 表示緩存） */
    suspend fun getCached(path: String): Pair<JsonObject, Boolean> {
        return try {
            val r = call("GET", path)
            Store.cachePut(path, r.toString())
            r to false
        } catch (e: OfflineException) {
            val c = Store.cacheGet(path)
            if (c != null) JsonParser.parseString(c).asJsonObject to true else throw e
        }
    }

    /** 寫操作：離線入隊列 */
    suspend fun write(method: String, path: String, body: JsonObject? = null): Boolean {
        return try {
            call(method, path, body); true
        } catch (e: OfflineException) {
            Store.queueAdd(method, path, body?.toString()); false
        }
    }

    /** 同步隊列，返回 (成功數, 失敗數)；衝突/錯誤以服務器為準丟棄並計失敗 */
    suspend fun syncQueue(): Pair<Int, Int> {
        val items = Store.queueList()
        if (items.isEmpty()) return 0 to 0
        var ok = 0; var fail = 0
        for (it in items) {
            try {
                val body = if (it.has("body")) JsonParser.parseString(it.s("body")).asJsonObject else null
                call(it.s("method"), it.s("path"), body); ok++
            } catch (e: OfflineException) {
                return ok to -1 // 仍離線，保留隊列
            } catch (e: Exception) { fail++ }
        }
        Store.queueClear()
        return ok to fail
    }
}
