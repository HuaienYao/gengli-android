package work.macau.shift

import android.app.TimePickerDialog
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonObject
import kotlinx.coroutines.launch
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

    fun putDay(shiftId: Long?, systemCode: String?, custom: Boolean = false) {
        busy = true
        scope.launch {
            val body = JsonObject().apply {
                addProperty("date", date.toString())
                addProperty("deduction", deduction)
                addProperty("note", note)
                if (actualStart.isNotEmpty()) addProperty("actualStart", actualStart)
                if (actualEnd.isNotEmpty()) addProperty("actualEnd", actualEnd)
                if (compManual) addProperty("compOverride", compVal)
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
            val on = Api.write("PUT", "/api/roster/day", body)
            busy = false; close(); afterWrite(on)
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
                Chip(label, LEAVE_RED, e?.systemCode == code) { if (!busy) putDay(null, code) }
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
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("請假扣減", color = t.text, modifier = Modifier.weight(1f))
            listOf(1.0 to "全天 1天", 0.5 to "半天 0.5天").forEach { (v, label) ->
                FilterChip(selected = deduction == v, onClick = { deduction = v },
                    label = { Text(label) }, modifier = Modifier.padding(start = 6.dp))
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
            busy = true
            scope.launch {
                val body = JsonObject().apply {
                    addProperty("date", date.toString())
                    addProperty("actualStart", actualStart); addProperty("actualEnd", actualEnd)
                    addProperty("deduction", deduction); addProperty("note", note)
                    if (compManual) addProperty("compOverride", compVal)
                    else addProperty("compOverrideClear", true)
                }
                val on = Api.write("PATCH", "/api/roster/day/adjust", body)
                busy = false; close(); afterWrite(on)
            }
        }, enabled = !busy, modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(12.dp)) {
            Text("保存調整（補假 · 實際時間 · 扣減 · 備註）")
        }
        if (e != null) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = {
                busy = true
                scope.launch {
                    val on = Api.write("DELETE", "/api/roster/day?date=$date")
                    busy = false; close(); afterWrite(on)
                }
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
    fun openWebImport() {
        val url = Store.server.trimEnd('/') + "/"
        val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
        runCatching { ctx.startActivity(i); toast("在網站菜單選「截圖導入」上傳更紙") }
            .onFailure { toast("打不開瀏覽器") }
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
        item("📷", "截圖導入（網站）") { openWebImport() }
        group("系統")
        item("🎨", "主題", st.theme.name) { st.screen = Screen.SETTINGS }
        item("⚙️", "設置") { st.screen = Screen.SETTINGS }
        if (st.me?.b("isAdmin") == true) {
            val open = st.me?.b("registrationOpen") ?: false
            item("👑", "管理員：註冊開關", if (open) "開放中" else "已關閉") {
                scope.launch {
                    runCatching {
                        Api.call("PATCH", "/api/admin/registration",
                            JsonObject().apply { addProperty("open", !open) })
                        st.me = Api.getCached("/api/me").first
                        toast(if (!open) "註冊已開放" else "註冊已關閉")
                    }.onFailure { toast(it.message ?: "失敗") }
                }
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
            Screen.COMP -> CompScreen()
            Screen.OT -> OTScreen()
            Screen.SUMMARY -> SummaryScreen(st, toast)
            Screen.PREDICT -> PredictScreen()
            Screen.SETTINGS -> SettingsScreen(st, onReload, toast)
            Screen.STATS -> StatsScreen(st)
            Screen.SEARCH -> SearchScreen(st)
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
fun CompScreen() {
    val t = LocalTheme.current
    var data by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        runCatching { data = Api.getCached("/api/comp").first }
            .onFailure { error = it.message ?: "載入失敗" }
    }
    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            CardBox {
                if (error.isNotEmpty()) Text(error, color = LEAVE_RED)
                else if (data == null) Text("載入中…", color = t.muted)
                else {
                    Text("補假餘額 ${fmtNum(data!!.d("balance"))} 天", fontSize = 20.sp,
                        fontWeight = FontWeight.Bold, color = t.text)
                    Text("共賺取 ${fmtNum(data!!.d("earned"))} · 已用 ${fmtNum(data!!.d("used"))}",
                        color = t.muted, fontSize = 13.sp)
                    Spacer(Modifier.height(6.dp))
                    Text(data!!.s("rules"), color = t.muted, fontSize = 12.sp)
                }
            }
        }
        val entries = data?.a("entries")?.map { it.asJsonObject }?.reversed() ?: emptyList()
        items(entries) { j ->
            CardBox {
                Row {
                    Column(Modifier.weight(1f)) {
                        Text("${j.s("date")} ${j.s("weekday")}", color = t.text, fontWeight = FontWeight.SemiBold)
                        Text(j.s("reason"), color = t.muted, fontSize = 12.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text((if (j.d("delta") >= 0) "+" else "") + fmtNum(j.d("delta")) + " 天",
                            color = if (j.d("delta") >= 0) WORK_GREEN else LEAVE_RED,
                            fontWeight = FontWeight.Bold)
                        Text("餘額 ${fmtNum(j.d("balance"))}", color = t.muted, fontSize = 12.sp)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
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
            Text("主題", fontWeight = FontWeight.SemiBold, color = t.text)
            Spacer(Modifier.height(8.dp))
            LazyVerticalGrid(GridCells.Adaptive(96.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.heightIn(max = 220.dp)) {
                items(THEMES) { th ->
                    Column(
                        Modifier.clip(RoundedCornerShape(12.dp)).background(th.bg)
                            .border(if (st.theme.id == th.id) 2.5.dp else 1.dp,
                                if (st.theme.id == th.id) th.accent else th.border, RoundedCornerShape(12.dp))
                            .clickable {
                                st.theme = th; Store.themeId = th.id
                                patch(JsonObject().apply { addProperty("theme", th.id) }, "主題已保存")
                            }.padding(10.dp)
                    ) {
                        Row {
                            Box(Modifier.size(16.dp).clip(RoundedCornerShape(99.dp)).background(WORK_GREEN))
                            Spacer(Modifier.width(4.dp))
                            Box(Modifier.size(16.dp).clip(RoundedCornerShape(99.dp)).background(LEAVE_RED))
                        }
                        Text(th.name + if (st.theme.id == th.id) " ✓" else "", color = th.text, fontSize = 12.sp,
                            modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("顯示大小", fontWeight = FontWeight.SemiBold, color = t.text)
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
            var lead by remember { mutableStateOf(Store.notifyLeadHours.toString()) }
            var clockOn by remember { mutableStateOf(Store.notifyClock) }
            var inAdv by remember { mutableStateOf(Store.clockInAdvance.toString()) }
            var outAfter by remember { mutableStateOf(Store.clockOutAfter.toString()) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("班次提醒", color = t.text, modifier = Modifier.weight(1f))
                Switch(checked = shiftOn, onCheckedChange = {
                    shiftOn = it; Store.notifyShift = it; Notify.reschedule(ctx); toast("✓ 已保存")
                })
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("提前（小時）", color = t.text, modifier = Modifier.weight(1f))
                OutlinedTextField(lead, { lead = it }, modifier = Modifier.width(90.dp), singleLine = true)
                TextButton(onClick = {
                    Store.notifyLeadHours = lead.toIntOrNull()?.coerceIn(0, 168) ?: 24
                    Notify.reschedule(ctx); toast("✓ 已保存")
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
                    Notify.reschedule(ctx); toast("✓ 已保存")
                }) { Text("保存") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("下班後（分鐘）", color = t.text, modifier = Modifier.weight(1f))
                OutlinedTextField(outAfter, { outAfter = it }, modifier = Modifier.width(90.dp), singleLine = true)
                TextButton(onClick = {
                    Store.clockOutAfter = outAfter.toIntOrNull()?.coerceIn(0, 720) ?: 1
                    Notify.reschedule(ctx); toast("✓ 已保存")
                }) { Text("保存") }
            }
            Text("需允許通知權限；部分手機需把更曆加入電池白名單/自啟動，提醒才準時。",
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
