package work.macau.shift

import android.Manifest
import android.app.Activity
import android.app.TimePickerDialog
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
    THEMES, IMPORT, HOLIDAY_IMPORT, BACKUP, ADMIN }

class AppState {
    var loggedIn by mutableStateOf(Store.token.isNotEmpty())
    var screen by mutableStateOf(Screen.HOME)
    var theme by mutableStateOf(themeById(Store.themeId))
    var displaySize by mutableStateOf(Store.displaySize)
    var me by mutableStateOf<JsonObject?>(null)
    var mustChangePassword by mutableStateOf(false)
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
    val brushUndoLocal = mutableMapOf<String, DayEntry?>() // 同上本地物件，取消時樂觀恢復
    // 今日/明日卡數據（可能不在瀏覽月），樂觀更新同步維護
    var spotDays by mutableStateOf<Map<String, DayEntry>>(emptyMap())
    // 後台同步 scope：面板關閉/頁面切換不取消（樂觀更新的請求必須跑完）
    val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    // 底部提示條（已填入/已清除這一天 + 撤銷），與網站 toast 一致
    var snack by mutableStateOf<Pair<String, (() -> Unit)?>?>(null)
    private var snackGen = 0
    fun showSnack(msg: String, undo: (() -> Unit)? = null) {
        val gen = ++snackGen
        snack = msg to undo
        ioScope.launch { delay(6500); if (gen == snackGen) snack = null }
    }
    private var warnGen = 0

    /** 樂觀套用單日（null=清除）：本月/上下月/今日卡三處同步 */
    fun applyDay(date: String, e: DayEntry?) {
        val d = runCatching { LocalDate.parse(date) }.getOrNull() ?: return
        if (YearMonth.from(d) == month) days = if (e == null) days - date else days + (date to e)
        else adjacentDays = if (e == null) adjacentDays - date else adjacentDays + (date to e)
        val today = todayMacau()
        if (d == today || d == today.plusDays(1))
            spotDays = if (e == null) spotDays - date else spotDays + (date to e)
    }
    fun snapshotDay(date: String): Triple<DayEntry?, DayEntry?, DayEntry?> =
        Triple(days[date], adjacentDays[date], spotDays[date])
    fun restoreDay(date: String, snap: Triple<DayEntry?, DayEntry?, DayEntry?>) {
        days = if (snap.first == null) days - date else days + (date to snap.first!!)
        adjacentDays = if (snap.second == null) adjacentDays - date else adjacentDays + (date to snap.second!!)
        spotDays = if (snap.third == null) spotDays - date else spotDays + (date to snap.third!!)
    }
    /** 警告條防抖後台刷新（連續刷子只發最後一次） */
    fun scheduleWarnings() {
        val gen = ++warnGen; val m = month
        ioScope.launch {
            delay(500)
            if (gen == warnGen) runCatching { warnings = Api.getCached("/api/warnings?month=$m").first }
        }
    }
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
            val today = todayMacau()
            st.spotDays = listOf(today, today.plusDays(1)).mapNotNull { d ->
                (st.days[d.toString()] ?: adjDays[d.toString()]
                    ?: runCatching { cachedDay(d) }.getOrNull())?.let { d.toString() to it }
            }.toMap()
        }
        runCatching { st.warnings = Api.getCached("/api/warnings?month=$m").first }
    }
    suspend fun loadAll() {
        st.loading = true
        try {
            val (ok, fail) = Api.syncQueue()
            if (ok > 0) toast("離線修改已同步 $ok 項")
            if (fail > 0) toast("$fail 項離線修改與服務器衝突，已以服務器為準")
            st.me = Api.call("GET", "/api/me")
            Store.cachePut("/api/me", st.me.toString())
            st.mustChangePassword = st.me?.b("mustChangePassword") == true
            if (st.mustChangePassword) return // 強制改密頁，改完才載入主界面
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

    var splash by remember { mutableStateOf(true) }
    GengLiTheme(st.theme) {
      Box(Modifier.fillMaxSize()) {
        Surface(Modifier.fillMaxSize(), color = st.theme.bg) {
          Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            if (!st.loggedIn) {
                LoginScreen(onDone = { st.loggedIn = true })
            } else if (st.mustChangePassword) {
                ChangePasswordScreen(st, onDone = { scope.launch { loadAll() } },
                    onLogout = { Store.token = ""; st.mustChangePassword = false; st.loggedIn = false })
            } else {
                // 返回手勢/鍵：子頁回日曆（配合下方過渡動畫）
                BackHandler(enabled = st.screen != Screen.HOME) { st.screen = Screen.HOME }
                AnimatedContent(
                    targetState = st.screen, label = "screen",
                    transitionSpec = {
                        val forward = targetState != Screen.HOME
                        (slideInHorizontally(tween(260)) { if (forward) it / 4 else -it / 4 } + fadeIn(tween(260)))
                            .togetherWith(slideOutHorizontally(tween(260)) { if (forward) -it / 4 else it / 4 } + fadeOut(tween(200)))
                    }
                ) { screen ->
                    when (screen) {
                        Screen.HOME -> HomeScreen(st,
                            onMonth = { m -> st.month = m; scope.launch { runCatching { loadMonth(m) } } },
                            onReload = { scope.launch { loadAll() } },
                            toast = ::toast)
                        else -> SubScreen(st, onBack = { st.screen = Screen.HOME },
                            onReload = { scope.launch { loadAll() } }, toast = ::toast)
                    }
                }
            }
            // 底部提示條：✓ 已填入這一天 [撤銷]
            st.snack?.let { (msg, undo) ->
                Row(
                    Modifier.align(Alignment.BottomCenter)
                        .padding(horizontal = 18.dp, vertical = 26.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF14532D))
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(msg, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    if (undo != null) {
                        Spacer(Modifier.width(14.dp))
                        Text("撤銷", color = Color(0xFFA7F3D0), fontWeight = FontWeight.Black,
                            fontSize = 14.sp,
                            modifier = Modifier.clip(RoundedCornerShape(99.dp))
                                .border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(99.dp))
                                .clickable { st.snack = null; undo() }
                                .padding(horizontal = 14.dp, vertical = 6.dp))
                    }
                }
            }
          }
        }
        // 啟動動畫覆蓋層：主界面在底層並行預載，不拖慢登錄；點擊跳過
        AnimatedVisibility(visible = splash,
            exit = fadeOut(tween(380)) + scaleOut(tween(380), targetScale = 1.06f)) {
            SplashOverlay(st.theme) { splash = false }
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
    var regMode by remember { mutableStateOf("") } // closed|invite|open
    var inviteCode by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var serverOpen by remember { mutableStateOf(false) } // 服務器地址默認隱藏，底部小字展開
    LaunchedEffect(server) {
        runCatching {
            Store.server = server
            val r = Api.call("GET", "/api/auth/registration-open", auth = false)
            regMode = r.s("mode").ifEmpty { if (r.b("open")) "open" else "closed" }
            regOpen = regMode != "closed"
        }.onFailure { regOpen = null }
    }
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("更曆", fontSize = 52.sp, fontWeight = FontWeight.Bold, color = t.accent)
        Text("Shift Calendar", color = t.muted, fontSize = 15.sp)
        Spacer(Modifier.height(36.dp))
        if (serverOpen) {
            OutlinedTextField(server, { server = it }, label = { Text("服務器地址") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Text("默認 https://shift.macau.work，一般不用改",
                color = t.muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(10.dp))
        }
        OutlinedTextField(username, { username = it }, label = { Text("用戶名") },
            modifier = Modifier.fillMaxWidth(), singleLine = true)
        if (isRegister) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(email, { email = it }, label = { Text("電郵") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            if (regMode == "invite") {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(inviteCode, { inviteCode = it }, label = { Text("邀請碼（必填）") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
            }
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
                            if (isRegister) {
                                addProperty("email", email.trim())
                                if (inviteCode.isNotBlank()) addProperty("inviteCode", inviteCode.trim())
                            }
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
        if (isRegister && regMode == "invite")
            Text("邀請碼註冊：請填寫管理員給你的邀請碼", color = t.muted, fontSize = 12.sp)
        Spacer(Modifier.height(28.dp))
        Text(if (serverOpen) "收起服務器設置" else "服務器設置",
            color = t.muted, fontSize = 12.sp,
            modifier = Modifier.clickable { serverOpen = !serverOpen }.padding(8.dp))
    }
}

val WEEK = listOf("日", "一", "二", "三", "四", "五", "六")
val SYSTEM_TYPES = listOf("RDO" to "RDO", "AL" to "AL", "SL" to "SL", "COMP" to "補假", "PH" to "公假")

// ---------- 樂觀更新（點選即顯示，後台同步，失敗回滾） ----------
// 舊流程：寫入 → loadAll 全量重拉（me/shifts/home/本月+上下月/警告/預載，
// 十餘個請求串行）後日曆才更新。現：本地立即套用，寫入接口回傳單日
// 權威數據+首頁餘額校準，警告條防抖後台刷新。
fun calcOTLocal(start: String, end: String, actualStart: String, actualEnd: String, minMinutes: Int): Int {
    fun mins(t: String): Int? {
        val parts = t.split(":"); if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return h * 60 + m
    }
    val st = mins(start) ?: return 0
    var en = mins(end) ?: return 0
    if (en <= st) en += 1440
    var ot = 0
    mins(actualStart)?.let { var a = it; if (a > st + 720) a -= 1440; ot += maxOf(0, st - a) }
    mins(actualEnd)?.let { var a = it; if (a < st - 720) a += 1440; if (a <= st) a += 1440; ot += maxOf(0, a - en) }
    return if (ot >= minMinutes) ot else 0
}

/** 由選擇構造樂觀 DayEntry（保留假期字段，OT/補假本地估算，服務器回傳後校準） */
fun buildOptimisticDay(
    st: AppState, date: LocalDate, prev: DayEntry?,
    shift: Shift? = null, systemCode: String? = null,
    customStart: String = "", customEnd: String = "", customLabel: String = "",
    note: String = prev?.note ?: "", deduction: Double = prev?.deduction ?: 1.0,
    actualStart: String = "", actualEnd: String = "",
    compOverride: Double? = prev?.compOverride, compEarn: Double = prev?.compEarn ?: 0.0
): DayEntry {
    val minOT = st.settings.i("otMinMinutes", 30)
    val base = DayEntry(
        date = date.toString(), shiftId = null, shiftLabel = "", shiftKind = "",
        start = "", end = "", systemCode = "", systemLabel = "",
        deduction = deduction, actualStart = actualStart, actualEnd = actualEnd,
        otMinutes = 0, note = note,
        holidayName = prev?.holidayName ?: "", holidayMandatory = prev?.holidayMandatory ?: false,
        holidayKind = prev?.holidayKind ?: "",
        compEarn = compEarn, compReason = prev?.compReason ?: "",
        compAutoEarn = prev?.compAutoEarn ?: 0.0, compAutoReason = prev?.compAutoReason ?: "",
        compOverride = compOverride, custom = false, customLabel = "",
        customStart = "", customEnd = "", customBreak = 0
    )
    return when {
        customStart.isNotEmpty() && customEnd.isNotEmpty() -> base.copy(
            shiftLabel = customLabel, start = customStart, end = customEnd,
            custom = true, customLabel = customLabel, customStart = customStart, customEnd = customEnd,
            otMinutes = calcOTLocal(customStart, customEnd, actualStart, actualEnd, minOT))
        shift != null -> {
            val leave = shift.kind == "leave"
            base.copy(
                shiftId = shift.id, shiftLabel = shift.label, shiftKind = shift.kind,
                start = shift.start, end = shift.end,
                actualStart = if (leave) "" else actualStart,
                actualEnd = if (leave) "" else actualEnd,
                otMinutes = if (leave) 0 else calcOTLocal(shift.start, shift.end, actualStart, actualEnd, minOT),
                compEarn = if (leave) 0.0 else compEarn)
        }
        else -> base.copy(
            systemCode = systemCode ?: "",
            systemLabel = SYSTEM_TYPES.firstOrNull { it.first == systemCode }?.second ?: (systemCode ?: ""),
            actualStart = "", actualEnd = "",
            compEarn = if (systemCode == "RDO") compEarn else 0.0)
    }
}

/** 批量撤銷快照 JSON（本地構造，形狀同後端 rosterSnapshot） */
fun localSnapshotJson(date: String, e: DayEntry?): JsonObject = JsonObject().apply {
    addProperty("date", date); addProperty("exists", e != null)
    if (e?.shiftId != null) addProperty("shiftId", e.shiftId) else add("shiftId", com.google.gson.JsonNull.INSTANCE)
    addProperty("systemCode", e?.systemCode ?: "")
    add("originalShiftId", com.google.gson.JsonNull.INSTANCE)
    addProperty("deduction", e?.deduction ?: 1.0)
    addProperty("actualStart", e?.actualStart ?: ""); addProperty("actualEnd", e?.actualEnd ?: "")
    addProperty("otMinutes", e?.otMinutes ?: 0); addProperty("note", e?.note ?: "")
    addProperty("originalSystemCode", ""); addProperty("compWeekendClaim", 0)
    addProperty("customLabel", e?.customLabel ?: ""); addProperty("customStart", e?.customStart ?: "")
    addProperty("customEnd", e?.customEnd ?: ""); addProperty("customBreak", e?.customBreak ?: 0)
    if (e?.compOverride != null) addProperty("compOverride", e.compOverride)
    else add("compOverride", com.google.gson.JsonNull.INSTANCE)
}

/** 樂觀套用 + 後台同步：成功以服務器單日數據校準，離線入隊列保留顯示，失敗回滾 */
fun syncDayOptimistic(
    st: AppState, date: LocalDate, optimistic: DayEntry?,
    method: String, path: String, body: JsonObject?,
    toast: (String) -> Unit, onDone: (Boolean) -> Unit = {},
    successMsg: String = ""
) {
    val prevEntry = st.days[date.toString()]
    val snap = st.snapshotDay(date.toString())
    st.applyDay(date.toString(), optimistic)
    st.ioScope.launch {
        try {
            val r = Api.writeResult(method, path, body)
            if (r == null) { onDone(false); return@launch } // 離線已入隊列
            if (r.has("day")) {
                val day = if (r.get("day").isJsonNull) null
                    else runCatching { DayEntry.from(r.o("day")) }.getOrNull()
                st.applyDay(date.toString(), day)
            }
            if (r.has("home") && r.get("home").isJsonObject) st.home = r.o("home")
            st.scheduleWarnings()
            if (successMsg.isNotEmpty()) st.showSnack(successMsg) {
                // 撤銷：恢復改前原值（含清除操作）
                st.applyDay(date.toString(), prevEntry)
                st.ioScope.launch {
                    try {
                        val rb = JsonObject().apply {
                            add("rows", JsonArray().apply {
                                add(localSnapshotJson(date.toString(), prevEntry))
                            })
                        }
                        val rr = Api.call("POST", "/api/roster/restore-days", rb)
                        val dj = rr.a("days").firstOrNull()
                        if (dj != null) st.applyDay(date.toString(),
                            if (dj.isJsonNull) null
                            else runCatching { DayEntry.from(dj.asJsonObject) }.getOrNull())
                        if (rr.has("home") && rr.get("home").isJsonObject) st.home = rr.o("home")
                        st.scheduleWarnings()
                        st.showSnack("✓ 已撤銷")
                    } catch (e: Exception) {
                        toast("撤銷失敗：${e.message ?: "網絡錯誤"}")
                    }
                }
            }
            onDone(true)
        } catch (e: Exception) {
            st.restoreDay(date.toString(), snap)
            toast("保存失敗，已恢復：${e.message ?: "網絡錯誤"}")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(st: AppState, onMonth: (YearMonth) -> Unit, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var menuOpen by remember { mutableStateOf(false) }
    var sheetDate by remember { mutableStateOf<LocalDate?>(null) }
    var pickerOpen by remember { mutableStateOf(false) }
    val today = todayMacau()

    val haptic = LocalHapticFeedback.current
    fun afterWrite(online: Boolean) {
        // 樂觀更新後只做輕量刷新（警告條防抖），不再全量重拉
        if (!online) toast("已離線保存，聯網後自動同步")
        st.scheduleWarnings()
    }
    fun brushTap(date: LocalDate) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        val prev = st.days[date.toString()]
        if (date.toString() !in st.brushUndo) {
            st.brushUndo[date.toString()] = localSnapshotJson(date.toString(), prev)
            st.brushUndoLocal[date.toString()] = prev
        }
        st.brushCount++
        val body = JsonObject().apply {
            add("dates", JsonArray().apply { add(date.toString()) })
            if (st.brushClear) addProperty("clear", true)
            else {
                st.brushShift?.let { addProperty("shiftId", it.id) }
                st.brushSystem?.let { addProperty("systemCode", it) }
            }
        }
        val optimistic = if (st.brushClear) null
            else buildOptimisticDay(st, date, prev, shift = st.brushShift, systemCode = st.brushSystem,
                compOverride = null)
        // batch 接口回傳 days 陣列而非 day，單獨校準
        val snap = st.snapshotDay(date.toString())
        st.applyDay(date.toString(), optimistic)
        st.ioScope.launch {
            try {
                val r = Api.writeResult("POST", "/api/roster/batch", body)
                if (r == null) { afterWrite(false); return@launch }
                val dayJson = r.a("days").firstOrNull()
                if (dayJson != null) st.applyDay(date.toString(),
                    if (dayJson.isJsonNull) null
                    else runCatching { DayEntry.from(dayJson.asJsonObject) }.getOrNull())
                if (r.has("home") && r.get("home").isJsonObject) st.home = r.o("home")
                afterWrite(true)
            } catch (e: Exception) {
                st.restoreDay(date.toString(), snap)
                st.brushCount = maxOf(0, st.brushCount - 1)
                toast("批量失敗，已恢復：${e.message ?: "網絡錯誤"}")
            }
        }
    }
    fun cancelBrush() {
        val rows = st.brushUndo.values.toList()
        val local = st.brushUndoLocal.toMap()
        // 樂觀恢復整批原值，後台同步
        local.forEach { (date, e) -> st.applyDay(date, e) }
        st.brushMode = false; st.brushCount = 0; st.brushUndo.clear(); st.brushUndoLocal.clear()
        if (rows.isEmpty()) { toast("已取消本次批量"); return }
        st.ioScope.launch {
            try {
                val body = JsonObject().apply {
                    add("rows", JsonArray().apply { rows.forEach { add(it) } })
                }
                val r = Api.call("POST", "/api/roster/restore-days", body)
                val daysArr = r.a("days")
                rows.forEachIndexed { i, row ->
                    val dj = if (i < daysArr.size()) daysArr.get(i) else null
                    if (dj != null) st.applyDay(row.s("date"),
                        if (dj.isJsonNull) null
                        else runCatching { DayEntry.from(dj.asJsonObject) }.getOrNull())
                }
                if (r.has("home") && r.get("home").isJsonObject) st.home = r.o("home")
                st.scheduleWarnings()
                toast("已取消本次批量，恢復 ${rows.size} 天原值")
            } catch (e: Exception) {
                toast("恢復失敗：${e.message ?: "網絡錯誤"}"); onReload()
            }
        }
    }

    BackHandler(enabled = st.brushMode) {
        st.brushMode = false; st.brushCount = 0; st.brushUndo.clear(); st.brushUndoLocal.clear()
    }
    PullToRefreshBox(isRefreshing = st.loading, onRefresh = onReload,
        modifier = Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 10.dp)) {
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
                        st.brushMode = !st.brushMode; st.brushCount = 0; st.brushUndo.clear(); st.brushUndoLocal.clear()
                        if (st.brushMode && !st.brushClear && st.brushShift == null && st.brushSystem == null)
                            st.brushShift = st.shifts.firstOrNull { it.kind == "work" }
                    }) { Icon(if (st.brushMode) Icons.Default.Check else Icons.Default.Add, "批量排班", tint = t.text) }
                    IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.Menu, "菜單", tint = t.text) }
                }
                if (st.brushMode) BrushBar(st,
                    onDone = {
                        st.brushMode = false; st.brushUndo.clear(); st.brushUndoLocal.clear()
                        st.scheduleWarnings()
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
                if (st.loading && st.days.isEmpty() && st.me == null) {
                    CalendarSkeleton(st)
                } else {
                    // 左右滑動切月 + 月份滑動過渡
                    var dragX by remember { mutableStateOf(0f) }
                    AnimatedContent(
                        targetState = st.month, label = "month",
                        transitionSpec = {
                            val forward = targetState > initialState
                            (slideInHorizontally(tween(280)) { if (forward) it else -it } + fadeIn(tween(280)))
                                .togetherWith(slideOutHorizontally(tween(280)) { if (forward) -it else it } + fadeOut(tween(200)))
                        },
                        modifier = Modifier.pointerInput(st.month) {
                            detectHorizontalDragGestures(
                                onDragEnd = {
                                    when {
                                        dragX < -90f -> { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onMonth(st.month.plusMonths(1)) }
                                        dragX > 90f -> { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onMonth(st.month.minusMonths(1)) }
                                    }
                                    dragX = 0f
                                },
                                onDragCancel = { dragX = 0f }
                            ) { _, amount -> dragX += amount }
                        }
                    ) { _ ->
                        CalendarGrid(st) { date ->
                            if (st.brushMode) brushTap(date)
                            else { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); sheetDate = date }
                        }
                    }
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
        ModalBottomSheet(onDismissRequest = { menuOpen = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)) {
            MenuSheet(st, close = { menuOpen = false }, toast = toast)
        }
    }
    if (pickerOpen) {
        MonthPicker(st.month, onPick = { onMonth(it); pickerOpen = false }, onDismiss = { pickerOpen = false })
    }
    sheetDate?.let { date ->
        ModalBottomSheet(onDismissRequest = { sheetDate = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)) {
            DaySheet(st, date, close = { sheetDate = null }, afterWrite = { on -> afterWrite(on) }, toast = toast)
        }
    }
}

/** 按可用寬度自動縮字：計入系統字體放大(fontScale)，保證完整顯示不截斷/不省略 */
@Composable
fun FitText(text: String, baseSp: Float, color: Color, fontWeight: FontWeight? = null,
            modifier: Modifier = Modifier, textAlign: TextAlign? = null,
            maxLines: Int = 1, minSp: Float = 6f) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier) {
        var units = 0f
        for (ch in text) units += when {
            ch.isDigit() -> 0.62f
            ch == '-' || ch == '–' -> 0.36f
            ch == '.' || ch == ':' -> 0.26f
            ch == ' ' -> 0.28f
            ch == '+' -> 0.60f
            ch in 'A'..'Z' || ch in 'a'..'z' -> 0.72f
            ch.code > 0x2E7F -> 1.0f
            else -> 0.62f
        }
        val perLine = if (maxLines > 1) units / maxLines else units
        val fit = if (perLine > 0) (maxWidth.value * 0.98f) / (perLine * fontScale) else baseSp
        val fs = minOf(baseSp, fit).coerceAtLeast(minSp)
        // fillMaxWidth 必須：Text 預設 wrap 寬度時 textAlign 不生效，
        // 明天區班次/時間貼左、日曆標籤在膠囊內貼左就是這個原因
        Text(text, color = color, fontSize = fs.sp, fontWeight = fontWeight,
            maxLines = maxLines, overflow = TextOverflow.Clip,
            textAlign = textAlign ?: TextAlign.Start,
            lineHeight = (fs * 1.18f).sp, softWrap = maxLines > 1,
            modifier = Modifier.fillMaxWidth())
    }
}

@Composable
fun TodayCard(st: AppState) {
    val t = LocalTheme.current
    val today = todayMacau()
    // 今日/明日可能不在當前瀏覽月，用緩存
    val todayEntry = st.spotDays[today.toString()] ?: st.days[today.toString()]
        ?: runCatching { cachedDay(today) }.getOrNull()
    val tomorrowEntry = st.spotDays[today.plusDays(1).toString()]
        ?: st.days[today.plusDays(1).toString()]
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
            FitText(daySummary(todayEntry), 26f * st.scale, Color.White, FontWeight.Bold,
                Modifier.fillMaxWidth())
            val extra = buildString {
                todayEntry?.let {
                    if (it.actualStart.isNotEmpty() || it.actualEnd.isNotEmpty())
                        append("實際 ${it.actualStart}–${it.actualEnd}")
                    if (it.otMinutes > 0) append(if (isEmpty()) "OT +${fmtHours(it.otMinutes)}" else " · OT +${fmtHours(it.otMinutes)}")
                    if (it.note.isNotEmpty()) append(if (isEmpty()) it.note else " · ${it.note}")
                }
            }
            if (extra.isNotEmpty()) FitText(extra, 13f * st.scale, Color.White.copy(alpha = 0.9f),
                modifier = Modifier.fillMaxWidth(), maxLines = 2)
        }
        // 明天區三行統一右對齊（標籤/班次/時間同一右邊緣）
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
            Text("明天", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp,
                modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.End)
            // 班次一行、時間一行，避免擠成一行截斷
            FitText(tomorrowEntry?.displayLabel?.ifEmpty { "未排班" } ?: "未排班",
                18f * st.scale, Color.White, FontWeight.SemiBold,
                Modifier.fillMaxWidth(), textAlign = TextAlign.End)
            if (tomorrowEntry?.isWork == true)
                FitText("${tomorrowEntry.effStart}–${tomorrowEntry.effEnd}",
                    14f * st.scale, Color.White.copy(alpha = 0.92f), FontWeight.SemiBold,
                    Modifier.fillMaxWidth(), textAlign = TextAlign.End)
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
        FitText(value, 16f, t.text, FontWeight.Bold, Modifier.fillMaxWidth())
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
            Spacer(Modifier.width(3.dp))
            Text(WEEK[date.dayOfWeek.value % 7], fontSize = 9.sp, color = t.muted.copy(alpha = 0.55f))
        }
        Spacer(Modifier.height(5.dp))
        // 班次標籤淡入+微縮放（樂觀更新即時出現不閃爍）
        AnimatedContent(
            targetState = e?.displayLabel ?: "", label = "pill",
            transitionSpec = {
                (fadeIn(tween(160)) + scaleIn(tween(160), initialScale = 0.85f))
                    .togetherWith(fadeOut(tween(100)))
            }
        ) { label ->
            if (label.isNotEmpty() && e != null) {
                // 統一基準字號，FitText 按實際寬度縮字：小數標籤(8.5-5.5)盡量接近9-18大小
                val fs = 15.5f * st.scale
                Box(
                    Modifier.fillMaxWidth().height((30 * st.scale).dp).clip(RoundedCornerShape(9.dp))
                        .background(if (e.isWork) WORK_GREEN else LEAVE_RED),
                    contentAlignment = Alignment.Center
                ) {
                    FitText(label, fs, Color.White, FontWeight.Bold,
                        Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                }
            } else {
                Spacer(Modifier.height((30 * st.scale).dp))
            }
        }
        // 小字：OT/補假、公假名、備註
        val sub1 = buildString {
            if (e != null && e.otMinutes > 0) append("OT+${fmtHours(e.otMinutes)}")
            if (e != null && e.compEarn > 0) append(if (isEmpty()) "補假+${fmtNum(e.compEarn)}" else " 補+${fmtNum(e.compEarn)}")
        }
        if (sub1.isNotEmpty()) FitText(sub1, 9.5f * st.scale, OT_ORANGE, FontWeight.SemiBold,
            Modifier.fillMaxWidth().padding(top = 2.dp), textAlign = TextAlign.Center)
        val holName = e?.holidayName?.ifEmpty { hol?.s("name") ?: "" } ?: (hol?.s("name") ?: "")
        if (holName.isNotEmpty()) {
            val kind = e?.holidayKind?.ifEmpty { hol?.s("kind") ?: "" } ?: (hol?.s("kind") ?: "")
            val prefix = when (kind) { "MH" -> if (e?.isWork == true) "公假上班 " else "公假 "; "COMPANY" -> "公司假 "; "BANK" -> "銀行假 "; else -> "" }
            FitText(prefix + holName, 9f * st.scale, if (kind == "MH") LEAVE_RED else OT_ORANGE,
                FontWeight.SemiBold, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, maxLines = 2)
        }
        if (e != null && e.note.isNotEmpty()) {
            val nfs = when {
                e.note.length <= 6 -> 9f; e.note.length <= 10 -> 8f; else -> 7f
            } * st.scale
            FitText(e.note, nfs, t.muted, modifier = Modifier.fillMaxWidth(),
                textAlign = TextAlign.Center, maxLines = 2)
        }
    }
}

@Composable
fun CalendarSkeleton(st: AppState) {
    // 首次加載骨架屏（呼吸淡入淡出），避免白屏跳變
    var on by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { while (true) { on = !on; delay(650) } }
    val alpha by animateFloatAsState(if (on) 0.35f else 0.7f, tween(650), label = "skeleton")
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(5) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(7) {
                    Box(Modifier.weight(1f).height((96 * st.scale).dp).alpha(alpha)
                        .clip(RoundedCornerShape(10.dp)).background(LocalTheme.current.border))
                }
            }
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

/** 首次登錄強制改密頁：管理員建號勾選後，改完才進主界面 */
@Composable
fun ChangePasswordScreen(st: AppState, onDone: () -> Unit, onLogout: () -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf("") }
    var newPw by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("更曆", fontSize = 44.sp, fontWeight = FontWeight.Bold, color = t.accent)
        Text("首次登錄，請先更改密碼", color = t.muted, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))
        Text("你好 ${st.me?.s("username") ?: Store.username}，請把初始密碼改成你自己的密碼，改完進入主界面。",
            color = t.muted, fontSize = 13.sp)
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(current, { current = it }, label = { Text("初始密碼") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(newPw, { newPw = it }, label = { Text("新密碼（至少6位）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(confirm, { confirm = it }, label = { Text("再輸入一次新密碼") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
        if (error.isNotEmpty()) {
            Spacer(Modifier.height(10.dp)); Text(error, color = LEAVE_RED, fontSize = 13.sp)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                if (newPw != confirm) { error = "兩次輸入的新密碼不一致"; return@Button }
                busy = true; error = ""
                scope.launch {
                    try {
                        Api.call("POST", "/api/me/change-password", JsonObject().apply {
                            addProperty("currentPassword", current)
                            addProperty("newPassword", newPw)
                        })
                        st.mustChangePassword = false
                        onDone()
                    } catch (e: Exception) { error = e.message ?: "失敗" } finally { busy = false }
                }
            },
            enabled = !busy && current.isNotEmpty() && newPw.length >= 6,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp)
        ) { Text(if (busy) "處理中…" else "更改密碼並進入", fontSize = 16.sp) }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onLogout) { Text("退出登入") }
    }
}
