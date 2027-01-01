package work.macau.shift

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.YearMonth

@Composable
fun TimeField(label: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    OutlinedTextField(
        value = value, onValueChange = { onChange(it) }, label = { Text(label) },
        placeholder = { Text("HH:mm") }, singleLine = true, modifier = modifier
            .clickable {
                val parts = value.split(":")
                TimePickerDialog(ctx, { _, h, m -> onChange("%02d:%02d".format(h, m)) },
                    parts.getOrNull(0)?.toIntOrNull() ?: 9, parts.getOrNull(1)?.toIntOrNull() ?: 0, true).show()
            },
        enabled = false,
        colors = OutlinedTextFieldDefaults.colors(
            disabledTextColor = LocalTheme.current.text,
            disabledBorderColor = LocalTheme.current.border,
            disabledLabelColor = LocalTheme.current.muted,
            disabledPlaceholderColor = LocalTheme.current.muted
        )
    )
}

@Composable
fun DaySheet(st: AppState, date: LocalDate, close: () -> Unit,
             afterWrite: (Boolean) -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    val e = st.days[date.toString()]
    val hol = st.holidays[date.toString()]
    var note by remember(date) { mutableStateOf(e?.note ?: "") }
    var actualStart by remember(date) { mutableStateOf(e?.actualStart ?: "") }
    var actualEnd by remember(date) { mutableStateOf(e?.actualEnd ?: "") }
    var deduction by remember(date) { mutableStateOf(e?.deduction ?: 1.0) }
    var compVal by remember(date) { mutableStateOf(e?.compOverride ?: e?.compEarn ?: 0.0) }
    var compManual by remember(date) { mutableStateOf(e?.compOverride != null) }
    var tempOpen by remember(date) { mutableStateOf(e?.custom == true) }
    var tempStart by remember(date) { mutableStateOf(e?.customStart ?: "") }
    var tempEnd by remember(date) { mutableStateOf(e?.customEnd ?: "") }
    var tempLabel by remember(date) { mutableStateOf(e?.customLabel ?: "") }
    var busy by remember { mutableStateOf(false) }
    var compPickOpen by remember(date) { mutableStateOf(false) }
    var compPickGen by remember(date) { mutableStateOf(0) }

    fun putDay(shiftId: Long?, systemCode: String?, custom: Boolean = false,
               ded: Double = deduction) {
        // 樂觀更新：立即關面板+日曆即時顯示，後台同步，失敗回滾
        val body = JsonObject().apply {
            addProperty("date", date.toString())
            addProperty("deduction", ded)
            addProperty("note", note)
            val isWorkPick = custom || st.shifts.firstOrNull { it.id == shiftId }?.kind == "work"
            if (isWorkPick && actualStart.isNotEmpty()) addProperty("actualStart", actualStart)
            if (isWorkPick && actualEnd.isNotEmpty()) addProperty("actualEnd", actualEnd)
            if (compManual) addProperty("compOverride", compVal)
            else addProperty("compOverrideClear", true)
            when {
                custom -> {
                    addProperty("customStart", tempStart); addProperty("customEnd", tempEnd)
                    addProperty("customLabel", tempLabel.ifEmpty {
                        fun trim(s: String) = s.removePrefix("0").removeSuffix(":00")
                        "${trim(tempStart)}-${trim(tempEnd)}"
                    })
                    addProperty("customBreak", 0)
                }
                shiftId != null -> addProperty("shiftId", shiftId)
                systemCode != null -> addProperty("systemCode", systemCode)
            }
        }
        val shift = st.shifts.firstOrNull { it.id == shiftId }
        val optimistic = buildOptimisticDay(
            st, date, e, shift = shift, systemCode = systemCode,
            customStart = if (custom) tempStart else "", customEnd = if (custom) tempEnd else "",
            customLabel = if (custom) body.s("customLabel") else "",
            note = note, deduction = ded,
            actualStart = actualStart, actualEnd = actualEnd,
            compOverride = if (compManual) compVal else null,
            compEarn = if (compManual) compVal else (e?.compAutoEarn ?: 0.0))
        close()
        syncDayOptimistic(st, date, optimistic, "PUT", "/api/roster/day", body, toast, afterWrite,
            successMsg = if (custom) "✓ 臨時班次已保存" else "✓ 已填入這一天")
    }

    // 選補假：先寫補假日（PUT），再分配來源（POST /api/comp/use）；
    // 分配失敗保留面板可重試（PUT 冪等），離線兩請求按序入隊列
    fun saveCompDay(ded: Double, allocations: List<Pair<Long, Double>>) {
        val body = JsonObject().apply {
            addProperty("date", date.toString())
            addProperty("deduction", ded)
            addProperty("note", note)
            if (compManual) addProperty("compOverride", compVal)
            else addProperty("compOverrideClear", true)
            addProperty("systemCode", "COMP")
        }
        val useBody = compUseBody(date.toString(), allocations)
        val optimistic = buildOptimisticDay(
            st, date, e, systemCode = "COMP", note = note, deduction = ded,
            compOverride = if (compManual) compVal else null, compEarn = 0.0)
        busy = true
        scope.launch {
            var daySaved = false
            try {
                val r = Api.call("PUT", "/api/roster/day", body)
                daySaved = true
                if (r.has("day") && !r.get("day").isJsonNull)
                    runCatching { DayEntry.from(r.o("day")) }.getOrNull()
                        ?.let { st.applyDay(date.toString(), it) }
                if (r.has("home") && r.get("home").isJsonObject) st.home = r.o("home")
                val r2 = Api.call("POST", "/api/comp/use", useBody)
                if (r2.has("balance")) compSyncHome(st, r2.d("balance"))
                st.scheduleWarnings()
                st.showSnack("✓ 補假已保存，來源已分配")
                close()
            } catch (ex: OfflineException) {
                Store.queueAdd("PUT", "/api/roster/day", body.toString())
                Store.queueAdd("POST", "/api/comp/use", useBody.toString())
                st.applyDay(date.toString(), optimistic)
                toast("已離線保存，聯網後自動同步")
                close()
            } catch (ex: Exception) {
                toast(if (daySaved) "補假日已保存，但來源分配失敗：${ex.message ?: "網絡錯誤"}，請重試"
                      else "保存失敗：${ex.message ?: "網絡錯誤"}")
            } finally { busy = false }
        }
    }

    Column(Modifier.padding(horizontal = 18.dp).verticalScroll(rememberScrollState())) {
        Text("${date.year}年${date.monthValue}月${date.dayOfMonth}日 星期${WEEK[date.dayOfWeek.value % 7]}",
            fontSize = 19.sp, fontWeight = FontWeight.Bold, color = t.text)
        val holName = e?.holidayName?.ifEmpty { hol?.s("name") ?: "" } ?: (hol?.s("name") ?: "")
        if (holName.isNotEmpty()) {
            val kind = e?.holidayKind?.ifEmpty { hol?.s("kind") ?: "" } ?: (hol?.s("kind") ?: "")
            Text(holName + when (kind) { "MH" -> "（強制公假）"; "COMPANY" -> "（公司批准假期）"; "BANK" -> "（銀行假）"; else -> "" },
                color = LEAVE_RED, fontSize = 13.sp)
        }
        if (e != null && e.displayLabel.isNotEmpty())
            Text("目前：${e.displayLabel}" + if (e.isWork) " ${e.effStart}–${e.effEnd}" else "" +
                if (e.otMinutes > 0) " · OT +${fmtHours(e.otMinutes)}" else "",
                color = t.muted, fontSize = 13.sp)
        Spacer(Modifier.height(12.dp))
        Text("選擇班次", fontWeight = FontWeight.SemiBold, color = t.text)
        Spacer(Modifier.height(6.dp))
        if (st.shifts.isEmpty()) Text("還沒有班次，去菜單「班次管理」添加", color = t.muted, fontSize = 13.sp)
        LazyVerticalGrid(GridCells.Adaptive(78.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.heightIn(max = 160.dp)) {
            items(st.shifts) { s ->
                Chip(s.label, if (s.kind == "leave") LEAVE_RED else WORK_GREEN, e?.shiftId == s.id) {
                    if (!busy) putDay(s.id, null)
                }
            }
            items(SYSTEM_TYPES) { (code, label) ->
                Chip(label, LEAVE_RED, e?.systemCode == code) {
                    if (!busy) {
                        // 補假先選來源（多選湊天數），不直接保存
                        if (code == "COMP") { compPickGen++; compPickOpen = true }
                        else putDay(null, code)
                    }
                }
            }
        }
        if (compPickOpen) {
            Spacer(Modifier.height(10.dp))
            key(compPickGen) {
                CompSourcePicker(
                    date = date.toString(),
                    initialDeduction = if (e?.systemCode == "COMP") e.deduction else deduction,
                    allowDeductionChange = true, busy = busy, toast = toast,
                    onConfirm = { ded, alloc -> saveCompDay(ded, alloc) },
                    onSkip = { ded -> deduction = ded; putDay(null, "COMP", ded = ded) },
                    onCancel = { compPickOpen = false }
                )
            }
        } else if (e?.systemCode == "COMP") {
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = { compPickGen++; compPickOpen = true },
                enabled = !busy, modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)) {
                Text("補假來源：查看 / 改選來源")
            }
        }
        Spacer(Modifier.height(10.dp))
        // 臨時班次（折疊）
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(t.surface)
            .border(1.dp, t.border, RoundedCornerShape(12.dp))
            .clickable { tempOpen = !tempOpen }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("臨時班次", color = t.text, fontWeight = FontWeight.SemiBold)
                Text("只填這一天，不加入班次管理", color = t.muted, fontSize = 12.sp)
            }
            Text(if (tempOpen) "⌃" else "⌄", color = t.muted, fontSize = 18.sp)
        }
        if (tempOpen) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TimeField("開始", tempStart, { tempStart = it }, Modifier.weight(1f))
                TimeField("結束", tempEnd, { tempEnd = it }, Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(tempLabel, { tempLabel = it }, label = { Text("顯示文字（可空，自動生成）") },
                modifier = Modifier.fillMaxWidth(), singleLine = true)
            Spacer(Modifier.height(8.dp))
            Button(onClick = { if (tempStart.isNotEmpty() && tempEnd.isNotEmpty()) putDay(null, null, custom = true)
                else toast("請填開始和結束時間") },
                enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                Text("保存臨時班次")
            }
        }
        Spacer(Modifier.height(14.dp))
        Text("實際時間（算 OT）", fontWeight = FontWeight.SemiBold, color = t.text)
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TimeField("實際開始", actualStart, { actualStart = it }, Modifier.weight(1f))
            TimeField("實際結束", actualEnd, { actualEnd = it }, Modifier.weight(1f))
        }
        // 請假扣減只在 AL/SL 顯示；補假扣減在上方選來源面板改（與分配同步）
        if (e?.systemCode in listOf("AL", "SL")) {
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("請假扣減", color = t.text, modifier = Modifier.weight(1f))
                listOf(1.0 to "全天 1天", 0.5 to "半天 0.5天").forEach { (v, label) ->
                    FilterChip(selected = deduction == v, onClick = { deduction = v },
                        label = { Text(label) }, modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("補假天數", color = t.text)
                Text(when {
                    compManual -> "已手動調整"
                    e != null && e.compAutoEarn > 0 -> "自動 +${fmtNum(e.compAutoEarn)}（${e.compAutoReason}）"
                    else -> "自動 0（其他情況手動確認）"
                }, color = t.muted, fontSize = 12.sp)
            }
            OutlinedButton(onClick = { compVal = (compVal - 0.5).coerceAtLeast(0.0); compManual = true }) { Text("−") }
            Text(fmtNum(compVal), Modifier.padding(horizontal = 10.dp), fontWeight = FontWeight.Bold, color = t.text)
            OutlinedButton(onClick = { compVal = (compVal + 0.5).coerceAtMost(7.0); compManual = true }) { Text("+") }
        }
        if (compManual) TextButton(onClick = { compManual = false; compVal = e?.compAutoEarn ?: 0.0 }) {
            Text("恢復自動")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(note, { note = it }, label = { Text("備註（例：補12月20日強制假）") },
            modifier = Modifier.fillMaxWidth(), minLines = 1, maxLines = 3)
        Spacer(Modifier.height(14.dp))
        Button(onClick = {
            if (e == null || e.displayLabel.isEmpty()) { toast("先選班次或類型，再保存調整"); return@Button }
            val body = JsonObject().apply {
                addProperty("date", date.toString())
                addProperty("actualStart", actualStart); addProperty("actualEnd", actualEnd)
                addProperty("deduction", deduction); addProperty("note", note)
                if (compManual) addProperty("compOverride", compVal)
                else addProperty("compOverrideClear", true)
            }
            val optimistic = e?.copy(
                actualStart = actualStart, actualEnd = actualEnd,
                deduction = deduction, note = note,
                compOverride = if (compManual) compVal else null,
                compEarn = if (compManual) compVal else e.compAutoEarn,
                otMinutes = if (e.isWork) calcOTLocal(e.effStart, e.effEnd, actualStart, actualEnd,
                    st.settings.i("otMinMinutes", 30)) else 0)
            close()
            syncDayOptimistic(st, date, optimistic, "PATCH", "/api/roster/day/adjust", body, toast, afterWrite,
                successMsg = "✓ 已保存")
        }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp)) {
            Text(if (e?.systemCode in listOf("AL", "SL")) "保存調整（補假 · 實際時間 · 扣減 · 備註）" else "保存調整（補假 · 實際時間 · 備註）")
        }
        if (e != null) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = {
                close()
                syncDayOptimistic(st, date, null, "DELETE", "/api/roster/day?date=$date", null, toast, afterWrite,
                    successMsg = "✓ 已清除這一天")
            }, enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = LEAVE_RED)) {
                Text("清除這一天（含備註）")
            }
        }
        Spacer(Modifier.height(26.dp))
    }
}

@Composable
fun MenuSheet(st: AppState, close: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val ctx = LocalContext.current
    fun exportMonthCsv(st: AppState) {
        val rows = st.days.values.filter { it.date.startsWith(st.month.toString()) }
            .sortedBy { it.date }
        if (rows.isEmpty()) { toast("本月還沒有排班數據"); return }
        fun esc(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
        val csv = buildString {
            appendLine("日期,班次,開始,結束,實際開始,實際結束,OT分鐘,扣減,補假,備註")
            rows.forEach { e ->
                appendLine(listOf(e.date, esc(e.displayLabel), e.effStart, e.effEnd,
                    e.actualStart, e.actualEnd, e.otMinutes.toString(),
                    fmtNum(e.deduction), fmtNum(e.compEarn), esc(e.note)).joinToString(","))
            }
        }
        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(android.content.Intent.EXTRA_SUBJECT, "更曆 ${st.month} 排班")
            putExtra(android.content.Intent.EXTRA_TEXT, csv)
        }
        runCatching { ctx.startActivity(android.content.Intent.createChooser(send, "分享 CSV")) }
            .onFailure { toast("沒有可分享的應用") }
    }
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(horizontal = 18.dp).verticalScroll(rememberScrollState())) {
        Text("更曆 Shift Calendar", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = t.text)
        Text(Store.username, color = t.muted, fontSize = 13.sp)
        Spacer(Modifier.height(14.dp))
        @Composable
        fun group(title: String) {
            Text(title, color = t.muted, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
        }
        @Composable
        fun item(icon: String, label: String, extra: String = "", act: () -> Unit) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(t.surface)
                .clickable { close(); act() }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(icon, fontSize = 17.sp)
                Text(label, color = t.text, modifier = Modifier.weight(1f).padding(start = 12.dp))
                if (extra.isNotEmpty()) Text(extra, color = t.muted, fontSize = 12.sp)
                Text(" ›", color = t.muted)
            }
            Spacer(Modifier.height(6.dp))
        }
        group("排班")
        item("🗂", "班次管理") { st.screen = Screen.SHIFTS }
        group("假期")
        item("🌴", "AL 年假詳情") { st.screen = Screen.LEAVE_AL }
        item("🤒", "SL 病假詳情") { st.screen = Screen.LEAVE_SL }
        item("🎁", "補假賬本") { st.screen = Screen.COMP }
        group("數據")
        item("📈", "月度統計") { st.screen = Screen.STATS }
        item("🔍", "搜索排班/備註") { st.screen = Screen.SEARCH }
        item("⏱", "OT 明細") { st.screen = Screen.OT }
        item("📊", "月度總結") { st.screen = Screen.SUMMARY }
        if (st.settings.b("casinoEnabled") && st.settings.b("casinoPredictEnabled"))
            item("🎰", "班次預測") { st.screen = Screen.PREDICT }
        item("📤", "導出本月 CSV 分享") { exportMonthCsv(st) }
        item("💾", "備份與還原") { st.screen = Screen.BACKUP }
        group("導入")
        item("📷", "截圖導入班表") { st.screen = Screen.IMPORT }
        item("🗓", "假期表導入") { st.screen = Screen.HOLIDAY_IMPORT }
        group("系統")
        item("🎨", "主題", st.theme.name) { st.screen = Screen.THEMES }
        item("⚙️", "設置") { st.screen = Screen.SETTINGS }
        if (st.me?.b("isAdmin") == true) {
            val mode = st.me?.s("registrationMode") ?: ""
            item("👑", "管理員後台", when (mode) {
                "invite" -> "邀請碼註冊"; "open" -> "開放註冊"; else -> "註冊關閉" }) {
                st.screen = Screen.ADMIN
            }
        }
        item("🚪", "登出") {
            Store.token = ""; st.loggedIn = false
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
fun SubScreen(st: AppState, onBack: () -> Unit, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val title = when (st.screen) {
        Screen.SHIFTS -> "班次管理"; Screen.LEAVE_AL -> "AL 年假詳情"; Screen.LEAVE_SL -> "SL 病假詳情"
        Screen.COMP -> "補假賬本"; Screen.OT -> "OT 明細"; Screen.SUMMARY -> "月度總結"
        Screen.PREDICT -> "班次預測"; Screen.SETTINGS -> "設置"; Screen.HOME -> ""
        Screen.STATS -> "月度統計"; Screen.SEARCH -> "搜索排班/備註"
        Screen.THEMES -> "主題"; Screen.IMPORT -> "截圖導入班表"; Screen.HOLIDAY_IMPORT -> "假期表導入"; Screen.BACKUP -> "備份與還原"; Screen.ADMIN -> "管理員後台"
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ 返回日曆", fontSize = 16.sp) }
            Text(title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = t.text)
        }
        when (st.screen) {
            Screen.SHIFTS -> ShiftsScreen(st, onReload, toast)
            Screen.LEAVE_AL -> LeaveScreen("AL")
            Screen.LEAVE_SL -> LeaveScreen("SL")
            Screen.COMP -> CompScreen(st, toast)
            Screen.OT -> OTScreen()
            Screen.SUMMARY -> SummaryScreen(st, toast)
            Screen.PREDICT -> PredictScreen()
            Screen.SETTINGS -> SettingsScreen(st, onReload, toast)
            Screen.STATS -> StatsScreen(st)
            Screen.SEARCH -> SearchScreen(st)
            Screen.THEMES -> ThemesScreen(st, onReload, toast)
            Screen.IMPORT -> ImportScreen(st, onReload, onBack, toast)
            Screen.HOLIDAY_IMPORT -> HolidayImportScreen(st, onReload, onBack, toast)
            Screen.BACKUP -> BackupScreen(st, onReload, toast)
            Screen.ADMIN -> AdminScreen(st, toast)
            Screen.HOME -> {}
        }
    }
}

@Composable
fun CardBox(content: @Composable ColumnScope.() -> Unit) {
    val t = LocalTheme.current
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(t.surface)
        .border(1.dp, t.border, RoundedCornerShape(14.dp)).padding(14.dp), content = content)
}

@Composable
fun ShiftsScreen(st: AppState, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Shift?>(null) }
    var showForm by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var start by remember { mutableStateOf("09:00") }
    var end by remember { mutableStateOf("18:00") }
    var breakMin by remember { mutableStateOf("60") }
    var workMode by remember { mutableStateOf(st.settings.s("workMode", "9")) }
    var workHours by remember { mutableStateOf(fmtNum(st.settings.d("workHours", 9.0))) }

    fun autoEnd(s: String) {
        val h = workHours.toDoubleOrNull() ?: 9.0
        val parts = s.split(":"); if (parts.size != 2) return
        val total = (parts[0].toIntOrNull() ?: 0) * 60 + (parts[1].toIntOrNull() ?: 0) + (h * 60).toInt()
        end = "%02d:%02d".format((total / 60) % 24, total % 60)
        if (label.isEmpty() || label.matches(Regex("[0-9:]+-[0-9:]+"))) {
            fun trim(x: String) = x.removePrefix("0").removeSuffix(":00")
            label = "${trim(s)}-${trim(end)}"
        }
    }
    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            CardBox {
                Text("工作制", fontWeight = FontWeight.SemiBold, color = t.text)
                Text("選開始時間自動算結束（開始 + 工作小時）", color = t.muted, fontSize = 12.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("8" to "8小時", "9" to "9小時", "custom" to "自訂").forEach { (v, l) ->
                        FilterChip(selected = workMode == v, onClick = {
                            workMode = v; if (v != "custom") workHours = v
                            scope.launch {
                                Api.write("PATCH", "/api/me/settings", JsonObject().apply {
                                    addProperty("workMode", v)
                                    addProperty("workHours", workHours.toDoubleOrNull() ?: 9.0)
                                }); onReload()
                            }
                        }, label = { Text(l) })
                    }
                    if (workMode == "custom") OutlinedTextField(workHours, { workHours = it },
                        label = { Text("小時") }, modifier = Modifier.width(90.dp), singleLine = true)
                }
            }
        }
        items(st.shifts) { s ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.clip(RoundedCornerShape(99.dp))
                        .background(if (s.kind == "leave") LEAVE_RED else WORK_GREEN)
                        .padding(horizontal = 14.dp, vertical = 7.dp)) {
                        Text(s.label, color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(s.name.ifEmpty { s.label }, color = t.text)
                        Text(if (s.kind == "leave") "自定義放假類型" else "${s.start}–${s.end} · 休息 ${s.breakMin} 分鐘",
                            color = t.muted, fontSize = 12.sp)
                    }
                    TextButton(onClick = {
                        editing = s; label = s.label; name = s.name; start = s.start; end = s.end
                        breakMin = s.breakMin.toString(); showForm = true
                    }) { Text("編輯") }
                    TextButton(onClick = {
                        scope.launch {
                            val on = Api.write("DELETE", "/api/shifts/${s.id}")
                            if (!on) toast("已離線保存，聯網後同步"); onReload()
                        }
                    }) { Text("刪除", color = LEAVE_RED) }
                }
            }
        }
        item {
            if (!showForm) {
                Button(onClick = {
                    editing = null; label = ""; name = ""; start = "09:00"; autoEnd("09:00"); showForm = true
                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text("+ 新建班次") }
            } else CardBox {
                Text(if (editing == null) "新建班次" else "編輯班次", fontWeight = FontWeight.SemiBold, color = t.text)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TimeField("上班時間", start, { start = it; autoEnd(it) }, Modifier.weight(1f))
                    TimeField("下班時間", end, { end = it }, Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(label, { label = it }, label = { Text("日曆顯示文字") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, label = { Text("班次名稱") },
                        modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(breakMin, { breakMin = it }, label = { Text("休息分鐘") },
                        modifier = Modifier.width(110.dp), singleLine = true)
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        scope.launch {
                            val body = JsonObject().apply {
                                addProperty("label", label); addProperty("name", name)
                                addProperty("startTime", start); addProperty("endTime", end)
                                addProperty("breakMinutes", breakMin.toIntOrNull() ?: 0)
                                addProperty("color", "#10b981"); addProperty("kind", editing?.kind ?: "work")
                            }
                            val on = if (editing == null) Api.write("POST", "/api/shifts", body)
                            else Api.write("PUT", "/api/shifts/${editing!!.id}", body)
                            if (!on) toast("已離線保存，聯網後同步")
                            showForm = false; onReload()
                        }
                    }, modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) { Text("保存班次") }
                    OutlinedButton(onClick = { showForm = false }, shape = RoundedCornerShape(12.dp)) { Text("取消") }
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
fun LeaveScreen(type: String) {
    val t = LocalTheme.current
    var data by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(type) {
        runCatching { data = Api.getCached("/api/leave/$type?year=${todayMacau().year}").first }
            .onFailure { error = it.message ?: "載入失敗" }
    }
    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            CardBox {
                if (error.isNotEmpty()) Text(error, color = LEAVE_RED)
                else if (data == null) Text("載入中…", color = t.muted)
                else {
                    Text("${todayMacau().year}年 · 額度 ${fmtNum(data!!.d("quota"))} 天", color = t.muted, fontSize = 13.sp)
                    Text("已用 ${fmtNum(data!!.d("used"))} 天 · 剩餘 ${fmtNum(data!!.d("remaining"))} 天" +
                        if (data!!.d("planned") > 0) " · 已計劃 ${fmtNum(data!!.d("planned"))} 天（計劃後剩 ${fmtNum(data!!.d("remainingAfterPlanned"))}）" else "",
                        fontSize = 18.sp, fontWeight = FontWeight.Bold, color = t.text)
                }
            }
        }
        val used = data?.a("usedItems")?.map { it.asJsonObject } ?: emptyList()
        val planned = data?.a("plannedItems")?.map { it.asJsonObject } ?: emptyList()
        if (used.isNotEmpty()) item { Text("已用日期", fontWeight = FontWeight.SemiBold, color = t.text) }
        items(used) { LeaveRow(it, type) }
        if (planned.isNotEmpty()) item { Text("已計劃（未來）", fontWeight = FontWeight.SemiBold, color = t.text) }
        items(planned) { LeaveRow(it, type) }
        item { Spacer(Modifier.height(20.dp)) }
    }
}

@Composable
fun LeaveRow(j: JsonObject, type: String) {
    val t = LocalTheme.current
    CardBox {
        Row {
            Column(Modifier.weight(1f)) {
                Text("${j.s("date")} ${j.s("weekday")}", color = t.text, fontWeight = FontWeight.SemiBold)
                if (j.s("originalShift").isNotEmpty())
                    Text("原排班 ${j.s("originalShift")}", color = t.muted, fontSize = 12.sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("扣 ${fmtNum(j.d("deduction"))} 天", color = t.text)
                Text("累計 ${fmtNum(j.d("cumulative"))}" +
                    if (type == "SL" && j.i("paidIndex") > 0) " · 第${j.i("paidIndex")}天帶薪" else "",
                    color = t.muted, fontSize = 12.sp)
            }
        }
    }
}

@Composable
fun OTScreen() {
    val t = LocalTheme.current
    var month by remember { mutableStateOf(YearMonth.from(todayMacau())) }
    var data by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(month) {
        runCatching { data = Api.getCached("/api/ot?month=$month").first }
    }
    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { month = month.minusMonths(1) }) { Text("‹", fontSize = 24.sp, color = t.text) }
                Text("${month.year}年${month.monthValue}月", fontWeight = FontWeight.Bold, color = t.text,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = { month = month.plusMonths(1) }) { Text("›", fontSize = 24.sp, color = t.text) }
            }
            CardBox {
                if (data == null) Text("載入中…", color = t.muted)
                else {
                    Text("本月 OT ${fmtHours(data!!.i("totalMinutes"))}（${data!!.i("totalMinutes")} 分鐘）· ${data!!.i("otDays")} 天",
                        fontSize = 17.sp, fontWeight = FontWeight.Bold, color = t.text)
                    Text("全年累計 ${fmtHours(data!!.i("yearTotalMinutes"))} · 日均 ${data!!.i("avgMinutesPerDay")} 分鐘 · 不足 ${data!!.i("minMinutes")} 分鐘不計",
                        color = t.muted, fontSize = 12.sp)
                }
            }
        }
        val rows = data?.a("rows")?.map { it.asJsonObject } ?: emptyList()
        if (data != null && rows.isEmpty()) item {
            Text("本月沒有 OT 記錄。在日曆點日期填實際開始/結束時間後這裡會顯示。", color = t.muted)
        }
        items(rows) { j ->
            CardBox {
                Row {
                    Column(Modifier.weight(1f)) {
                        Text("${j.s("date")} ${j.s("weekday")} · ${j.s("label")}", color = t.text,
                            fontWeight = FontWeight.SemiBold)
                        Text("排班 ${j.s("shiftStart")}–${j.s("shiftEnd")} · 實際 ${j.s("actualStart")}–${j.s("actualEnd")}",
                            color = t.muted, fontSize = 12.sp)
                        Text("提前 ${j.i("earlyMinutes")} 分 · 超時 ${j.i("lateMinutes")} 分" +
                            if (j.b("belowMin")) " · 原始 ${j.i("rawMinutes")} 分鐘，不足門檻不計" else "",
                            color = t.muted, fontSize = 12.sp)
                    }
                    Text(fmtHours(j.i("otMinutes")), color = OT_ORANGE, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }
}

@Composable
fun SummaryScreen(st: AppState, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var view by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(Unit) {
        runCatching { list = Api.getCached("/api/summaries").first.a("summaries").map { it.asJsonObject } }
    }
    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Button(onClick = {
                scope.launch {
                    runCatching {
                        view = Api.call("POST", "/api/summaries/preview",
                            JsonObject().apply { addProperty("month", st.month.toString()) })
                    }.onFailure { toast(it.message ?: "失敗") }
                }
            }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                Text("預覽 ${st.month.year}年${st.month.monthValue}月總結")
            }
        }
        view?.let { v ->
            item {
                CardBox {
                    Text(v.s("subject"), fontWeight = FontWeight.Bold, color = t.text)
                    Spacer(Modifier.height(8.dp))
                    Text(v.s("body"), color = t.text, fontSize = 13.sp)
                }
            }
        }
        if (list.isNotEmpty()) item { Text("已生成存檔", fontWeight = FontWeight.SemiBold, color = t.text) }
        items(list) { j ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(j.s("month"), color = t.text, fontWeight = FontWeight.SemiBold)
                        Text(j.s("subject"), color = t.muted, fontSize = 12.sp)
                        val status = j.s("status")
                        if (status.isNotEmpty()) Text("狀態：$status ${j.s("sentAt")}", color = t.muted, fontSize = 12.sp)
                    }
                    TextButton(onClick = {
                        scope.launch {
                            runCatching { view = Api.call("GET", "/api/summaries/${j.s("month")}") }
                                .onFailure { toast(it.message ?: "失敗") }
                        }
                    }) { Text("查看") }
                }
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }
}

@Composable
fun PredictScreen() {
    val t = LocalTheme.current
    var data by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        runCatching { data = Api.call("GET", "/api/casino/predict") }
            .onFailure { error = it.message ?: "載入失敗" }
    }
    Column(Modifier.padding(horizontal = 14.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (error.isNotEmpty()) CardBox { Text(error, color = LEAVE_RED) }
        else if (data == null) CardBox { Text("載入中…", color = t.muted) }
        else {
            val d = data!!
            val cur = d.o("current")
            CardBox {
                Text(d.s("disclaimer"), color = t.muted, fontSize = 12.sp)
                if (cur.size() == 0) Text("暫無上班記錄，無法預測", color = t.text)
                else {
                    Text("當前 ${cur.s("class")} 更", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = t.accent)
                    Text("本段 ${cur.s("startDate")} 開始 · 已持續 ${cur.i("elapsedDays")} 天（${cur.d("elapsedWeeks")} 週）· 已上班 ${cur.i("workDays")} 天",
                        color = t.text, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { cur.d("progress").toFloat().coerceIn(0f, 1f) },
                        color = t.accent, trackColor = t.border,
                        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)))
                    Spacer(Modifier.height(8.dp))
                    if (cur.b("overTarget")) Text("已超過目標 ${cur.d("targetWeeks")} 週，隨時可能轉更",
                        color = OT_ORANGE, fontWeight = FontWeight.SemiBold)
                    else Text("還需約 ${cur.i("remainingDays")} 天（${cur.d("remainingWeeks")} 週）",
                        color = t.text)
                    Text("預計轉更：${cur.s("transitionDate")}" +
                        if (cur.b("transitionExact")) "（已排班表確切日期）" else "（估算 ${cur.s("estFrom")} 至 ${cur.s("estTo")}）",
                        color = t.text, fontWeight = FontWeight.SemiBold)
                    Text("下一個：${cur.s("nextClass")} 更（${cur.s("nextStartTimes")} 開始）", color = t.muted)
                }
            }
            CardBox {
                Text("本輪換週期", fontWeight = FontWeight.SemiBold, color = t.text)
                Spacer(Modifier.height(8.dp))
                d.a("cycle").map { it.asJsonObject }.forEach { c ->
                    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(
                            when (c.s("status")) {
                                "current" -> t.accent; "done" -> WORK_GREEN; else -> t.border
                            }), contentAlignment = Alignment.Center) {
                            Text(c.s("class"), color = Color.White, fontWeight = FontWeight.Bold)
                        }
                        Text("${c.s("startTimes")} · 目標 ${fmtNum(c.d("targetPercent"))}% / ${fmtNum(c.d("targetWeeks"))}週",
                            color = t.text, fontSize = 13.sp, modifier = Modifier.padding(start = 10.dp))
                        Spacer(Modifier.weight(1f))
                        Text(when (c.s("status")) { "current" -> "進行中"; "done" -> "已完成"; else -> "未到" },
                            color = t.muted, fontSize = 12.sp)
                    }
                }
            }
            val tips = d.a("tips").map { it.asString }
            if (tips.isNotEmpty()) CardBox {
                Text("提示", fontWeight = FontWeight.SemiBold, color = t.text)
                tips.forEach { Text("· $it", color = t.text, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
            }
            val segs = d.a("segments").map { it.asJsonObject }.reversed()
            if (segs.isNotEmpty()) CardBox {
                Text("歷史更段", fontWeight = FontWeight.SemiBold, color = t.text)
                segs.forEach { s ->
                    Text("${s.s("class")} 更 ${s.s("startDate")} 至 ${s.s("endDate")} · 上班 ${s.i("workDays")} 天" +
                        if (s.b("future")) "（已排班）" else "",
                        color = t.text, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
fun SettingsScreen(st: AppState, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var casinoOn by remember { mutableStateOf(st.settings.b("casinoEnabled")) }
    var predictOn by remember { mutableStateOf(st.settings.b("casinoPredictEnabled")) }
    var alQuota by remember { mutableStateOf(fmtNum(st.settings.d("alQuota", 12.0))) }

    fun patch(body: JsonObject, msg: String) {
        scope.launch {
            val on = Api.write("PATCH", "/api/me/settings", body)
            toast(if (on) "✓ $msg" else "已離線保存，聯網後同步"); onReload()
        }
    }
    Column(Modifier.padding(horizontal = 14.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        CardBox {
            Text("顯示大小", fontWeight = FontWeight.SemiBold, color = t.text)
            Text("主題在菜單「🎨 主題」獨立頁選擇（共 ${THEMES.size} 套）",
                color = t.muted, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                listOf("small" to "小", "standard" to "標準", "large" to "大").forEach { (v, l) ->
                    FilterChip(selected = st.displaySize == v, onClick = {
                        st.displaySize = v; Store.displaySize = v
                        patch(JsonObject().apply { addProperty("displaySize", v) }, "顯示大小已保存")
                    }, label = { Text(l) })
                }
            }
        }
        CardBox {
            Text("🎰 SCL 賭桌部", fontWeight = FontWeight.SemiBold, color = t.text)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("在 SCL 賭桌部工作", color = t.text, modifier = Modifier.weight(1f))
                Switch(checked = casinoOn, onCheckedChange = {
                    casinoOn = it
                    patch(JsonObject().apply { addProperty("casinoEnabled", it) }, "已保存")
                })
            }
            if (casinoOn) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("開啟班次預測", color = t.text, modifier = Modifier.weight(1f))
                    Switch(checked = predictOn, onCheckedChange = {
                        predictOn = it
                        patch(JsonObject().apply { addProperty("casinoPredictEnabled", it) }, "已保存")
                    })
                }
                Text("補假規則：強制假+RDO重疊+1、強制假上班+2、公司4日上班+1、公司4日+RDO重疊不補",
                    color = t.muted, fontSize = 12.sp)
            }
        }
        CardBox {
            Text("⏰ 本地提醒（此手機）", fontWeight = FontWeight.SemiBold, color = t.text)
            var shiftOn by remember { mutableStateOf(Store.notifyShift) }
            var leadList by remember { mutableStateOf(Store.notifyLeadHoursList) }
            var clockOn by remember { mutableStateOf(Store.notifyClock) }
            var inAdv by remember { mutableStateOf(Store.clockInAdvance.toString()) }
            var outMode by remember { mutableStateOf(Store.clockOutMode) }
            var outMins by remember { mutableStateOf(Store.clockOutMinutes.toString()) }
            var statusTick by remember { mutableStateOf(0) }
            fun openSettings(intent: Intent, failMsg: String) {
                runCatching { ctx.startActivity(intent) }
                    .onFailure {
                        runCatching {
                            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + ctx.packageName)))
                        }.onFailure { toast(failMsg) }
                    }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("班次提醒", color = t.text, modifier = Modifier.weight(1f))
                Switch(checked = shiftOn, onCheckedChange = {
                    shiftOn = it; Store.notifyShift = it; Notify.reschedule(ctx); toast("✓ 已保存")
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("提前（小時，可多個）", color = t.text)
                    Text("逗號分隔，如 24,1 = 提前24小時、1小時各一次（0–168）",
                        color = t.muted, fontSize = 12.sp)
                }
                OutlinedTextField(leadList, { leadList = it }, modifier = Modifier.width(110.dp), singleLine = true)
                TextButton(onClick = {
                    val parts = leadList.split(Regex("[,，\\s]+")).filter { it.isNotBlank() }
                    val nums = parts.map { it.toIntOrNull() }
                    if (parts.isEmpty() || nums.any { n -> n?.let { it !in 0..168 } ?: true }) {
                        toast("提前小時須為 0–168 的數字，多個用逗號分隔，如 24,1")
                    } else {
                        val clean = nums.filterNotNull().distinct().take(8)
                        leadList = clean.joinToString(",")
                        Store.notifyLeadHoursList = leadList
                        Store.notifyLeadHours = clean.first()
                        Notify.reschedule(ctx); toast("✓ 已保存")
                    }
                }) { Text("保存") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("打卡提醒", color = t.text, modifier = Modifier.weight(1f))
                Switch(checked = clockOn, onCheckedChange = {
                    clockOn = it; Store.notifyClock = it; Notify.reschedule(ctx); toast("✓ 已保存")
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("上班前（分鐘）", color = t.text, modifier = Modifier.weight(1f))
                OutlinedTextField(inAdv, { inAdv = it }, modifier = Modifier.width(90.dp), singleLine = true)
                TextButton(onClick = {
                    Store.clockInAdvance = inAdv.toIntOrNull()?.coerceIn(0, 720) ?: 10
                    inAdv = Store.clockInAdvance.toString()
                    Notify.reschedule(ctx); toast("✓ 已保存")
                }) { Text("保存") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("下班提醒", color = t.text, modifier = Modifier.weight(1f))
                listOf("before" to "下班前", "after" to "下班後").forEach { (v, l) ->
                    FilterChip(selected = outMode == v, onClick = {
                        outMode = v; Store.clockOutMode = v
                        Notify.reschedule(ctx); toast("✓ 已保存")
                    }, label = { Text(l) }, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (outMode == "before") "下班前（分鐘）" else "下班後（分鐘）",
                    color = t.text, modifier = Modifier.weight(1f))
                OutlinedTextField(outMins, { outMins = it }, modifier = Modifier.width(90.dp), singleLine = true)
                TextButton(onClick = {
                    Store.clockOutMinutes = outMins.toIntOrNull()?.coerceIn(0, 720) ?: 1
                    Store.clockOutAfter = Store.clockOutMinutes
                    outMins = Store.clockOutMinutes.toString()
                    Notify.reschedule(ctx); toast("✓ 已保存")
                }) { Text("保存") }
            }
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = {
                Notify.test(ctx); toast("已發送測試通知，請查看通知欄")
            }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                Text("🔔 發送測試通知")
            }
            Spacer(Modifier.height(8.dp))
            // 權限狀態（statusTick 變化時重讀；從系統設置返回後點「刷新狀態」）
            val tick = statusTick
            val notifGranted = runCatching {
                val permOk = Build.VERSION.SDK_INT < 33 ||
                    ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                val nm = ctx.getSystemService(NotificationManager::class.java)
                permOk && (nm?.areNotificationsEnabled() ?: false)
            }.getOrDefault(false)
            val exactOk = runCatching {
                Build.VERSION.SDK_INT < 31 ||
                    (ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() ?: false)
            }.getOrDefault(false)
            val batteryOk = runCatching {
                ctx.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
            }.getOrDefault(false)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("通知權限：${if (notifGranted) "已允許 ✓" else "未允許 ✗"}",
                    color = if (notifGranted) WORK_GREEN else LEAVE_RED,
                    fontSize = 13.sp, modifier = Modifier.weight(1f))
                if (!notifGranted) TextButton(onClick = {
                    openSettings(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName), "打不開通知設置")
                }) { Text("去開啟") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("精確鬧鐘：${if (exactOk) "已允許 ✓" else "未允許（提醒可能延遲）"}",
                    color = if (exactOk) WORK_GREEN else OT_ORANGE,
                    fontSize = 13.sp, modifier = Modifier.weight(1f))
                if (!exactOk && Build.VERSION.SDK_INT >= 31) TextButton(onClick = {
                    openSettings(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:" + ctx.packageName)), "打不開精確鬧鐘設置")
                }) { Text("去開啟") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("電池白名單：${if (batteryOk) "已加入 ✓" else "未加入（可能被系統殺掉）"}",
                    color = if (batteryOk) WORK_GREEN else OT_ORANGE,
                    fontSize = 13.sp, modifier = Modifier.weight(1f))
                if (!batteryOk) TextButton(onClick = {
                    openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                        "打不開電池設置")
                }) { Text("去設置") }
            }
            TextButton(onClick = { statusTick = tick + 1 }) { Text("↻ 刷新狀態") }
            Text("部分手機（小米/OPPO 等）還需在系統設置把更曆設為自啟動/允許後台運行，提醒才準時。",
                color = t.muted, fontSize = 12.sp)
        }
        CardBox {
            Text("AL 年假額度（10–12 天）", fontWeight = FontWeight.SemiBold, color = t.text)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                OutlinedTextField(alQuota, { alQuota = it }, modifier = Modifier.width(110.dp), singleLine = true)
                Spacer(Modifier.width(8.dp))
                Button(onClick = {
                    val v = alQuota.toDoubleOrNull()
                    if (v == null || v < 10 || v > 12) toast("額度需在 10–12 之間")
                    else patch(JsonObject().apply { addProperty("alQuota", v) }, "AL額度已保存")
                }, shape = RoundedCornerShape(12.dp)) { Text("保存") }
            }
        }
        CardBox {
            Text("賬號", fontWeight = FontWeight.SemiBold, color = t.text)
            Text("${Store.username} · ${Store.server}", color = t.muted, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = { Store.token = ""; st.loggedIn = false },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = LEAVE_RED)) { Text("登出") }
        }
        Spacer(Modifier.height(24.dp))
    }
}


// ---------- 月度統計：近6個月上班/RDO/OT 條形圖（真實數據） ----------
@Composable
fun StatsScreen(st: AppState) {
    val t = LocalTheme.current
    var rows by remember { mutableStateOf<List<Triple<YearMonth, IntArray, Int>>>(emptyList()) }
    var err by remember { mutableStateOf("") }
    LaunchedEffect(st.month) {
        err = ""
        rows = runCatching {
            (5 downTo 0).map { back ->
                val m = st.month.minusMonths(back.toLong())
                val days = Api.getCached("/api/roster?month=$m").first.a("days").objects()
                    .mapNotNull { runCatching { DayEntry.from(it) }.getOrNull() }
                val work = days.count { it.isWork }
                val rdo = days.count { it.systemCode == "RDO" }
                val leave = days.count { it.isLeave && it.systemCode != "RDO" }
                Triple(m, intArrayOf(work, rdo, leave), days.sumOf { it.otMinutes })
            }
        }.getOrElse { err = it.message ?: "載入失敗"; emptyList() }
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("近 6 個月（截至 ${st.month.year}年${st.month.monthValue}月）",
                color = t.muted, fontSize = 13.sp)
            if (err.isNotEmpty()) Text(err, color = LEAVE_RED, fontSize = 13.sp)
            if (rows.isEmpty() && err.isEmpty()) Text("載入中…", color = t.muted)
        }
        items(rows) { (m, c, ot) ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${m.year}/${m.monthValue}", fontWeight = FontWeight.Bold, color = t.text,
                        modifier = Modifier.width(72.dp))
                    Text("OT ${fmtHours(ot)}", color = OT_ORANGE, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(8.dp))
                listOf("上班" to (c[0] to WORK_GREEN), "RDO" to (c[1] to LEAVE_RED),
                    "其他假期" to (c[2] to t.accent)).forEach { (label, vc) ->
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 2.dp)) {
                        Text(label, color = t.muted, fontSize = 12.sp, modifier = Modifier.width(64.dp))
                        Box(Modifier.weight(1f).height(12.dp).clip(RoundedCornerShape(6.dp))
                            .background(t.border)) {
                            Box(Modifier.fillMaxWidth((vc.first / 31f).coerceIn(0f, 1f))
                                .height(12.dp).clip(RoundedCornerShape(6.dp)).background(vc.second))
                        }
                        Text(" ${vc.first}天", color = t.text, fontSize = 12.sp)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

// ---------- 搜索：近12個月班次標籤/備註/假期名 ----------
@Composable
fun SearchScreen(st: AppState) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<DayEntry>>(emptyList()) }
    var status by remember { mutableStateOf("輸入關鍵字，搜索近 12 個月的班次、備註") }
    fun search() {
        val q = query.trim()
        if (q.isEmpty()) return
        status = "搜索中…"; results = emptyList()
        scope.launch {
            runCatching {
                val all = mutableListOf<DayEntry>()
                for (back in 11 downTo 0) {
                    val m = YearMonth.from(todayMacau()).minusMonths(back.toLong())
                    all += Api.getCached("/api/roster?month=$m").first.a("days").objects()
                        .mapNotNull { runCatching { DayEntry.from(it) }.getOrNull() }
                }
                results = all.filter {
                    it.displayLabel.contains(q, true) || it.note.contains(q, true) ||
                        it.holidayName.contains(q, true) || it.date.contains(q)
                }.sortedByDescending { it.date }
                status = "找到 ${results.size} 天"
            }.onFailure { status = it.message ?: "搜索失敗" }
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it }, label = { Text("關鍵字（如 9-18、補假、備註詞）") },
                singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(onClick = { search() }, shape = RoundedCornerShape(12.dp)) { Text("搜索") }
        }
        Text(status, color = t.muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(results) { e ->
                CardBox {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(e.date, fontWeight = FontWeight.Bold, color = t.text)
                        Spacer(Modifier.width(10.dp))
                        if (e.displayLabel.isNotEmpty())
                            Chip(e.displayLabel, if (e.isWork) WORK_GREEN else LEAVE_RED, false) {}
                        if (e.otMinutes > 0) Text("  OT +${fmtHours(e.otMinutes)}",
                            color = OT_ORANGE, fontSize = 13.sp)
                    }
                    if (e.note.isNotEmpty()) Text(e.note, color = t.muted, fontSize = 13.sp)
                    if (e.holidayName.isNotEmpty())
                        Text(e.holidayName, color = LEAVE_RED, fontSize = 13.sp)
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}


// ---------- 主題獨立頁（18 套，與網站一致） ----------
@Composable
fun ThemesScreen(st: AppState, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    Column(Modifier.padding(horizontal = 14.dp)) {
        Text("共 ${THEMES.size} 套，點選即時生效並保存到賬號；上班綠、放假紅不隨主題變。",
            color = t.muted, fontSize = 13.sp)
        Spacer(Modifier.height(10.dp))
        LazyVerticalGrid(GridCells.Adaptive(104.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
            items(THEMES) { th ->
                val sel = st.theme.id == th.id
                Column(
                    Modifier.clip(RoundedCornerShape(14.dp)).background(th.bg)
                        .border(if (sel) 2.5.dp else 1.dp,
                            if (sel) th.accent else th.border, RoundedCornerShape(14.dp))
                        .clickable {
                            st.theme = th; Store.themeId = th.id
                            scope.launch {
                                val on = Api.write("PATCH", "/api/me/settings",
                                    JsonObject().apply { addProperty("theme", th.id) })
                                toast(if (on) "✓ 主題已保存：${th.name}" else "已離線保存，聯網後同步")
                                onReload()
                            }
                        }.padding(12.dp)
                ) {
                    Box(
                        Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(10.dp))
                            .background(androidx.compose.ui.graphics.Brush.horizontalGradient(
                                listOf(th.cardA, th.cardB)))
                    )
                    Spacer(Modifier.height(8.dp))
                    Row {
                        Box(Modifier.size(16.dp).clip(RoundedCornerShape(99.dp)).background(WORK_GREEN))
                        Spacer(Modifier.width(4.dp))
                        Box(Modifier.size(16.dp).clip(RoundedCornerShape(99.dp)).background(LEAVE_RED))
                        Spacer(Modifier.width(4.dp))
                        Box(Modifier.size(16.dp).clip(RoundedCornerShape(99.dp)).background(th.accent))
                    }
                    Text(th.name + if (sel) " ✓" else "", color = th.text, fontSize = 13.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.padding(top = 6.dp))
                }
            }
            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}

// ---------- App 內導入：選圖讀取/壓縮 ----------
/** 讀相冊圖片 -> (base64, mime)。大圖縮到最長邊 1600、JPEG 80；小圖原樣。失敗拋異常由呼叫方顯示。 */
suspend fun readImageBase64(ctx: android.content.Context, uri: Uri): Pair<String, String> =
    withContext(Dispatchers.IO) {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw Exception("讀不到所選圖片，請換一張")
        val mime = runCatching { ctx.contentResolver.getType(uri) }.getOrNull() ?: "image/jpeg"
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
        if (maxDim in 1..1600 && bytes.size <= 2_000_000) {
            return@withContext Base64.encodeToString(bytes, Base64.NO_WRAP) to mime
        }
        var sample = 1
        while (maxDim / sample > 3200) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw Exception("圖片格式無法解析，請換一張（JPG/PNG）")
        val longEdge = maxOf(bmp.width, bmp.height)
        val scaled = if (longEdge > 1600) {
            val r = 1600f / longEdge
            Bitmap.createScaledBitmap(bmp, (bmp.width * r).toInt().coerceAtLeast(1),
                (bmp.height * r).toInt().coerceAtLeast(1), true)
        } else bmp
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        if (scaled !== bmp) runCatching { scaled.recycle() }
        runCatching { bmp.recycle() }
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) to "image/jpeg"
    }

/** 本地 OCR 原文診斷面板：0 條目/失敗時顯示前幾行，可展開全文並複製 */
@Composable
fun OcrRawPanel(raw: String) {
    val t = LocalTheme.current
    val clipboard = LocalClipboardManager.current
    var expanded by remember(raw) { mutableStateOf(false) }
    val lines = raw.lines()
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("OCR 原文（診斷用，共 ${lines.size} 行）", color = t.text,
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(AnnotatedString(raw)) }) { Text("複製") }
            if (lines.size > 12) TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "收起" else "展開全部")
            }
        }
        Text((if (expanded) lines else lines.take(12)).joinToString("\n"),
            color = t.muted, fontSize = 12.sp)
        if (!expanded && lines.size > 12)
            Text("…（還有 ${lines.size - 12} 行）", color = t.muted, fontSize = 12.sp)
    }
}

class ImportRow(j: JsonObject) {
    var date by mutableStateOf(j.s("date"))
    var label by mutableStateOf(j.s("label"))
    val match: String = j.s("match", "new").ifEmpty { "new" }
    val shiftId: Long? =
        if (j.has("shiftId") && !j.get("shiftId").isJsonNull) j.d("shiftId").toLong() else null
    val systemCode: String = j.s("systemCode")
    val leaveCode: String = j.s("leaveCode")
    val leaveDesc: String = j.s("leaveDesc")
    val noteAppend: String = j.s("noteAppend")
    var startTime by mutableStateOf(j.s("startTime"))
    var endTime by mutableStateOf(j.s("endTime"))
    var action by mutableStateOf(j.s("action")) // unknown-leave: label/map/skip
    var mapTo by mutableStateOf(j.s("mapTo", "COMP").ifEmpty { "COMP" })
    var conflict by mutableStateOf(j.b("conflict")) // 多圖同日期衝突（已保留後一張）
}

@Composable
fun ImportScreen(st: AppState, onReload: () -> Unit, goHome: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<ImportRow>>(emptyList()) }
    var mode by remember { mutableStateOf("local") } // local=手機離線識別 / ai=服務器AI
    var pickedUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var rawText by remember { mutableStateOf("") } // 本地 OCR 原文（0 條目診斷）
    var canAiRetry by remember { mutableStateOf(false) }

    fun runLocal(uris: List<Uri>) {
        busy = true; error = ""; rawText = ""; canAiRetry = false
        scope.launch {
            try {
                val lists = mutableListOf<List<JsonObject>>()
                val raws = mutableListOf<String>()
                val notes = mutableListOf<String>()
                val failures = mutableListOf<String>()
                uris.forEachIndexed { i, uri ->
                    status = "本地識別中：第 ${i + 1}/${uris.size} 張（圖片不離開手機）"
                    try {
                        val r = localOcrRoster(ctx, uri, st.shifts, st.month) { msg ->
                            status = "第 ${i + 1}/${uris.size} 張：$msg"
                        }
                        lists += r.items
                        if (r.rawText.isNotBlank())
                            raws += "【第 ${i + 1} 張 OCR 原文】\n${r.rawText}"
                        if (r.note.isNotEmpty()) notes += "第 ${i + 1} 張：${r.note}"
                    } catch (e: Exception) {
                        failures += "第 ${i + 1} 張：${describeOcrError(e)}"
                    }
                }
                rows = mergeImportItems(lists).map { ImportRow(it) }
                rawText = raws.joinToString("\n\n")
                status = "本地識別出 ${rows.size} 天，請核對後確認保存" +
                    if (rows.any { it.conflict }) "；有日期衝突，已保留後一張並標註" else ""
                val problems = failures + notes
                if (rows.isEmpty() || failures.isNotEmpty()) {
                    error = problems.joinToString("\n").ifEmpty { "本地沒識別出排班" }
                    canAiRetry = true
                }
            } catch (e: Exception) {
                error = describeOcrError(e); status = ""; canAiRetry = true
            } finally { busy = false }
        }
    }

    fun runAi(uris: List<Uri>) {
        busy = true; error = ""; canAiRetry = false
        scope.launch {
            try {
                val lists = mutableListOf<List<JsonObject>>()
                val failures = mutableListOf<String>()
                var fallbackNote = ""
                uris.forEachIndexed { i, uri ->
                    status = "AI 識別中：第 ${i + 1}/${uris.size} 張（約需十幾秒）"
                    try {
                        val (b64, mime) = readImageBase64(ctx, uri)
                        val r = Api.call("POST", "/api/import/screenshot", JsonObject().apply {
                            addProperty("imageBase64", b64); addProperty("mime", mime)
                            addProperty("month", st.month.toString())
                        }, timeoutMs = 120_000)
                        lists += r.a("items").objects()
                        if (r.b("fallback")) fallbackNote = "（主模型繁忙，已自動改用 ${r.s("modelUsed")}）"
                    } catch (e: Exception) {
                        failures += "第 ${i + 1} 張：${describeOcrError(e)}"
                    }
                }
                rows = mergeImportItems(lists).map { ImportRow(it) }
                status = "識別出 ${rows.size} 天，請核對後確認保存" + fallbackNote +
                    if (rows.any { it.conflict }) "；有日期衝突，已保留後一張並標註" else ""
                if (rows.isEmpty() || failures.isNotEmpty())
                    error = failures.joinToString("\n")
                        .ifEmpty { "沒識別出排班，請換一張更清晰的截圖" }
            } catch (e: Exception) {
                error = describeOcrError(e); status = ""
            } finally { busy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        pickedUris = uris
        if (mode == "local") runLocal(uris) else runAi(uris)
    }
    fun confirm() {
        val items = rows
        if (items.isEmpty()) { toast("先選截圖識別"); return }
        val badDate = items.firstOrNull {
            !it.date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) ||
                runCatching { LocalDate.parse(it.date) }.isFailure
        }
        if (badDate != null) { error = "日期格式錯誤：${badDate.date}（須 YYYY-MM-DD）"; return }
        val dupDates = items.groupBy { it.date }.filter { it.value.size > 1 }.keys
        if (dupDates.isNotEmpty()) {
            error = "有重複日期：${dupDates.joinToString("、")}，請刪除或改日期後再保存"; return
        }
        val unhandled = items.filter { it.match == "unknown-leave" && it.action.isEmpty() }
        if (unhandled.isNotEmpty()) {
            error = "有 ${unhandled.size} 天是未知假期代碼（" +
                unhandled.map { it.leaveCode }.distinct().joinToString("、") +
                "），請逐行選生成標籤／歸類系統／跳過後再保存"
            return
        }
        val newLabels = items.filter { it.match == "new" }.map { it.label.trim() }.distinct()
        if (newLabels.any { it.isEmpty() }) { error = "新班次標籤不能為空"; return }
        for (label in newLabels) {
            val sample = items.firstOrNull {
                it.match == "new" && it.label.trim() == label &&
                    it.startTime.isNotEmpty() && it.endTime.isNotEmpty()
            }
            if (sample == null) { error = "新班次「$label」請先填開始和結束時間"; return }
        }
        busy = true; error = ""
        scope.launch {
            try {
                // 新班次先創建（用預覽里的時間）
                val created = mutableMapOf<String, Long>()
                for (label in newLabels) {
                    val sample = items.first {
                        it.match == "new" && it.label.trim() == label &&
                            it.startTime.isNotEmpty() && it.endTime.isNotEmpty()
                    }
                    val s = Api.call("POST", "/api/shifts", JsonObject().apply {
                        addProperty("label", label); addProperty("name", label)
                        addProperty("startTime", sample.startTime); addProperty("endTime", sample.endTime)
                        addProperty("breakMinutes", 60)
                    })
                    val id = s.d("id").toLong()
                    if (id <= 0) throw Exception("創建班次「$label」失敗：服務器未返回 id")
                    created[label] = id
                }
                // 未知假期代碼選「生成標籤」：建自定義放假類型（紅色，下次自動匹配）
                val leaveCreated = mutableMapOf<String, Long>()
                for (it in items.filter { x -> x.match == "unknown-leave" && x.action == "label" }) {
                    if (leaveCreated.containsKey(it.leaveCode)) continue
                    val s = Api.call("POST", "/api/shifts", JsonObject().apply {
                        addProperty("label", it.leaveCode)
                        addProperty("name", it.leaveDesc.ifEmpty { it.leaveCode })
                        addProperty("kind", "leave")
                    })
                    val id = s.d("id").toLong()
                    if (id <= 0) throw Exception("創建放假標籤「${it.leaveCode}」失敗：服務器未返回 id")
                    leaveCreated[it.leaveCode] = id
                }
                var saved = 0; var skipped = 0
                for (it in items) {
                    if (it.match == "unknown-leave" && it.action == "skip") { skipped++; continue }
                    val shiftId: Long? = when {
                        it.match == "shift" -> it.shiftId
                        it.match == "new" -> created[it.label.trim()]
                        it.match == "unknown-leave" && it.action == "label" -> leaveCreated[it.leaveCode]
                        else -> null
                    }
                    val systemCode = when {
                        it.match == "system" -> it.systemCode
                        it.match == "unknown-leave" && it.action == "map" -> it.mapTo
                        else -> ""
                    }
                    Api.call("PUT", "/api/roster/day", JsonObject().apply {
                        addProperty("date", it.date)
                        if (shiftId != null) addProperty("shiftId", shiftId)
                        else add("shiftId", JsonNull.INSTANCE)
                        addProperty("systemCode", systemCode)
                        addProperty("noteAppend", it.noteAppend.ifEmpty {
                            if (systemCode == "COMP" && it.leaveCode.isNotEmpty()) it.leaveCode else ""
                        })
                    })
                    saved++
                }
                toast("✓ 已保存 $saved 天排班" + if (skipped > 0) "，跳過 $skipped 天" else "")
                rows = emptyList(); status = ""
                onReload(); goHome()
            } catch (e: Exception) {
                error = e.message ?: "保存失敗"
            } finally { busy = false }
        }
    }

    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            CardBox {
                Text("從相冊選排班截圖（可多選；更紙週列表 / MyDuty 月曆 / 寬圖拼圖），逐張識別合併後逐行核對再保存。本地識別在手機離線完成、免 API，含月曆膠囊逐格識別。",
                    color = t.muted, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = mode == "local", onClick = { mode = "local" },
                        label = { Text("📱 本地識別（離線）") })
                    FilterChip(selected = mode == "ai", onClick = { mode = "ai" },
                        label = { Text("🤖 AI 識別") })
                }
                Text("當前瀏覽月份 ${st.month.year}年${st.month.monthValue}月（截圖標題不清時作提示）",
                    color = t.muted, fontSize = 12.sp)
                Spacer(Modifier.height(10.dp))
                Button(onClick = { runCatching { picker.launch("image/*") }
                        .onFailure { error = "打不開相冊：${it.message ?: ""}" } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(if (busy) "處理中…" else "📷 從相冊選截圖（可多選）")
                }
                if (status.isNotEmpty()) Text(status, color = t.text, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp))
                if (error.isNotEmpty()) Text(error, color = LEAVE_RED, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp))
                if (canAiRetry && pickedUris.isNotEmpty() && !busy) {
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { mode = "ai"; runAi(pickedUris) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp)) {
                        Text("🤖 一鍵轉 AI 識別（同一批 ${pickedUris.size} 張圖，不用重選）")
                    }
                }
            }
        }
        if (rawText.isNotEmpty()) item { OcrRawPanel(rawText) }
        items(rows) { row ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(row.date, { row.date = it }, label = { Text("日期") },
                        singleLine = true, modifier = Modifier.weight(1.15f))
                    OutlinedTextField(row.label, { row.label = it }, label = { Text("標籤") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    TextButton(onClick = { rows = rows.filter { it !== row } }) {
                        Text("刪除", color = LEAVE_RED)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(when (row.match) {
                    "system" -> "✓ 系統類型（${row.systemCode}）"
                    "shift" -> "✓ 已有班次"
                    "unknown-leave" -> "⚠ 未知假期代碼 ${row.leaveCode}" +
                        if (row.leaveDesc.isNotEmpty()) "（${row.leaveDesc}）" else ""
                    else -> "＋ 新班次（保存時自動創建）"
                }, color = if (row.match == "unknown-leave") LEAVE_RED else t.muted, fontSize = 12.sp)
                if (row.conflict) Text("⚠ 與另一張圖同日期衝突，已保留後一張，請核對",
                    color = LEAVE_RED, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                if (row.match == "new") {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TimeField("開始", row.startTime, { row.startTime = it }, Modifier.weight(1f))
                        TimeField("結束", row.endTime, { row.endTime = it }, Modifier.weight(1f))
                    }
                }
                if (row.match == "unknown-leave") {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("label" to "生成標籤", "map" to "歸類系統", "skip" to "跳過")
                            .forEach { (v, l) ->
                                FilterChip(selected = row.action == v, onClick = {
                                    // 同代碼多行一併套用同一選擇
                                    rows.filter { it.match == "unknown-leave" &&
                                        it.leaveCode == row.leaveCode }
                                        .forEach { it.action = v; it.mapTo = row.mapTo }
                                }, label = { Text(l) })
                            }
                    }
                    if (row.action == "map") {
                        Spacer(Modifier.height(6.dp))
                        SYSTEM_TYPES.chunked(3).forEach { chunk ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                chunk.forEach { (code, label) ->
                                    FilterChip(selected = row.mapTo == code, onClick = {
                                        rows.filter { it.match == "unknown-leave" &&
                                            it.leaveCode == row.leaveCode }
                                            .forEach { it.mapTo = code }
                                    }, label = { Text(label) })
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            OutlinedButton(onClick = {
                rows = rows + ImportRow(JsonObject().apply {
                    addProperty("date", st.month.atDay(1).toString())
                    addProperty("label", ""); addProperty("match", "new")
                })
            }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)) { Text("＋ 手動加一行") }
        }
        if (rows.isNotEmpty()) item {
            Button(onClick = { confirm() }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp)) {
                Text(if (busy) "保存中…" else "確認保存 ${rows.size} 天")
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

class HolidayRow(j: JsonObject) {
    var date by mutableStateOf(j.s("date"))
    var name by mutableStateOf(j.s("name"))
    var kind by mutableStateOf(j.s("kind", "BANK").ifEmpty { "BANK" })
    val suspect: Boolean = j.b("suspect")
    val reason: String = j.s("reason")
    var conflict by mutableStateOf(j.b("conflict")) // 多圖同日期衝突（已保留後一張）
}

@Composable
fun HolidayImportScreen(st: AppState, onReload: () -> Unit, goHome: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf<List<HolidayRow>>(emptyList()) }
    var mode by remember { mutableStateOf("local") } // local=手機離線識別 / ai=服務器AI
    var pickedUris by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var rawText by remember { mutableStateOf("") }
    var canAiRetry by remember { mutableStateOf(false) }

    fun runLocal(uris: List<Uri>) {
        busy = true; error = ""; rawText = ""; canAiRetry = false
        scope.launch {
            try {
                val lists = mutableListOf<List<JsonObject>>()
                val raws = mutableListOf<String>()
                val notes = mutableListOf<String>()
                val failures = mutableListOf<String>()
                uris.forEachIndexed { i, uri ->
                    status = "本地識別中：第 ${i + 1}/${uris.size} 張（圖片不離開手機）"
                    try {
                        val r = localOcrHolidays(ctx, uri, st.month.year) { msg ->
                            status = "第 ${i + 1}/${uris.size} 張：$msg"
                        }
                        lists += r.items
                        if (r.rawText.isNotBlank())
                            raws += "【第 ${i + 1} 張 OCR 原文】\n${r.rawText}"
                        if (r.note.isNotEmpty()) notes += "第 ${i + 1} 張：${r.note}"
                    } catch (e: Exception) {
                        failures += "第 ${i + 1} 張：${describeOcrError(e)}"
                    }
                }
                rows = mergeHolidayItems(lists).map { HolidayRow(it) }
                rawText = raws.joinToString("\n\n")
                status = "本地識別出 ${rows.size} 天假期，請核對後確認保存" +
                    if (rows.any { it.conflict }) "；有日期衝突，已保留後一張並標註" else ""
                val problems = failures + notes
                if (rows.isEmpty() || failures.isNotEmpty()) {
                    error = problems.joinToString("\n").ifEmpty { "本地沒識別出假期表" }
                    canAiRetry = true
                }
            } catch (e: Exception) {
                error = describeOcrError(e); status = ""; canAiRetry = true
            } finally { busy = false }
        }
    }

    fun runAi(uris: List<Uri>) {
        busy = true; error = ""; canAiRetry = false
        scope.launch {
            try {
                val lists = mutableListOf<List<JsonObject>>()
                val failures = mutableListOf<String>()
                var fallbackNote = ""
                uris.forEachIndexed { i, uri ->
                    status = "AI 識別中：第 ${i + 1}/${uris.size} 張（約需十幾秒）"
                    try {
                        val (b64, mime) = readImageBase64(ctx, uri)
                        val r = Api.call("POST", "/api/my-holidays/import-ai", JsonObject().apply {
                            addProperty("imageBase64", b64); addProperty("mime", mime)
                        }, timeoutMs = 120_000)
                        lists += r.a("items").objects()
                        if (r.b("fallback")) fallbackNote = "（主模型繁忙，已自動改用 ${r.s("modelUsed")}）"
                    } catch (e: Exception) {
                        failures += "第 ${i + 1} 張：${describeOcrError(e)}"
                    }
                }
                rows = mergeHolidayItems(lists).map { HolidayRow(it) }
                status = "識別出 ${rows.size} 天假期，請核對後確認保存" + fallbackNote +
                    if (rows.any { it.conflict }) "；有日期衝突，已保留後一張並標註" else ""
                if (rows.isEmpty() || failures.isNotEmpty())
                    error = failures.joinToString("\n")
                        .ifEmpty { "沒識別出假期表，請換一張更清晰的圖片" }
            } catch (e: Exception) {
                error = describeOcrError(e); status = ""
            } finally { busy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        pickedUris = uris
        if (mode == "local") runLocal(uris) else runAi(uris)
    }
    fun confirm() {
        val items = rows
        if (items.isEmpty()) { toast("先選假期表圖片識別"); return }
        val bad = items.firstOrNull {
            !it.date.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) ||
                runCatching { LocalDate.parse(it.date) }.isFailure || it.name.isBlank()
        }
        if (bad != null) { error = "有行日期格式錯誤或名稱為空：${bad.date} ${bad.name}"; return }
        val dupDates = items.groupBy { it.date }.filter { it.value.size > 1 }.keys
        if (dupDates.isNotEmpty()) {
            error = "有重複日期：${dupDates.joinToString("、")}，請刪除或改日期後再保存"; return
        }
        busy = true; error = ""
        scope.launch {
            try {
                val r = Api.call("PUT", "/api/my-holidays", JsonObject().apply {
                    add("items", JsonArray().apply {
                        items.forEach { row ->
                            add(JsonObject().apply {
                                addProperty("date", row.date)
                                addProperty("name", row.name.trim())
                                addProperty("kind", row.kind)
                            })
                        }
                    })
                    addProperty("source", if (mode == "local") "app-local" else "app-ai")
                })
                toast("✓ 已保存 ${r.i("count", items.size)} 天假期到你的個人假期表")
                rows = emptyList(); status = ""
                onReload(); goHome()
            } catch (e: Exception) {
                error = e.message ?: "保存失敗"
            } finally { busy = false }
        }
    }

    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            CardBox {
                Text("從相冊選公司假期表圖片（可多選），逐張識別合併後逐行核對再保存到你的個人假期表（只影響你的賬號）。本地識別在手機離線完成、免 API。",
                    color = t.muted, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = mode == "local", onClick = { mode = "local" },
                        label = { Text("📱 本地識別（離線）") })
                    FilterChip(selected = mode == "ai", onClick = { mode = "ai" },
                        label = { Text("🤖 AI 識別") })
                }
                Spacer(Modifier.height(6.dp))
                Text("⚠ 保存將按年份整年覆蓋你的個人假期表：同年舊個人假期會被這份表取代，請核對完整再保存。",
                    color = LEAVE_RED, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(10.dp))
                Button(onClick = { runCatching { picker.launch("image/*") }
                        .onFailure { error = "打不開相冊：${it.message ?: ""}" } },
                    enabled = !busy, modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(if (busy) "處理中…" else "🗓 從相冊選假期表（可多選）")
                }
                if (status.isNotEmpty()) Text(status, color = t.text, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp))
                if (error.isNotEmpty()) Text(error, color = LEAVE_RED, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 8.dp))
                if (canAiRetry && pickedUris.isNotEmpty() && !busy) {
                    Spacer(Modifier.height(10.dp))
                    Button(onClick = { mode = "ai"; runAi(pickedUris) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp)) {
                        Text("🤖 一鍵轉 AI 識別（同一批 ${pickedUris.size} 張圖，不用重選）")
                    }
                }
            }
        }
        if (rawText.isNotEmpty()) item { OcrRawPanel(rawText) }
        items(rows) { row ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(row.date, { row.date = it }, label = { Text("日期") },
                        singleLine = true, modifier = Modifier.weight(1.15f))
                    OutlinedTextField(row.name, { row.name = it }, label = { Text("名稱") },
                        singleLine = true, modifier = Modifier.weight(1f))
                    TextButton(onClick = { rows = rows.filter { it !== row } }) {
                        Text("刪除", color = LEAVE_RED)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("MH" to "MH 強制", "COMPANY" to "公司假", "BANK" to "銀行假")
                        .forEach { (v, l) ->
                            FilterChip(selected = row.kind == v, onClick = { row.kind = v },
                                label = { Text(l) })
                        }
                }
                if (row.suspect) Text("⚠ ${row.reason.ifEmpty { "星期與日期不符，請核對" }}",
                    color = LEAVE_RED, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                if (row.conflict) Text("⚠ 與另一張圖同日期衝突，已保留後一張，請核對",
                    color = LEAVE_RED, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
        item {
            OutlinedButton(onClick = {
                rows = rows + HolidayRow(JsonObject().apply {
                    addProperty("date", st.month.atDay(1).toString())
                    addProperty("name", ""); addProperty("kind", "BANK")
                })
            }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)) { Text("＋ 手動加一行") }
        }
        if (rows.isNotEmpty()) item {
            val years = rows.map { it.date.take(4) }.distinct().joinToString("、")
            Button(onClick = { confirm() }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(12.dp)) {
                Text(if (busy) "保存中…" else "確認保存（整年覆蓋 $years 個人表）")
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

// ---------- 備份與還原（與網站備份頁一致） ----------
// 個人：POST /api/backup/export {password≥6} 返回加密 ZIP 文件流；
//       POST /api/backup/import {password,dataBase64,mode:preview|merge|overwrite}
// 管理員：POST /api/admin/full-backup/export {password 可選} 返回全站 ZIP 文件流；
//       整站還原 App 不做（危險），去網站備份頁操作。
/** 把備份 bytes 存 cacheDir 並經 FileProvider 分享；失敗拋出由調用方 runCatching 顯示 */
fun shareBackupFile(ctx: android.content.Context, bytes: ByteArray, filename: String) {
    val safe = filename.ifBlank { "gengli-backup.zip" }
        .replace(Regex("[^A-Za-z0-9._-]"), "_")
    val file = File(ctx.cacheDir, safe)
    file.writeBytes(bytes)
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, safe)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(Intent.createChooser(send, "保存/分享備份 $safe"))
}

@Composable
fun BackupScreen(st: AppState, onReload: () -> Unit, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pw by remember { mutableStateOf("") }
    var fullPw by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var importBytes by remember { mutableStateOf<ByteArray?>(null) }
    var importName by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<JsonObject?>(null) }
    var importMode by remember { mutableStateOf("merge") }
    var confirmOverwrite by remember { mutableStateOf(false) }
    var backupList by remember { mutableStateOf<List<JsonObject>>(emptyList()) }

    fun refreshList() {
        scope.launch {
            runCatching { backupList = Api.call("GET", "/api/backup/list").a("backups").objects() }
        }
    }
    LaunchedEffect(Unit) { refreshList() }

    fun exportPersonal() {
        if (pw.length < 6) { error = "備份密碼至少6位"; return }
        busy = "export"; error = ""; status = ""
        scope.launch {
            runCatching {
                val (bytes, name) = Api.download("/api/backup/export",
                    JsonObject().apply { addProperty("password", pw) })
                shareBackupFile(ctx, bytes, name.ifBlank { "attendance-backup.zip" })
                status = "備份已生成（加密 ZIP，${bytes.size} 字節），密碼請記好，丟失無法還原"
                refreshList()
            }.onFailure { error = it.message ?: "導出失敗" }
            busy = ""
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = "pick"; error = ""; preview = null
        scope.launch {
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw Exception("讀不到所選文件")
                }
                if (bytes.size > 50 * 1024 * 1024) throw Exception("文件太大（超過 50MB），不是個人備份？")
                importBytes = bytes
                importName = uri.lastPathSegment?.substringAfterLast('/') ?: "backup.zip"
                status = "已選 $importName（${bytes.size} 字節），填密碼後點預覽"
            }.onFailure { error = it.message ?: "讀取文件失敗"; importBytes = null; importName = "" }
            busy = ""
        }
    }

    fun importCall(mode: String) {
        val bytes = importBytes
        if (bytes == null) { error = "先選擇備份文件"; return }
        if (pw.isEmpty()) { error = "填備份密碼（導出時設的密碼）"; return }
        busy = "import-$mode"; error = ""
        scope.launch {
            runCatching {
                val r = Api.call("POST", "/api/backup/import", JsonObject().apply {
                    addProperty("password", pw)
                    addProperty("dataBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    addProperty("mode", mode)
                }, timeoutMs = 120_000)
                if (mode == "preview") {
                    preview = r
                    status = "預覽已載入，請核對後選擇還原方式"
                } else {
                    val msg = "還原完成：導入 ${r.i("imported")} 天，跳過 ${r.i("skipped")} 天（還原前已自動備份）"
                    toast("✓ $msg"); status = msg
                    preview = null; importBytes = null; importName = ""
                    refreshList(); onReload()
                }
            }.onFailure { error = it.message ?: "導入失敗" }
            busy = ""
        }
    }

    fun exportFull() {
        if (fullPw.isNotEmpty() && fullPw.length < 6) {
            error = "備份密碼至少6位（或留空不加密）"; return
        }
        busy = "full"; error = ""; status = ""
        scope.launch {
            runCatching {
                val (bytes, name) = Api.download("/api/admin/full-backup/export",
                    JsonObject().apply { addProperty("password", fullPw) }, timeoutMs = 120_000)
                shareBackupFile(ctx, bytes, name.ifBlank { "gengli-full-backup.zip" })
                status = "全站備份已生成（${bytes.size} 字節）" +
                    if (fullPw.isNotEmpty()) "（已加密，密碼請記好）"
                    else "（未加密，含全部用戶數據，請妥善保管）"
                refreshList()
            }.onFailure { error = it.message ?: "全站備份失敗" }
            busy = ""
        }
    }

    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            if (error.isNotEmpty()) Text(error, color = LEAVE_RED, fontSize = 13.sp,
                modifier = Modifier.padding(bottom = 6.dp))
            if (status.isNotEmpty()) Text(status, color = t.text, fontSize = 13.sp,
                modifier = Modifier.padding(bottom = 6.dp))
            CardBox {
                Text("💾 個人備份", color = t.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text("含你的班次、排班、設置、提醒與個人假期表，AES-256-GCM 加密 ZIP。",
                    color = t.muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
                OutlinedTextField(pw, { pw = it }, label = { Text("備份密碼（至少6位，導出/導入共用）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                Spacer(Modifier.height(10.dp))
                Button(onClick = { exportPersonal() }, enabled = busy.isEmpty(),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(if (busy == "export") "導出中…" else "導出加密備份 ZIP 並分享")
                }
            }
        }
        item {
            CardBox {
                Text("📥 導入還原", color = t.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text(if (importName.isEmpty()) "未選擇備份文件（.zip）"
                    else "已選：$importName（${importBytes?.size ?: 0} 字節）",
                    color = t.muted, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                Button(onClick = {
                        runCatching { picker.launch("*/*") }
                            .onFailure { error = "打不開文件選擇：${it.message ?: ""}" }
                    }, enabled = busy.isEmpty(),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(if (busy == "pick") "讀取中…" else "選擇備份文件")
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = { importCall("preview") },
                    enabled = busy.isEmpty() && importBytes != null,
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(if (busy == "import-preview") "讀取中…" else "預覽備份內容")
                }
                preview?.let { pv ->
                    Spacer(Modifier.height(10.dp))
                    Text("備份於 ${pv.s("exportedAt")}：班次 ${pv.i("backupShifts")} 個、" +
                        "排班 ${pv.i("backupRoster")} 天；當前班次 ${pv.i("currentShifts")} 個、" +
                        "排班 ${pv.i("currentRoster")} 天",
                        color = t.text, fontSize = 13.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(selected = importMode == "merge",
                            onClick = { importMode = "merge" },
                            label = { Text("合併（不覆蓋已有日期）") })
                        FilterChip(selected = importMode == "overwrite",
                            onClick = { importMode = "overwrite" },
                            label = { Text("覆蓋還原") })
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = {
                            if (importMode == "overwrite") confirmOverwrite = true
                            else importCall("merge")
                        }, enabled = busy.isEmpty(),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = if (importMode == "overwrite")
                            ButtonDefaults.buttonColors(containerColor = LEAVE_RED)
                        else ButtonDefaults.buttonColors()) {
                        Text(when {
                            busy.startsWith("import-") && busy != "import-preview" -> "還原中…"
                            importMode == "overwrite" -> "覆蓋還原"
                            else -> "合併還原"
                        })
                    }
                }
            }
        }
        if (st.me?.b("isAdmin") == true) item {
            CardBox {
                Text("👑 導出整站數據（管理員）", color = t.text, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold)
                Text("⚠ 含全部用戶、班次、排班、設置與總結的一致性數據庫副本，" +
                    "包括密碼哈希與密鑰（SMTP/WebDAV/提醒渠道等），切勿外傳，強烈建議設密碼加密。",
                    color = LEAVE_RED, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
                OutlinedTextField(fullPw, { fullPw = it },
                    label = { Text("備份密碼（可選，留空不加密）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                Spacer(Modifier.height(10.dp))
                Button(onClick = { exportFull() }, enabled = busy.isEmpty(),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    shape = RoundedCornerShape(12.dp)) {
                    Text(if (busy == "full") "導出中…" else "導出整站數據 ZIP 並分享")
                }
                Text("整站還原不在 App 做（將覆蓋全站數據且需重啟容器生效），請去網站備份頁管理員區操作。",
                    color = t.muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
        if (backupList.isNotEmpty()) {
            item {
                Text("服務器備份記錄", color = t.text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            items(backupList) { bk ->
                CardBox {
                    Text("${bk.s("createdAt")} · ${bk.s("kind")} · ${bk.i("size")} 字節",
                        color = t.muted, fontSize = 13.sp)
                }
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }

    if (confirmOverwrite) {
        AlertDialog(
            onDismissRequest = { confirmOverwrite = false },
            title = { Text("覆蓋還原？") },
            text = { Text("覆蓋還原會清空當前班次和排班（還原前服務器自動備份），確定？") },
            confirmButton = {
                TextButton(onClick = { confirmOverwrite = false; importCall("overwrite") }) {
                    Text("確定覆蓋", color = LEAVE_RED)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmOverwrite = false }) { Text("取消") }
            }
        )
    }
}

/** 管理員後台：註冊模式 / 用戶管理（添加/停用/重置/刪除）/ 邀請碼 / 審計 */
@Composable
fun AdminScreen(st: AppState, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var users by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var invites by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var audit by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var mode by remember { mutableStateOf(st.me?.s("registrationMode") ?: "closed") }
    var busy by remember { mutableStateOf(false) }
    var resetResult by remember { mutableStateOf("") }
    // 添加用戶表單
    var nuName by remember { mutableStateOf("") }
    var nuEmail by remember { mutableStateOf("") }
    var nuPw by remember { mutableStateOf("") }
    var nuAdmin by remember { mutableStateOf(false) }
    var nuMustChange by remember { mutableStateOf(true) }
    // 邀請碼表單
    var invMaxUses by remember { mutableStateOf("1") }
    var invDays by remember { mutableStateOf("7") }
    var invNote by remember { mutableStateOf("") }

    suspend fun reload() {
        val u = Api.call("GET", "/api/admin/users")
        users = u.a("users").objects(); mode = u.s("registrationMode", mode)
        invites = Api.call("GET", "/api/admin/invites").a("invites").objects()
        audit = Api.call("GET", "/api/admin/audit?limit=50").a("entries").objects()
    }
    LaunchedEffect(Unit) { runCatching { reload() }.onFailure { toast(it.message ?: "載入失敗") } }
    fun act(block: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { val msg = block(); reload(); msg }
                .onSuccess { toast(it) }
                .onFailure { toast(it.message ?: "操作失敗") }
            busy = false
        }
    }
    fun confirm(title: String, msg: String, ok: () -> Unit) {
        android.app.AlertDialog.Builder(ctx).setTitle(title).setMessage(msg)
            .setPositiveButton("確定") { _, _ -> ok() }
            .setNegativeButton("取消", null).show()
    }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            CardBox {
                Text("註冊模式", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("closed" to "關閉註冊", "invite" to "邀請碼註冊", "open" to "開放註冊")
                        .forEach { (m, label) ->
                            FilterChip(selected = mode == m, enabled = !busy, onClick = {
                                act {
                                    Api.call("PATCH", "/api/admin/registration",
                                        JsonObject().apply { addProperty("mode", m) })
                                    st.me = runCatching { Api.call("GET", "/api/me") }.getOrNull() ?: st.me
                                    "註冊模式：$label"
                                }
                            }, label = { Text(label) })
                        }
                }
                Text("邀請碼模式下，新用戶註冊必須填有效邀請碼。", color = t.muted, fontSize = 12.sp)
            }
        }
        item { Text("用戶管理（${users.size}）", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp) }
        if (resetResult.isNotEmpty()) item {
            Text(resetResult, color = Color(0xFFB45309), fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        items(users) { u ->
            val id = u.d("id").toLong(); val name = u.s("username")
            CardBox {
                Text(name + (if (u.b("isAdmin")) "（管理員）" else "") +
                    (if (u.b("isSelf")) "（你）" else "") +
                    (if (u.b("disabled")) " · 已停用" else "") +
                    (if (u.b("mustChangePassword")) " · 待首次改密" else ""),
                    color = t.text, fontWeight = FontWeight.SemiBold)
                Text("${u.s("email").ifEmpty { "無郵箱" }} · 排班 ${u.i("rosterDays")} 天 · ${u.s("createdAt")}",
                    color = t.muted, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !busy, onClick = {
                        act {
                            Api.call("PATCH", "/api/admin/users/$id", JsonObject().apply {
                                addProperty("disabled", !u.b("disabled")) })
                            if (u.b("disabled")) "已啟用 $name" else "已停用 $name"
                        }
                    }) { Text(if (u.b("disabled")) "啟用" else "停用", fontSize = 13.sp) }
                    OutlinedButton(enabled = !busy, onClick = {
                        act {
                            Api.call("PATCH", "/api/admin/users/$id", JsonObject().apply {
                                addProperty("isAdmin", !u.b("isAdmin")) })
                            if (u.b("isAdmin")) "已取消 $name 管理員" else "已設 $name 為管理員"
                        }
                    }) { Text(if (u.b("isAdmin")) "取消管理員" else "設管理員", fontSize = 13.sp) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(enabled = !busy, onClick = {
                        confirm("重置密碼", "重置 $name 的密碼？將生成隨機密碼，只顯示一次。") {
                            act {
                                val r = Api.call("POST", "/api/admin/users/$id/reset-password", JsonObject())
                                resetResult = "$name 的新密碼：${r.s("password")}（請轉告本人，只顯示這一次）"
                                "密碼已重置"
                            }
                        }
                    }) { Text("重置密碼", fontSize = 13.sp) }
                    OutlinedButton(enabled = !busy, onClick = {
                        confirm("刪除用戶", "刪除 $name？其班次/排班/假期表等全部數據將一併刪除，不可恢復！") {
                            act { Api.call("DELETE", "/api/admin/users/$id"); "已刪除 $name" }
                        }
                    }, colors = ButtonDefaults.outlinedButtonColors(contentColor = LEAVE_RED)) {
                        Text("刪除", fontSize = 13.sp)
                    }
                }
            }
        }
        item {
            CardBox {
                Text("添加用戶", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(nuName, { nuName = it }, label = { Text("用戶名") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(nuEmail, { nuEmail = it }, label = { Text("郵箱（可選）") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(nuPw, { nuPw = it }, label = { Text("初始密碼（至少6位）") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("設為管理員", color = t.text, modifier = Modifier.weight(1f))
                    Switch(checked = nuAdmin, onCheckedChange = { nuAdmin = it })
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("首次登錄自行更改密碼", color = t.text, modifier = Modifier.weight(1f))
                    Switch(checked = nuMustChange, onCheckedChange = { nuMustChange = it })
                }
                Button(enabled = !busy && nuName.trim().length >= 2 && nuPw.length >= 6,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
                    onClick = {
                        act {
                            Api.call("POST", "/api/admin/users", JsonObject().apply {
                                addProperty("username", nuName.trim())
                                addProperty("email", nuEmail.trim())
                                addProperty("password", nuPw)
                                addProperty("isAdmin", nuAdmin)
                                addProperty("mustChangePassword", nuMustChange)
                            })
                            nuName = ""; nuEmail = ""; nuPw = ""; nuAdmin = false; nuMustChange = true
                            "用戶已添加"
                        }
                    }) { Text("添加用戶") }
            }
        }
        item { Text("邀請碼（${invites.size}）", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp) }
        items(invites) { inv ->
            val id = inv.d("id").toLong(); val code = inv.s("code")
            CardBox {
                Text(code + (if (!inv.b("enabled")) " · 已停用" else "") +
                    (if (inv.b("expired")) " · 已過期" else ""),
                    color = t.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Text("已用 ${inv.i("usedCount")}/${if (inv.i("maxUses") == 0) "不限" else inv.i("maxUses").toString()} 次" +
                    (if (inv.s("expiresAt").isNotEmpty()) " · 過期 ${inv.s("expiresAt")} UTC" else "") +
                    (if (inv.s("note").isNotEmpty()) " · ${inv.s("note")}" else "") +
                    (if (inv.s("lastUsedBy").isNotEmpty()) " · 最近 ${inv.s("lastUsedBy")} 使用" else ""),
                    color = t.muted, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("invite", code))
                        toast("邀請碼已複製")
                    }) { Text("複製", fontSize = 13.sp) }
                    OutlinedButton(enabled = !busy, onClick = {
                        act {
                            Api.call("PATCH", "/api/admin/invites/$id", JsonObject().apply {
                                addProperty("enabled", !inv.b("enabled")) })
                            if (inv.b("enabled")) "邀請碼已停用" else "邀請碼已啟用"
                        }
                    }) { Text(if (inv.b("enabled")) "停用" else "啟用", fontSize = 13.sp) }
                    OutlinedButton(enabled = !busy, onClick = {
                        confirm("刪除邀請碼", "刪除邀請碼 $code？") {
                            act { Api.call("DELETE", "/api/admin/invites/$id"); "邀請碼已刪除" }
                        }
                    }, colors = ButtonDefaults.outlinedButtonColors(contentColor = LEAVE_RED)) {
                        Text("刪除", fontSize = 13.sp)
                    }
                }
            }
        }
        item {
            CardBox {
                Text("生成邀請碼", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(invMaxUses, { invMaxUses = it.filter { ch -> ch.isDigit() } },
                    label = { Text("使用次數（0=不限）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(invDays, { invDays = it.filter { ch -> ch.isDigit() } },
                    label = { Text("有效天數（0=不過期）") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(invNote, { invNote = it }, label = { Text("備註（如：給家人）") },
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                Spacer(Modifier.height(8.dp))
                Button(enabled = !busy, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp), onClick = {
                        act {
                            Api.call("POST", "/api/admin/invites", JsonObject().apply {
                                addProperty("maxUses", invMaxUses.toIntOrNull() ?: 1)
                                addProperty("expiresDays", invDays.toIntOrNull() ?: 0)
                                addProperty("note", invNote)
                            })
                            invNote = ""
                            "邀請碼已生成"
                        }
                    }) { Text("生成邀請碼") }
            }
        }
        item { Text("操作審計（最近50條）", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp) }
        items(audit) { e ->
            CardBox {
                Text("${e.s("action")} · ${e.s("target")}", color = t.text, fontSize = 14.sp)
                Text("${e.s("adminName")} · ${e.s("createdAt")} UTC" +
                    (if (e.s("detail").isNotEmpty()) " · ${e.s("detail")}" else ""),
                    color = t.muted, fontSize = 12.sp)
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}
