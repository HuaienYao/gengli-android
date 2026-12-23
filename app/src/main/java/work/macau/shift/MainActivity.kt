package work.macau.shift

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { enableEdgeToEdge() } // 全屏繪製，內容用 statusBarsPadding 避開狀態欄
        // 崩潰留痕：寫 last-crash.txt 後交回系統（不吞崩潰，便於下次定位）
        runCatching {
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { th, e ->
                runCatching {
                    java.io.File(filesDir, "last-crash.txt")
                        .writeText(e.stackTraceToString())
                }
                prev?.uncaughtException(th, e)
            }
        }
        runCatching { Store.init(this) }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        setContent { AppRoot() }
    }
}

enum class Screen { HOME, SHIFTS, LEAVE_AL, LEAVE_SL, COMP, OT, SUMMARY, PREDICT, SETTINGS, STATS, SEARCH,
    THEMES, IMPORT, HOLIDAY_IMPORT, BACKUP }

class AppState {
    var loggedIn by mutableStateOf(Store.token.isNotEmpty())
    var screen by mutableStateOf(Screen.HOME)
    var theme by mutableStateOf(themeById(Store.themeId))
    var displaySize by mutableStateOf(Store.displaySize)
    var me by mutableStateOf<JsonObject?>(null)
    var shifts by mutableStateOf<List<Shift>>(emptyList())
    var home by mutableStateOf<JsonObject?>(null)
    var month by mutableStateOf(YearMonth.from(todayMacau()))
    var days by mutableStateOf<Map<String, DayEntry>>(emptyMap())
    var holidays by mutableStateOf<Map<String, JsonObject>>(emptyMap())
    // 日曆頭尾上下月格子（淡色顯示，不可點）
    var adjacentDays by mutableStateOf<Map<String, DayEntry>>(emptyMap())
    var adjacentHolidays by mutableStateOf<Map<String, JsonObject>>(emptyMap())
    var warnings by mutableStateOf<JsonObject?>(null)
    var offline by mutableStateOf(false)
    var loading by mutableStateOf(false)
    var brushMode by mutableStateOf(false)
    var brushShift by mutableStateOf<Shift?>(null)
    var brushSystem by mutableStateOf<String?>(null)
    var brushCount by mutableStateOf(0)
    var brushClear by mutableStateOf(false)
    // 本次批量會話首次觸碰日期的原值快照（date->prev JSON），取消本次批量時恢復
    val brushUndo = mutableMapOf<String, JsonObject>()
    val scale: Float get() = when (displaySize) { "small" -> 0.9f; "large" -> 1.12f; else -> 1f }
    val settings: JsonObject get() = me?.o("settings") ?: JsonObject()
}

@Composable
fun AppRoot() {
    val st = remember { AppState() }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    suspend fun loadMonth(m: YearMonth) {
        val (roster, cached) = Api.getCached("/api/roster?month=$m")
        // 上/下月數據供日曆頭尾格子淡色顯示；取不到（離線無緩存）就留空，不拖垮本月
        val adjDays = mutableMapOf<String, DayEntry>()
        val adjHolidays = mutableMapOf<String, JsonObject>()
        for (mm in listOf(m.minusMonths(1), m.plusMonths(1))) {
            runCatching {
                val r = Api.getCached("/api/roster?month=$mm").first
                r.a("days").objects()
                    .mapNotNull { runCatching { DayEntry.from(it) }.getOrNull() }
                    .forEach { adjDays[it.date] = it }
                r.a("holidays").objects().forEach { adjHolidays[it.s("date")] = it }
            }
        }
        if (m == st.month) {
            st.days = roster.a("days").objects()
                .mapNotNull { runCatching { DayEntry.from(it) }.getOrNull() }.associateBy { it.date }
            st.holidays = roster.a("holidays").objects().associateBy { it.s("date") }
            st.adjacentDays = adjDays
            st.adjacentHolidays = adjHolidays
            st.offline = cached
        }
        runCatching { st.warnings = Api.getCached("/api/warnings?month=$m").first }
    }
    suspend fun loadAll() {
        st.loading = true
        try {
            val (ok, fail) = Api.syncQueue()
            if (ok > 0) toast("離線修改已同步 $ok 項")
            if (fail > 0) toast("$fail 項離線修改與服務器衝突，已以服務器為準")
            st.me = Api.getCached("/api/me").first
            val s = st.settings
            if (s.s("theme").isNotEmpty()) { st.theme = themeById(s.s("theme")); Store.themeId = s.s("theme") }
            if (s.s("displaySize").isNotEmpty()) { st.displaySize = s.s("displaySize"); Store.displaySize = s.s("displaySize") }
            st.shifts = Api.getCached("/api/shifts").first.a("shifts").objects()
                .mapNotNull { runCatching { Shift.from(it) }.getOrNull() }
            st.home = Api.getCached("/api/summary/home").first
            loadMonth(st.month)
            // 預載本月+下月供 widget/通知
            val cur = YearMonth.from(todayMacau())
            if (cur != st.month) runCatching { Api.getCached("/api/roster?month=$cur") }
            runCatching { Api.getCached("/api/roster?month=${cur.plusMonths(1)}") }
            // 通知/小工具絕不能拖垮登錄：各自隔離
            runCatching { Notify.reschedule(ctx) }
            runCatching { ShiftWidget.refresh(ctx) }
        } catch (e: ApiException) {
            if (e.code == 401) { Store.token = ""; st.loggedIn = false } else toast(e.message ?: "載入失敗")
        } catch (e: OfflineException) {
            st.offline = true; toast("離線模式，顯示緩存數據")
            runCatching {
                st.me = Api.getCached("/api/me").first
                st.shifts = Api.getCached("/api/shifts").first.a("shifts").objects()
                    .mapNotNull { runCatching { Shift.from(it) }.getOrNull() }
                st.home = Api.getCached("/api/summary/home").first
                loadMonth(st.month)
            }
        } catch (e: Exception) {
            toast("載入出錯：${e.message ?: e.javaClass.simpleName}")
        } finally { st.loading = false }
    }
    LaunchedEffect(st.loggedIn) { if (st.loggedIn) runCatching { loadAll() } }

    GengLiTheme(st.theme) {
        Surface(Modifier.fillMaxSize(), color = st.theme.bg) {
          Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            if (!st.loggedIn) {
                LoginScreen(onDone = { st.loggedIn = true })
            } else when (st.screen) {
                Screen.HOME -> HomeScreen(st,
                    onMonth = { m -> st.month = m; scope.launch { runCatching { loadMonth(m) } } },
                    onReload = { scope.launch { loadAll() } },
                    toast = ::toast)
                else -> SubScreen(st, onBack = { st.screen = Screen.HOME },
                    onReload = { scope.launch { loadAll() } }, toast = ::toast)
            }
          }
        }
    }
}

@Composable
fun LoginScreen(onDone: () -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    var server by remember { mutableStateOf(Store.server) }
    var username by remember { mutableStateOf(Store.username) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var isRegister by remember { mutableStateOf(false) }
    var regOpen by remember { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(server) {
        regOpen = runCatching {
            Store.server = server
            Api.call("GET", "/api/auth/registration-open", auth = false).b("open")
        }.getOrNull()
    }
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("更曆", fontSize = 52.sp, fontWeight = FontWeight.Bold, color = t.accent)
        Text("Shift Calendar", color = t.muted, fontSize = 15.sp)
        Spacer(Modifier.height(36.dp))
        OutlinedTextField(server, { server = it }, label = { Text("服務器地址") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(username, { username = it }, label = { Text("用戶名") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        if (isRegister) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(email, { email = it }, label = { Text("電郵") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
        }
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(password, { password = it }, label = { Text("密碼") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        if (error.isNotEmpty()) {
            Spacer(Modifier.height(10.dp)); Text(error, color = LEAVE_RED, fontSize = 13.sp)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                busy = true; error = ""
                scope.launch {
                    try {
                        Store.server = server
                        val body = JsonObject().apply {
                            addProperty("username", username.trim()); addProperty("password", password)
                            if (isRegister) addProperty("email", email.trim())
                        }
                        val r = Api.call("POST", if (isRegister) "/api/auth/register" else "/api/auth/login", body, auth = false)
                        if (r.s("token").isEmpty()) { error = "登錄失敗：服務器未返回憑證"; return@launch }
                        Store.token = r.s("token"); Store.username = username.trim()
                        onDone()
                    } catch (e: Exception) { error = e.message ?: "失敗" } finally { busy = false }
                }
            },
            enabled = !busy && username.isNotBlank() && password.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp)
        ) { Text(if (busy) "處理中…" else if (isRegister) "註冊" else "登入", fontSize = 16.sp) }
        Spacer(Modifier.height(12.dp))
        if (regOpen == true) {
            TextButton(onClick = { isRegister = !isRegister }) {
                Text(if (isRegister) "已有賬號，去登入" else "沒有賬號？註冊")
            }
        } else if (regOpen == false) {
            Text("註冊已關閉（管理員設定）", color = t.muted, fontSize = 12.sp)
        }
    }
}

val WEEK = listOf("日", "一", "二", "三", "四", "五", "六")
val SYSTEM_TYPES = listOf("RDO" to "RDO", "AL" to "AL", "SL" to "SL", "COMP" to "補假", "PH" to "公假")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(st: AppState, onMonth: (YearMonth) -> Unit, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    var sheetDate by remember { mutableStateOf<LocalDate?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    val today = todayMacau()

    suspend fun afterWrite(online: Boolean) {
        if (!online) toast("已離線保存，聯網後自動同步")
        onReload()
    }
    fun brushTap(date: LocalDate) {
        val body = JsonObject().apply {
            add("dates", JsonArray().apply { add(date.toString()) })
            if (st.brushClear) addProperty("clear", true)
            else {
                st.brushShift?.let { addProperty("shiftId", it.id) }
                st.brushSystem?.let { addProperty("systemCode", it) }
            }
        }
        scope.launch {
            try {
                val r = Api.call("POST", "/api/roster/batch", body)
                val prev = r.a("prev").objects().firstOrNull()
                if (prev != null && date.toString() !in st.brushUndo)
                    st.brushUndo[date.toString()] = prev
                st.brushCount++; afterWrite(true)
            } catch (e: OfflineException) {
                Api.write("POST", "/api/roster/batch", body) // 入離線隊列（撤銷需聯網）
                st.brushCount++; afterWrite(false)
            } catch (e: Exception) { toast(e.message ?: "批量失敗") }
        }
    }
    fun cancelBrush() {
        val rows = st.brushUndo.values.toList()
        st.brushMode = false; st.brushCount = 0; st.brushUndo.clear()
        if (rows.isEmpty()) { toast("已取消本次批量"); return }
        scope.launch {
            try {
                val body = JsonObject().apply {
                    add("rows", JsonArray().apply { rows.forEach { add(it) } })
                }
                Api.call("POST", "/api/roster/restore-days", body)
                toast("已取消本次批量，恢復 ${rows.size} 天原值")
                onReload()
            } catch (e: Exception) { toast("恢復失敗：${e.message ?: "網絡錯誤"}") }
        }
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            item {
                Spacer(Modifier.height(10.dp))
                TodayCard(st)
                if (st.offline || Store.queueCount() > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        if (Store.queueCount() > 0) "離線中 · ${Store.queueCount()} 項待同步" else "離線模式 · 顯示緩存",
                        color = OT_ORANGE, fontSize = 12.sp
                    )
                }
                // 月份行
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${st.month.year}年${st.month.monthValue}月 ⌄",
                        fontSize = (23 * st.scale).sp, fontWeight = FontWeight.Bold, color = t.text,
                        modifier = Modifier.clickable { pickerOpen = true }.padding(4.dp))
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { onMonth(st.month.minusMonths(1)) }) { Text("‹", fontSize = 26.sp, color = t.text) }
                    IconButton(onClick = { onMonth(st.month.plusMonths(1)) }) { Text("›", fontSize = 26.sp, color = t.text) }
                    IconButton(onClick = {
                        st.brushMode = !st.brushMode; st.brushCount = 0; st.brushUndo.clear()
                        if (st.brushMode && !st.brushClear && st.brushShift == null && st.brushSystem == null)
                            st.brushShift = st.shifts.firstOrNull { it.kind == "work" }
                    }) { Icon(if (st.brushMode) Icons.Default.Check else Icons.Default.Add, "批量排班", tint = t.text) }
                    IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.Menu, "菜單", tint = t.text) }
                }
                if (st.brushMode) BrushBar(st,
                    onDone = {
                        st.brushMode = false; st.brushUndo.clear()
                        toast("批量排班完成，共處理 ${st.brushCount} 天"); st.brushCount = 0
                    },
                    onCancel = { cancelBrush() })
                // 星期行
                Row(Modifier.fillMaxWidth()) {
                    WEEK.forEachIndexed { idx, w ->
                        Text(w, Modifier.weight(1f), textAlign = TextAlign.Center, fontSize = 12.sp,
                            color = if (idx == 0) LEAVE_RED else t.muted)
                    }
                }
                Spacer(Modifier.height(4.dp))
                CalendarGrid(st) { date ->
                    if (st.brushMode) brushTap(date) else sheetDate = date
                }
                // 提醒條（日曆下方）
                val lines = st.warnings?.a("lines")?.strings() ?: emptyList()
                val over = st.warnings?.a("overLimit")?.objects() ?: emptyList()
                if (lines.isNotEmpty() || over.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(t.warnBg).padding(12.dp)
                    ) {
                        lines.forEach { Text(it, color = t.warnText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                        over.forEach { Text("超限：${it.s("date")} ${it.s("text")}", color = t.warnText, fontSize = 13.sp) }
                    }
                }
                Spacer(Modifier.height(10.dp))
                // AL/SL/補假三卡
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val h = st.home
                    InfoCard(Modifier.weight(1f), "AL 年假", "${fmtNum(h?.d("alRemaining") ?: 0.0)} 天剩餘",
                        (h?.let { if (it.d("alQuota") > 0) (it.d("alRemaining") / it.d("alQuota")).toFloat() else 0f } ?: 0f),
                        WORK_GREEN) { st.screen = Screen.LEAVE_AL }
                    InfoCard(Modifier.weight(1f), "SL 病假",
                        "${fmtNum(h?.d("slUsed") ?: 0.0)}/${fmtNum(h?.d("slQuota") ?: 6.0)} 天已用",
                        (h?.let { if (it.d("slQuota") > 0) (it.d("slUsed") / it.d("slQuota")).toFloat() else 0f } ?: 0f),
                        LEAVE_RED) { st.screen = Screen.LEAVE_SL }
                    InfoCard(Modifier.weight(1f), "補假", "${fmtNum(h?.d("compBalance") ?: 0.0)} 天餘額",
                        ((h?.d("compBalance") ?: 0.0) / 5).toFloat().coerceIn(0f, 1f),
                        t.accent) { st.screen = Screen.COMP }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (menuOpen) {
        ModalBottomSheet(onDismissRequest = { menuOpen = false }) {
            MenuSheet(st, close = { menuOpen = false }, toast = toast)
        }
    }
    if (pickerOpen) {
        MonthPicker(st.month, onPick = { onMonth(it); pickerOpen = false }, onDismiss = { pickerOpen = false })
    }
    sheetDate?.let { date ->
        ModalBottomSheet(onDismissRequest = { sheetDate = null }) {
            DaySheet(st, date, close = { sheetDate = null }, afterWrite = { on -> scope.launch { afterWrite(on) } }, toast = toast)
        }
    }
}

@Composable
fun TodayCard(st: AppState) {
    val t = LocalTheme.current
    val today = todayMacau()
    // 今日/明日可能不在當前瀏覽月，用緩存
    val todayEntry = st.days[today.toString()] ?: runCatching { cachedDay(today) }.getOrNull()
    val tomorrowEntry = st.days[today.plusDays(1).toString()]
        ?: runCatching { cachedDay(today.plusDays(1)) }.getOrNull()
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(Brush.horizontalGradient(listOf(t.cardA, t.cardB)))
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1.4f)) {
            Text("今天 · ${today.monthValue}月${today.dayOfMonth}日 星期${WEEK[today.dayOfWeek.value % 7]}",
                color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            Text(daySummary(todayEntry), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val extra = buildString {
                todayEntry?.let {
                    if (it.actualStart.isNotEmpty() || it.actualEnd.isNotEmpty())
                        append("實際 ${it.actualStart}–${it.actualEnd}")
                    if (it.otMinutes > 0) append(if (isEmpty()) "OT +${fmtHours(it.otMinutes)}" else " · OT +${fmtHours(it.otMinutes)}")
                    if (it.note.isNotEmpty()) append(if (isEmpty()) it.note else " · ${it.note}")
                }
            }
            if (extra.isNotEmpty()) Text(extra, color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text("明天", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            Text(daySummary(tomorrowEntry), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun InfoCard(mod: Modifier, title: String, value: String, frac: Float, color: Color, onClick: () -> Unit) {
    val t = LocalTheme.current
    Column(
        mod.clip(RoundedCornerShape(14.dp)).background(t.surface)
            .border(1.dp, t.border, RoundedCornerShape(14.dp))
            .clickable { onClick() }.padding(12.dp)
    ) {
        Text("$title ›", color = t.muted, fontSize = 12.sp)
        Text(value, color = t.text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { frac.coerceIn(0f, 1f) }, color = color,
            trackColor = t.border, modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
        )
    }
}

@Composable
fun BrushBar(st: AppState, onDone: () -> Unit, onCancel: () -> Unit) {
    val t = LocalTheme.current
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(t.surface)
            .border(1.dp, t.accent, RoundedCornerShape(14.dp)).padding(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("批量排班：選刷子後連續點日期（已處理 ${st.brushCount} 天）",
                color = t.text, fontSize = 13.sp, modifier = Modifier.weight(1f))
            if (st.brushCount > 0)
                TextButton(onClick = onCancel) { Text("取消本次批量", color = LEAVE_RED) }
            Button(onClick = onDone, shape = RoundedCornerShape(10.dp)) { Text("完成") }
        }
        Spacer(Modifier.height(8.dp))
        LazyVerticalGrid(GridCells.Adaptive(72.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 150.dp)) {
            items(st.shifts) { s ->
                val sel = st.brushShift?.id == s.id
                Chip(s.label, if (s.kind == "leave") LEAVE_RED else WORK_GREEN, sel && !st.brushClear) {
                    st.brushShift = s; st.brushSystem = null; st.brushClear = false
                }
            }
            items(SYSTEM_TYPES) { (code, label) ->
                Chip(label, LEAVE_RED, st.brushSystem == code && !st.brushClear) {
                    st.brushSystem = code; st.brushShift = null; st.brushClear = false
                }
            }
            item { Chip("🗑 批量清除", Color(0xFF374151), st.brushClear) { st.brushClear = true } }
        }
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
fun Chip(label: String, color: Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(99.dp)).background(color)
            .then(if (selected) Modifier.border(2.5.dp, LocalTheme.current.text, RoundedCornerShape(99.dp)) else Modifier)
            .clickable { onClick() }.padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text((if (selected) "✓ " else "") + label, color = Color.White, fontWeight = FontWeight.Bold,
            fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
fun CalendarGrid(st: AppState, onTap: (LocalDate) -> Unit) {
    val t = LocalTheme.current
    val first = st.month.atDay(1)
    val startOffset = first.dayOfWeek.value % 7 // 週日起
    val gridStart = first.minusDays(startOffset.toLong())
    val warnWeeks = st.warnings?.a("highlightWeeks")?.objects() ?: emptyList()
    fun inWarnWeek(d: LocalDate) = warnWeeks.any {
        val s = runCatching { LocalDate.parse(it.s("start")) }.getOrNull()
        val e = runCatching { LocalDate.parse(it.s("end")) }.getOrNull()
        s != null && e != null && !d.isBefore(s) && !d.isAfter(e)
    }
    val cellH = (96 * st.scale).dp
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val rows = (startOffset + st.month.lengthOfMonth() + 6) / 7
        for (row in 0 until rows) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (col in 0 until 7) {
                    val date = gridStart.plusDays((row * 7 + col).toLong())
                    val inMonth = YearMonth.from(date) == st.month
                    // 上下月格子淡色顯示日期+班次（DayCell 內 alpha 0.45），不可點
                    DayCell(st, date, inMonth, inMonth && inWarnWeek(date), cellH, Modifier.weight(1f)) {
                        if (inMonth) onTap(date)
                    }
                }
            }
        }
    }
}

@Composable
fun DayCell(st: AppState, date: LocalDate, inMonth: Boolean, warn: Boolean,
            height: androidx.compose.ui.unit.Dp, mod: Modifier, onTap: () -> Unit) {
    val t = LocalTheme.current
    val e = if (inMonth) st.days[date.toString()] else st.adjacentDays[date.toString()]
    val hol = if (inMonth) st.holidays[date.toString()] else st.adjacentHolidays[date.toString()]
    val isToday = date == todayMacau()
    val bg = when {
        warn -> t.warnBg
        e?.isLeave == true -> t.leaveBg
        else -> t.surface
    }
    Column(
        mod.height(height).alpha(if (inMonth) 1f else 0.45f)
            .clip(RoundedCornerShape(10.dp)).background(bg)
            .border(
                if (isToday && inMonth) 3.dp else 1.dp,
                if (isToday && inMonth) t.accent else if (warn) OT_ORANGE else t.border,
                RoundedCornerShape(10.dp)
            )
            .clickable(enabled = inMonth) { onTap() }.padding(horizontal = 3.dp, vertical = 4.dp)
    ) {
        // 當日格與其他日期同樣式（日期數字+星期），只靠上方 3dp accent 邊框高亮
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("${date.dayOfMonth}", fontSize = 12.sp,
                color = when {
                    !inMonth -> t.muted.copy(alpha = 0.45f)
                    date.dayOfWeek.value == 7 -> LEAVE_RED
                    else -> t.muted
                })
            Spacer(Modifier.weight(1f))
            Text(WEEK[date.dayOfWeek.value % 7], fontSize = 9.sp, color = t.muted.copy(alpha = 0.55f))
        }
        Spacer(Modifier.height(5.dp))
        if (e != null && e.displayLabel.isNotEmpty()) {
            val label = e.displayLabel
            val fs = when {
                label.length <= 4 -> 15f
                label.length <= 5 -> 13.5f
                label.length <= 7 -> 11.5f
                else -> 10f
            } * st.scale
            Box(
                Modifier.fillMaxWidth().height((30 * st.scale).dp).clip(RoundedCornerShape(99.dp))
                    .background(if (e.isWork) WORK_GREEN else LEAVE_RED),
                contentAlignment = Alignment.Center
            ) {
                Text(label, color = Color.White, fontSize = fs.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Clip)
            }
        }
        // 小字：OT/補假、公假名、備註
        val sub1 = buildString {
            if (e != null && e.otMinutes > 0) append("OT +${fmtHours(e.otMinutes)}")
            if (e != null && e.compEarn > 0) append(if (isEmpty()) "補假+${fmtNum(e.compEarn)}" else " 補+${fmtNum(e.compEarn)}")
        }
        if (sub1.isNotEmpty()) Text(sub1, color = OT_ORANGE, fontSize = (8.5f * st.scale).sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Clip,
            modifier = Modifier.padding(top = 2.dp))
        val holName = e?.holidayName?.ifEmpty { hol?.s("name") ?: "" } ?: (hol?.s("name") ?: "")
        if (holName.isNotEmpty()) {
            val kind = e?.holidayKind?.ifEmpty { hol?.s("kind") ?: "" } ?: (hol?.s("kind") ?: "")
            val prefix = when (kind) { "MH" -> if (e?.isWork == true) "公假上班 " else "公假 "; "COMPANY" -> "公司假 "; "BANK" -> "銀行假 "; else -> "" }
            Text(prefix + holName, color = if (kind == "MH") LEAVE_RED else OT_ORANGE,
                fontSize = (8f * st.scale).sp, maxLines = 2, lineHeight = (9.5f * st.scale).sp,
                overflow = TextOverflow.Ellipsis)
        }
        if (e != null && e.note.isNotEmpty()) {
            val nfs = when {
                e.note.length <= 6 -> 9f; e.note.length <= 10 -> 8f; else -> 7f
            } * st.scale
            Text(e.note, color = t.muted, fontSize = nfs.sp, maxLines = 2,
                lineHeight = (nfs + 1.5f).sp, overflow = TextOverflow.Ellipsis)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MonthPicker(current: YearMonth, onPick: (YearMonth) -> Unit, onDismiss: () -> Unit) {
    var year by remember { mutableStateOf(current.year) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { year-- }) { Text("‹", fontSize = 24.sp) }
                Text("${year}年", fontSize = 19.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
                IconButton(onClick = { year++ }) { Text("›", fontSize = 24.sp) }
            }
            LazyVerticalGrid(GridCells.Fixed(4), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.height(170.dp)) {
                items((1..12).toList()) { m ->
                    val ym = YearMonth.of(year, m)
                    val sel = ym == current
                    val isCur = ym == YearMonth.from(todayMacau())
                    Box(
                        Modifier.height(46.dp).clip(RoundedCornerShape(12.dp))
                            .background(if (sel) LocalTheme.current.accent else LocalTheme.current.surface)
                            .border(if (isCur) 2.dp else 1.dp,
                                if (isCur) LocalTheme.current.accent else LocalTheme.current.border,
                                RoundedCornerShape(12.dp))
                            .clickable { onPick(ym) },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("${m}月",
                            color = if (sel) LocalTheme.current.onAccent else LocalTheme.current.text,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
            Button(onClick = { onPick(YearMonth.from(todayMacau())) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                shape = RoundedCornerShape(12.dp)) { Text("回到本月") }
            Spacer(Modifier.height(14.dp))
        }
    }
}
