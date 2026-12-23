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
    if (has(k) && !get(k).isJsonNull && get(k).isJsonPrimitive)
        runCatching { get(k).asString }.getOrDefault(def) else def
/** 安全取物件陣列：非物件元素跳過，永不拋 */
fun JsonArray.objects(): List<JsonObject> =
    mapNotNull { runCatching { it.asJsonObject }.getOrNull() }
/** 安全取字串陣列 */
fun JsonArray.strings(): List<String> =
    mapNotNull { if (it.isJsonPrimitive) runCatching { it.asString }.getOrNull() else null }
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
    // 防閃退：EncryptedSharedPreferences 在部分 OEM(ColorOS 等)/Android15 上
    // 建立或解密可拋 GeneralSecurityException/AEADBadTag；舊版只有 init 包了
    // runCatching，之後每次 get/put 裸奔，登錄後寫 theme/displaySize、讀 token
    // 任一拋錯即閃退。現：init 只做一次+探針驗證，失敗刪損壞檔降級明文；
    // 所有讀寫 runCatching + 記憶體鏡像，prefs 全壞也能完成本次登錄會話。
    private lateinit var prefs: SharedPreferences
    private lateinit var cacheDir: File
    @Volatile private var inited = false
    private val mem = mutableMapOf<String, Any?>()

    @Synchronized
    fun init(ctx: Context) {
        if (inited) return
        cacheDir = runCatching { File(ctx.filesDir, "cache").apply { mkdirs() } }
            .getOrElse { ctx.cacheDir }
        prefs = runCatching {
            val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            val esp = EncryptedSharedPreferences.create(
                ctx, "gengli_secure", key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            // 探針：寫+讀+讀既有 token，任一拋錯視為加密層損壞
            esp.edit().putString("__probe", "1").apply()
            check(esp.getString("__probe", null) == "1")
            esp.getString("token", "")
            esp
        }.getOrElse {
            runCatching { File(ctx.applicationInfo.dataDir, "shared_prefs/gengli_secure.xml").delete() }
            ctx.getSharedPreferences("gengli_plain", Context.MODE_PRIVATE)
        }
        inited = true
    }
    private fun getS(k: String, def: String): String =
        (mem[k] as? String) ?: runCatching { prefs.getString(k, def) }.getOrNull() ?: def
    private fun putS(k: String, v: String) {
        mem[k] = v; runCatching { prefs.edit().putString(k, v).apply() }
    }
    private fun getB(k: String, def: Boolean): Boolean =
        (mem[k] as? Boolean) ?: runCatching { prefs.getBoolean(k, def) }.getOrDefault(def)
    private fun putB(k: String, v: Boolean) {
        mem[k] = v; runCatching { prefs.edit().putBoolean(k, v).apply() }
    }
    private fun getI(k: String, def: Int): Int =
        (mem[k] as? Int) ?: runCatching { prefs.getInt(k, def) }.getOrDefault(def)
    private fun putI(k: String, v: Int) {
        mem[k] = v; runCatching { prefs.edit().putInt(k, v).apply() }
    }
    var server: String
        get() = getS("server", "https://shift.macau.work")
        set(v) = putS("server", v.trimEnd('/'))
    var token: String
        get() = getS("token", "")
        set(v) = putS("token", v)
    var username: String
        get() = getS("username", "")
        set(v) = putS("username", v)
    var themeId: String
        get() = getS("theme", "mint")
        set(v) = putS("theme", v)
    var displaySize: String
        get() = getS("displaySize", "standard")
        set(v) = putS("displaySize", v)
    var notifyShift: Boolean
        get() = getB("notifyShift", true)
        set(v) = putB("notifyShift", v)
    var notifyLeadHours: Int
        get() = getI("notifyLeadHours", 24)
        set(v) = putI("notifyLeadHours", v)
    var notifyClock: Boolean
        get() = getB("notifyClock", false)
        set(v) = putB("notifyClock", v)
    var clockInAdvance: Int
        get() = getI("clockInAdvance", 10)
        set(v) = putI("clockInAdvance", v)
    var clockOutAfter: Int
        get() = getI("clockOutAfter", 1)
        set(v) = putI("clockOutAfter", v)
    /** 多提前時間（小時，逗號分隔如 "24,1"）；未設定時遷移舊 notifyLeadHours */
    var notifyLeadHoursList: String
        get() = getS("notifyLeadHoursList", "")
            .ifEmpty { getI("notifyLeadHours", 24).toString() }
        set(v) = putS("notifyLeadHoursList", v)
    /** 解析提前小時列表：0–168、去重、最多 8 個；全無效時回退 [24] */
    fun leadHours(): List<Int> {
        val parsed = notifyLeadHoursList.split(Regex("[,，\\s]+"))
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 0..168 }.distinct().take(8)
        return parsed.ifEmpty { listOf(24) }
    }
    /** 下班提醒時機："before"=下班前 / "after"=下班後（默認） */
    var clockOutMode: String
        get() = getS("clockOutMode", "after").let { if (it == "before") "before" else "after" }
        set(v) = putS("clockOutMode", if (v == "before") "before" else "after")
    /** 下班前/後分鐘數；未設定時遷移舊 clockOutAfter */
    var clockOutMinutes: Int
        get() = getI("clockOutMinutes", -1).let { if (it >= 0) it else getI("clockOutAfter", 1) }
        set(v) = putI("clockOutMinutes", v)

    fun cachePut(key: String, json: String) {
        runCatching { File(cacheDir, key.replace(Regex("[^A-Za-z0-9_.-]"), "_")).writeText(json) }
    }
    fun cacheGet(key: String): String? =
        runCatching { File(cacheDir, key.replace(Regex("[^A-Za-z0-9_.-]"), "_")).takeIf { it.exists() }?.readText() }.getOrNull()

    // 離線寫隊列：[{method,path,body}]
    fun queueAdd(method: String, path: String, body: String?) {
        runCatching {
            val arr = queueList().toMutableList()
            arr.add(JsonObject().apply {
                addProperty("method", method); addProperty("path", path)
                if (body != null) addProperty("body", body)
            })
            putS("queue", Gson().toJson(arr))
        }
    }
    fun queueList(): List<JsonObject> {
        val raw = getS("queue", "[]")
        return runCatching {
            JsonParser.parseString(raw).asJsonArray.objects()
        }.getOrDefault(emptyList())
    }
    fun queueClear() = putS("queue", "[]")
    fun queueCount() = queueList().size
}

object Api {
    /** timeoutMs 為讀超時（導入識別需加長，如 120_000）；連接超時固定上限 12s */
    suspend fun call(method: String, path: String, body: JsonObject? = null, auth: Boolean = true,
                     timeoutMs: Int = 20000): JsonObject =
        withContext(Dispatchers.IO) {
            val conn = try {
                (URL(Store.server + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = minOf(12000, timeoutMs); readTimeout = timeoutMs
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

    /** POST 下載文件流（如備份 ZIP）：返回 (bytes, Content-Disposition 文件名)；
     *  錯誤響應仍是 JSON {error}，原文拋 ApiException */
    suspend fun download(path: String, body: JsonObject, timeoutMs: Int = 60000): Pair<ByteArray, String> =
        withContext(Dispatchers.IO) {
            val conn = try {
                (URL(Store.server + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 12000; readTimeout = timeoutMs
                    setRequestProperty("Content-Type", "application/json")
                    if (Store.token.isNotEmpty())
                        setRequestProperty("Authorization", "Bearer ${Store.token}")
                    doOutput = true
                    outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
            } catch (e: Exception) { throw OfflineException() }
            val code: Int
            try { code = conn.responseCode } catch (e: Exception) { throw OfflineException() }
            if (code !in 200..299) {
                val text = runCatching {
                    conn.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
                }.getOrDefault("")
                val json = runCatching { JsonParser.parseString(text).asJsonObject }
                    .getOrElse { JsonObject() }
                throw ApiException(code, json.s("error", "請求失敗（$code）"))
            }
            val bytes = try {
                conn.inputStream.use { it.readBytes() }
            } catch (e: Exception) { throw OfflineException() }
            val cd = conn.getHeaderField("Content-Disposition") ?: ""
            val name = Regex("filename=([^;]+)").find(cd)?.groupValues?.get(1)
                ?.trim()?.trim('"')?.substringAfterLast('/')?.substringAfterLast('\\') ?: ""
            bytes to name
        }

    /** GET 帶緩存：成功寫緩存，離線讀緩存（返回 pair 第二值=true 表示緩存） */
    suspend fun getCached(path: String): Pair<JsonObject, Boolean> {
        return try {
            val r = call("GET", path)
            Store.cachePut(path, r.toString())
            r to false
        } catch (e: OfflineException) {
            val c = Store.cacheGet(path)
            val parsed = c?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }
            if (parsed != null) parsed to true else throw e
        }
    }

    /** 寫操作：離線入隊列 */
    suspend fun write(method: String, path: String, body: JsonObject? = null): Boolean =
        writeResult(method, path, body) != null

    /** 寫操作並回傳服務器響應（單日校準用）；離線入隊列返回 null，服務器錯誤拋 ApiException */
    suspend fun writeResult(method: String, path: String, body: JsonObject? = null): JsonObject? {
        return try {
            call(method, path, body)
        } catch (e: OfflineException) {
            Store.queueAdd(method, path, body?.toString()); null
        }
    }

    /** 同步隊列，返回 (成功數, 失敗數)；衝突/錯誤以服務器為準丟棄並計失敗 */
    suspend fun syncQueue(): Pair<Int, Int> {
        val items = Store.queueList()
        if (items.isEmpty()) return 0 to 0
        var ok = 0; var fail = 0
        for (it in items) {
            try {
                val body = if (it.has("body")) runCatching { JsonParser.parseString(it.s("body")).asJsonObject }.getOrNull() else null
                call(it.s("method"), it.s("path"), body); ok++
            } catch (e: OfflineException) {
                return ok to -1 // 仍離線，保留隊列
            } catch (e: Exception) { fail++ }
        }
        Store.queueClear()
        return ok to fail
    }
}
