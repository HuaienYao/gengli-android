package work.macau.shift

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.launch
import java.time.LocalDate
import kotlin.math.floor

// ---------- 補假溯源賬本（與網站一致） ----------
// API 契約：
// GET  /api/comp {balance,earned,used,wageDays,pendingDays,availableDays,
//   records[{id,sourceDate,sourceName,reason,amount,remaining,
//     status:pending/available/used/wage/void,usedDates[{date,amount}],
//     wageAmount,wageDate,note}],
//   uses[{date,deduction,allocated,allocations[{recordId,amount,sourceDate,sourceName}]}]}
// POST /api/comp/records/{id}/choose {choice:leave|wage|pending}
// POST /api/comp/use {date,allocations[{recordId,amount}]}

data class CompRecord(
    val id: Long, val sourceDate: String, val sourceName: String, val reason: String,
    val amount: Double, val remaining: Double, val status: String,
    val usedDates: List<Pair<String, Double>>,
    val wageAmount: Double, val wageDate: String, val note: String
) {
    val title get() = sourceName.ifEmpty { reason.ifEmpty { "補假來源" } }
    val partial get() = status == "available" && remaining < amount - 0.001
    companion object {
        fun from(j: JsonObject) = CompRecord(
            j.d("id").toLong(), j.s("sourceDate"), j.s("sourceName"), j.s("reason"),
            j.d("amount"), j.d("remaining"), j.s("status", "available"),
            j.a("usedDates").objects().map { it.s("date") to it.d("amount") },
            j.d("wageAmount"), j.s("wageDate"), j.s("note")
        )
    }
}

data class CompAlloc(val recordId: Long, val amount: Double,
                     val sourceDate: String, val sourceName: String)

data class CompUse(
    val date: String, val deduction: Double, val allocated: Double,
    val allocations: List<CompAlloc>
) {
    companion object {
        fun from(j: JsonObject) = CompUse(
            j.s("date"), j.d("deduction", 1.0), j.d("allocated"),
            j.a("allocations").objects().map {
                CompAlloc(it.d("recordId").toLong(), it.d("amount"),
                    it.s("sourceDate"), it.s("sourceName"))
            }
        )
    }
}

data class CompData(
    val balance: Double, val earned: Double, val used: Double,
    val wageDays: Double, val pendingDays: Double, val availableDays: Double,
    val records: List<CompRecord>, val uses: List<CompUse>,
    val rules: String, val oldEntries: List<JsonObject>
) {
    companion object {
        fun from(j: JsonObject): CompData {
            val records = j.a("records").objects()
                .mapNotNull { runCatching { CompRecord.from(it) }.getOrNull() }
            val uses = j.a("uses").objects()
                .mapNotNull { runCatching { CompUse.from(it) }.getOrNull() }
            // 統計字段缺失（舊服務器）時由 records 推算，不顯示假 0
            fun field(k: String, fallback: Double) =
                if (j.has(k) && !j.get(k).isJsonNull) j.d(k) else fallback
            val avail = field("availableDays",
                records.filter { it.status == "available" }.sumOf { it.remaining })
            val pending = field("pendingDays",
                records.filter { it.status == "pending" }.sumOf { it.remaining })
            return CompData(
                balance = field("balance", avail + pending),
                earned = field("earned",
                    records.filter { it.status != "void" }.sumOf { it.amount }),
                used = field("used", records.sumOf { r -> r.usedDates.sumOf { it.second } }),
                wageDays = field("wageDays",
                    records.filter { it.status == "wage" }.sumOf { it.wageAmount }),
                pendingDays = pending, availableDays = avail,
                records = records, uses = uses,
                rules = j.s("rules"),
                oldEntries = j.a("entries").objects()
            )
        }
    }
}

fun compWeekday(date: String): String {
    val d = runCatching { LocalDate.parse(date) }.getOrNull() ?: return ""
    return "星期${WEEK[d.dayOfWeek.value % 7]}"
}

fun compUseBody(date: String, allocations: List<Pair<Long, Double>>): JsonObject =
    JsonObject().apply {
        addProperty("date", date)
        add("allocations", JsonArray().apply {
            allocations.forEach { (id, amt) ->
                add(JsonObject().apply {
                    addProperty("recordId", id); addProperty("amount", amt)
                })
            }
        })
    }

/** 賬本操作後同步首頁補假卡餘額（不全量重拉） */
fun compSyncHome(st: AppState, balance: Double) {
    val h = st.home ?: return
    val c = h.deepCopy(); c.addProperty("compBalance", balance); st.home = c
}

@Composable
fun CompStatusChip(r: CompRecord) {
    val (label, color) = when {
        r.status == "pending" -> "待選擇" to OT_ORANGE
        r.partial -> "部分已用" to Color(0xFF0F766E)
        r.status == "available" -> "可用" to Color(0xFF047857)
        r.status == "used" -> "已用完" to LocalTheme.current.muted
        r.status == "wage" -> "已轉工資" to Color(0xFF2563EB)
        r.status == "void" -> "已作廢" to LEAVE_RED
        else -> r.status to LocalTheme.current.muted
    }
    Box(Modifier.clip(RoundedCornerShape(99.dp)).background(color.copy(alpha = 0.14f))
        .padding(horizontal = 9.dp, vertical = 3.dp)) {
        Text(label, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun CompScreen(st: AppState, toast: (String) -> Unit) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<CompData?>(null) }
    var error by remember { mutableStateOf("") }
    var busyId by remember { mutableStateOf<Long?>(null) }
    var confirmWage by remember { mutableStateOf<CompRecord?>(null) }
    var pickUse by remember { mutableStateOf<CompUse?>(null) }
    var pickGen by remember { mutableStateOf(0) }
    var pickBusy by remember { mutableStateOf(false) }

    fun applyData(j: JsonObject) {
        data = CompData.from(j); error = ""
        compSyncHome(st, data!!.balance)
    }
    suspend fun reload() {
        try {
            val r = Api.call("GET", "/api/comp")
            Store.cachePut("/api/comp", r.toString()); applyData(r)
        } catch (e: OfflineException) {
            val (r, _) = Api.getCached("/api/comp"); applyData(r)
            toast("離線模式，顯示緩存賬本")
        } catch (e: Exception) {
            if (data == null) error = e.message ?: "載入失敗"
            else toast("刷新失敗：${e.message ?: "網絡錯誤"}")
        }
    }
    LaunchedEffect(Unit) { reload() }

    fun choose(r: CompRecord, choice: String) {
        busyId = r.id
        scope.launch {
            try {
                val resp = Api.writeResult("POST", "/api/comp/records/${r.id}/choose",
                    JsonObject().apply { addProperty("choice", choice) })
                when {
                    resp == null -> toast("已離線保存，聯網後自動同步")
                    resp.has("records") -> { applyData(resp); toast(chooseDoneMsg(choice)) }
                    else -> { reload(); toast(chooseDoneMsg(choice)) }
                }
            } catch (e: Exception) {
                toast("操作失敗：${e.message ?: "網絡錯誤"}")
            } finally { busyId = null }
        }
    }

    val d = data
    LazyColumn(Modifier.padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            CardBox {
                if (error.isNotEmpty()) {
                    Text(error, color = LEAVE_RED)
                    TextButton(onClick = { scope.launch { reload() } }) { Text("重試") }
                } else if (d == null) Text("載入中…", color = t.muted)
                else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("可用補假", color = t.muted, fontSize = 12.sp)
                            Text("${fmtNum(d.availableDays)} 天", fontSize = 28.sp,
                                fontWeight = FontWeight.Bold, color = t.text)
                        }
                        TextButton(onClick = { scope.launch { reload() } }) { Text("刷新") }
                    }
                    if (d.pendingDays > 0.001)
                        Text("另有 ${fmtNum(d.pendingDays)} 天待選擇：選補假後可用，或轉工資",
                            color = OT_ORANGE, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompStat(Modifier.weight(1f), "總餘額", d.balance)
                        CompStat(Modifier.weight(1f), "待選擇", d.pendingDays)
                        CompStat(Modifier.weight(1f), "可用", d.availableDays)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CompStat(Modifier.weight(1f), "累計賺取", d.earned)
                        CompStat(Modifier.weight(1f), "已用", d.used)
                        CompStat(Modifier.weight(1f), "轉工資", d.wageDays)
                    }
                    if (d.rules.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(d.rules, color = t.muted, fontSize = 12.sp)
                    }
                }
            }
        }
        if (d != null && d.records.isNotEmpty()) {
            item {
                Text("補假記錄（來源）", fontWeight = FontWeight.Bold, color = t.text,
                    fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
            }
            // 待選擇排最前（要處理的），其後可用/已用/轉工資/作廢，組內新→舊
            val order = mapOf("pending" to 0, "available" to 1, "used" to 2, "wage" to 3, "void" to 4)
            val sorted = d.records.sortedWith(
                compareBy<CompRecord> { order[it.status] ?: 5 }
                    .thenByDescending { it.sourceDate })
            items(sorted) { r ->
                CompRecordCard(r, busy = busyId == r.id,
                    onChoose = { choice ->
                        if (choice == "wage") confirmWage = r else choose(r, choice)
                    })
            }
        }
        if (d != null && d.uses.isNotEmpty()) {
            item {
                Text("使用歷史", fontWeight = FontWeight.Bold, color = t.text,
                    fontSize = 16.sp, modifier = Modifier.padding(top = 6.dp))
            }
            items(d.uses.sortedByDescending { it.date }) { u ->
                CompUseCard(u) { pickGen++; pickUse = u }
            }
        }
        if (d != null && d.records.isEmpty() && d.oldEntries.isNotEmpty()) {
            // 舊服務器格式兜底：只有流水 entries
            item {
                Text("歷史流水", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp)
                Text("服務器尚未提供補假溯源數據，以下為舊版流水", color = t.muted, fontSize = 12.sp)
            }
            items(d.oldEntries.reversed()) { j ->
                CardBox {
                    Row {
                        Column(Modifier.weight(1f)) {
                            Text("${j.s("date")} ${j.s("weekday")}", color = t.text,
                                fontWeight = FontWeight.SemiBold)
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
        }
        if (d != null && d.records.isEmpty() && d.uses.isEmpty() && d.oldEntries.isEmpty()) {
            item { Text("還沒有補假記錄", color = t.muted) }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }

    confirmWage?.let { r ->
        AlertDialog(
            onDismissRequest = { confirmWage = null },
            title = { Text("轉工資？") },
            text = {
                Text("${r.sourceDate} ${r.title} 的 ${fmtNum(r.remaining)} 天補假轉為工資，" +
                    "之後不能再選來源使用（可在賬本撤回回待選擇）。")
            },
            confirmButton = {
                Button(onClick = { confirmWage = null; choose(r, "wage") }) { Text("確認轉工資") }
            },
            dismissButton = {
                TextButton(onClick = { confirmWage = null }) { Text("取消") }
            }
        )
    }

    pickUse?.let { u ->
        AlertDialog(
            onDismissRequest = { if (!pickBusy) pickUse = null },
            title = { Text("改選補假來源") },
            text = {
                Column(Modifier.heightIn(max = 560.dp).verticalScroll(rememberScrollState())) {
                    key(pickGen) {
                        CompSourcePicker(
                            date = u.date, initialDeduction = u.deduction,
                            allowDeductionChange = false, busy = pickBusy, toast = toast,
                            onConfirm = { _, alloc ->
                                pickBusy = true
                                scope.launch {
                                    try {
                                        val resp = Api.writeResult("POST", "/api/comp/use",
                                            compUseBody(u.date, alloc))
                                        if (resp == null) toast("已離線保存，聯網後自動同步")
                                        else {
                                            if (resp.has("records")) applyData(resp) else reload()
                                            toast("✓ 來源已更新")
                                        }
                                        pickUse = null
                                    } catch (e: Exception) {
                                        toast("保存失敗：${e.message ?: "網絡錯誤"}")
                                    } finally { pickBusy = false }
                                }
                            },
                            onSkip = null,
                            onCancel = { pickUse = null }
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = {}
        )
    }
}

fun chooseDoneMsg(choice: String) = when (choice) {
    "leave" -> "✓ 已選補假，可在排班時選來源使用"
    "wage" -> "✓ 已轉工資"
    else -> "✓ 已撤回回待選擇"
}

@Composable
fun CompStat(mod: Modifier, label: String, value: Double) {
    val t = LocalTheme.current
    Column(mod.clip(RoundedCornerShape(12.dp)).background(t.bg)
        .border(1.dp, t.border, RoundedCornerShape(12.dp)).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text("${fmtNum(value)} 天", color = t.text, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        Text(label, color = t.muted, fontSize = 11.sp)
    }
}

@Composable
fun CompRecordCard(r: CompRecord, busy: Boolean, onChoose: (String) -> Unit) {
    val t = LocalTheme.current
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(r.title, color = t.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text("${r.sourceDate} ${compWeekday(r.sourceDate)}",
                    color = t.muted, fontSize = 12.sp)
            }
            CompStatusChip(r)
            Spacer(Modifier.width(8.dp))
            Text("+${fmtNum(r.amount)} 天", color = WORK_GREEN,
                fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        if (r.reason.isNotEmpty() && r.reason != r.title)
            Text(r.reason, color = t.muted, fontSize = 12.sp)
        if (r.note.isNotEmpty())
            Text("備註：${r.note}", color = t.muted, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        when (r.status) {
            "pending" -> Text("待選擇：選補假後可排休使用，或轉工資",
                color = OT_ORANGE, fontSize = 13.sp)
            "available", "used" -> {
                if (r.amount > 0.001) {
                    LinearProgressIndicator(
                        progress = { ((r.amount - r.remaining) / r.amount).toFloat().coerceIn(0f, 1f) },
                        color = t.accent, trackColor = t.border,
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)))
                    Spacer(Modifier.height(4.dp))
                }
                Text("剩餘 ${fmtNum(r.remaining)} / 共 ${fmtNum(r.amount)} 天",
                    color = t.text, fontSize = 13.sp)
            }
            "wage" -> Text("已轉工資 ${fmtNum(if (r.wageAmount > 0.001) r.wageAmount else r.amount)} 天" +
                if (r.wageDate.isNotEmpty()) " · ${r.wageDate} ${compWeekday(r.wageDate)}" else "",
                color = Color(0xFF2563EB), fontSize = 13.sp)
            "void" -> Text("來源日已變更，此記錄作廢", color = LEAVE_RED, fontSize = 13.sp)
        }
        // 溯源：這筆補假用在了哪些日子
        r.usedDates.sortedBy { it.first }.forEach { (date, amt) ->
            Text("→ $date ${compWeekday(date)} 使用 ${fmtNum(amt)} 天",
                color = t.muted, fontSize = 12.sp)
        }
        if (r.status == "available" && r.usedDates.isEmpty())
            Text("尚未使用", color = t.muted, fontSize = 12.sp)
        // 操作：選補假 / 轉工資 / 撤回（回待選擇）
        val canWage = r.status == "pending" ||
            (r.status == "available" && r.usedDates.isEmpty())
        val canWithdraw = r.status == "wage" ||
            (r.status == "available" && r.usedDates.isEmpty())
        if (r.status == "pending" || canWage || canWithdraw) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (r.status == "pending")
                    Button(onClick = { onChoose("leave") }, enabled = !busy,
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text(if (busy) "處理中…" else "選補假")
                    }
                if (canWage)
                    OutlinedButton(onClick = { onChoose("wage") }, enabled = !busy,
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text("轉工資")
                    }
                if (canWithdraw)
                    OutlinedButton(onClick = { onChoose("pending") }, enabled = !busy,
                        modifier = Modifier.weight(1f), shape = RoundedCornerShape(10.dp)) {
                        Text(if (r.status == "wage") "撤回轉工資" else "撤回待選")
                    }
            }
        } else if (r.partial) {
            Spacer(Modifier.height(4.dp))
            Text("已部分使用，剩餘 ${fmtNum(r.remaining)} 天可繼續選來源使用",
                color = t.muted, fontSize = 12.sp)
        }
    }
}

@Composable
fun CompUseCard(u: CompUse, onReselect: () -> Unit) {
    val t = LocalTheme.current
    val diff = u.deduction - u.allocated
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${u.date} ${compWeekday(u.date)}", color = t.text,
                    fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text("補假扣 ${fmtNum(u.deduction)} 天 · 已分配 ${fmtNum(u.allocated)} 天",
                    color = t.muted, fontSize = 12.sp)
            }
            if (diff > 0.001)
                Box(Modifier.clip(RoundedCornerShape(99.dp))
                    .background(OT_ORANGE.copy(alpha = 0.14f))
                    .padding(horizontal = 9.dp, vertical = 3.dp)) {
                    Text("未分配 ${fmtNum(diff)} 天", color = OT_ORANGE,
                        fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            else if (diff < -0.001)
                Box(Modifier.clip(RoundedCornerShape(99.dp))
                    .background(LEAVE_RED.copy(alpha = 0.12f))
                    .padding(horizontal = 9.dp, vertical = 3.dp)) {
                    Text("超分配 ${fmtNum(-diff)} 天", color = LEAVE_RED,
                        fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
        }
        // 溯源：這天補假來自哪些來源
        if (u.allocations.isEmpty())
            Text("尚未選來源", color = OT_ORANGE, fontSize = 12.sp)
        u.allocations.forEach { a ->
            Text("← 來自 ${a.sourceDate} ${a.sourceName} ${fmtNum(a.amount)} 天",
                color = t.muted, fontSize = 12.sp)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onReselect, modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(10.dp)) {
            Text(if (u.allocations.isEmpty()) "選來源" else "改選來源")
        }
    }
}

/**
 * 選補假來源：多選記錄湊滿扣減天數（0.5 步進）。
 * 自己載入 /api/comp；已有分配（uses 中同日）預選；待選擇記錄可即場選補假後加入。
 * onSkip 非空時提供「先保存，稍後再選來源」（日期面板用）。
 */
@Composable
fun CompSourcePicker(
    date: String, initialDeduction: Double, allowDeductionChange: Boolean,
    busy: Boolean, toast: (String) -> Unit,
    onConfirm: (Double, List<Pair<Long, Double>>) -> Unit,
    onSkip: ((Double) -> Unit)?,
    onCancel: () -> Unit
) {
    val t = LocalTheme.current
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<CompData?>(null) }
    var loadError by remember { mutableStateOf("") }
    var target by remember { mutableStateOf(initialDeduction) }
    var selection by remember { mutableStateOf<Map<Long, Double>>(emptyMap()) }
    var initialized by remember { mutableStateOf(false) }
    var choosingId by remember { mutableStateOf<Long?>(null) }

    suspend fun reload() {
        try {
            val r = Api.call("GET", "/api/comp")
            Store.cachePut("/api/comp", r.toString())
            data = CompData.from(r); loadError = ""
        } catch (e: OfflineException) {
            runCatching { data = CompData.from(Api.getCached("/api/comp").first) }
                .onFailure { loadError = "離線且無緩存，無法選來源" }
        } catch (e: Exception) {
            loadError = e.message ?: "載入補假賬本失敗"
        }
        // 首次載入：預選這天已有分配，扣減以 uses 為準
        val d = data
        if (d != null && !initialized) {
            initialized = true
            d.uses.firstOrNull { it.date == date }?.let { u ->
                target = u.deduction
                selection = u.allocations.associate { it.recordId to it.amount }
            }
        }
    }
    LaunchedEffect(Unit) { reload() }

    val d = data
    val currentAlloc = d?.uses?.firstOrNull { it.date == date }
        ?.allocations?.associate { it.recordId to it.amount } ?: emptyMap()
    // 可選池：可用且有剩餘，或已分配給這天（容量=剩餘+已分配，改選時不自我擠佔）
    fun capacity(r: CompRecord) = r.remaining + (currentAlloc[r.id] ?: 0.0)
    val pool = d?.records?.filter {
        (it.status == "available" && capacity(it) > 0.001) || it.id in currentAlloc
    }?.sortedBy { it.sourceDate } ?: emptyList()
    val pending = d?.records?.filter { it.status == "pending" }
        ?.sortedBy { it.sourceDate } ?: emptyList()
    val total = selection.values.sum()
    val diff = target - total
    val overCap = pool.any { (selection[it.id] ?: 0.0) > capacity(it) + 0.001 }
    val valid = d != null && kotlin.math.abs(diff) < 0.001 && !overCap && selection.isNotEmpty()
    val poolCapacity = pool.sumOf { capacity(it) }

    fun floorHalf(v: Double) = floor(v * 2 + 0.001) / 2.0
    fun toggle(r: CompRecord) {
        selection = if (r.id in selection) selection - r.id
        else {
            val need = target - total
            val amt = floorHalf(minOf(capacity(r), if (need > 0.001) need else 0.5))
            if (amt >= 0.5) selection + (r.id to amt) else selection
        }
    }
    fun step(r: CompRecord, delta: Double) {
        val cur = selection[r.id] ?: return
        val maxAmt = minOf(capacity(r), maxOf(target, 0.5))
        val next = (cur + delta).coerceIn(0.5, maxOf(0.5, floorHalf(maxAmt)))
        selection = selection + (r.id to next)
    }
    fun autoFill() {
        var need = target
        val sel = mutableMapOf<Long, Double>()
        for (r in pool) {
            if (need <= 0.001) break
            val amt = floorHalf(minOf(capacity(r), need))
            if (amt >= 0.5) { sel[r.id] = amt; need -= amt }
        }
        selection = sel
    }
    fun choosePending(r: CompRecord) {
        choosingId = r.id
        scope.launch {
            try {
                val resp = Api.writeResult("POST", "/api/comp/records/${r.id}/choose",
                    JsonObject().apply { addProperty("choice", "leave") })
                if (resp == null) toast("已離線保存，聯網後自動同步")
                else {
                    if (resp.has("records")) data = CompData.from(resp) else reload()
                    // 選補假後自動加入湊數（還差多少拿多少）
                    val need = target - selection.values.sum()
                    val amt = floorHalf(minOf(r.remaining, need))
                    if (amt >= 0.5) selection = selection + (r.id to amt)
                    toast("✓ 已選補假")
                }
            } catch (e: Exception) {
                toast("操作失敗：${e.message ?: "網絡錯誤"}")
            } finally { choosingId = null }
        }
    }

    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(t.surface)
            .border(1.dp, t.accent, RoundedCornerShape(14.dp)).padding(14.dp)
    ) {
        Text("選補假來源", fontWeight = FontWeight.Bold, color = t.text, fontSize = 16.sp)
        Text("$date ${compWeekday(date)} · 多選來源湊滿扣減天數（半天步進）",
            color = t.muted, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        if (allowDeductionChange) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("請假扣減", color = t.text, modifier = Modifier.weight(1f))
                listOf(1.0 to "全天 1天", 0.5 to "半天 0.5天").forEach { (v, label) ->
                    FilterChip(selected = target == v, onClick = { target = v },
                        label = { Text(label) }, modifier = Modifier.padding(start = 6.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        when {
            loadError.isNotEmpty() -> {
                Text(loadError, color = LEAVE_RED, fontSize = 13.sp)
                TextButton(onClick = { scope.launch { reload() } }) { Text("重試") }
            }
            d == null -> Text("載入補假賬本…", color = t.muted)
            else -> {
                if (pool.isEmpty() && pending.isEmpty())
                    Text("沒有可用補假來源（餘額不足或尚未賺取）",
                        color = OT_ORANGE, fontSize = 13.sp)
                pool.forEach { r ->
                    val selAmt = selection[r.id]
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .background(if (selAmt != null) t.accent.copy(alpha = 0.10f) else t.bg)
                            .clickable(enabled = !busy) { toggle(r) }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(checked = selAmt != null,
                            onCheckedChange = { if (!busy) toggle(r) })
                        Column(Modifier.weight(1f)) {
                            Text(r.title, color = t.text, fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp)
                            Text("${r.sourceDate} ${compWeekday(r.sourceDate)} · " +
                                "可用 ${fmtNum(capacity(r))} 天" +
                                if (r.id in currentAlloc) "（含已分配 ${fmtNum(currentAlloc[r.id] ?: 0.0)}）" else "",
                                color = t.muted, fontSize = 12.sp)
                        }
                        if (selAmt != null) {
                            OutlinedButton(onClick = { step(r, -0.5) }, enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                                Text("−")
                            }
                            Text("${fmtNum(selAmt)}天", Modifier.padding(horizontal = 6.dp),
                                color = t.text, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            OutlinedButton(onClick = { step(r, 0.5) }, enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                                Text("+")
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
                if (pending.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text("待選擇（先選補假才能用）", color = OT_ORANGE,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    pending.forEach { r ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(r.title, color = t.text, fontSize = 14.sp)
                                Text("${r.sourceDate} ${compWeekday(r.sourceDate)} · ${fmtNum(r.remaining)} 天",
                                    color = t.muted, fontSize = 12.sp)
                            }
                            Button(onClick = { choosePending(r) },
                                enabled = !busy && choosingId == null,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
                                Text(if (choosingId == r.id) "處理中…" else "選補假")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        when {
                            overCap -> "有來源超出可用天數，請調整"
                            kotlin.math.abs(diff) < 0.001 -> "已湊滿 ${fmtNum(target)} 天 ✓"
                            diff > 0 -> "已選 ${fmtNum(total)} / 需 ${fmtNum(target)} 天，還差 ${fmtNum(diff)} 天"
                            else -> "已選 ${fmtNum(total)} / 需 ${fmtNum(target)} 天，超出 ${fmtNum(-diff)} 天"
                        },
                        color = if (valid) Color(0xFF047857) else OT_ORANGE,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f))
                    if (pool.isNotEmpty())
                        TextButton(onClick = { autoFill() }, enabled = !busy) { Text("自動湊齊") }
                }
                if (poolCapacity + 0.001 < target)
                    Text("可用來源共 ${fmtNum(poolCapacity)} 天，不足湊滿 ${fmtNum(target)} 天" +
                        if (onSkip != null) "，可先保存補假日，之後在賬本選來源" else "",
                        color = LEAVE_RED, fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                onConfirm(target, selection.entries
                    .sortedBy { it.key }.map { it.key to it.value })
            },
            enabled = valid && !busy,
            modifier = Modifier.fillMaxWidth().height(46.dp), shape = RoundedCornerShape(12.dp)
        ) { Text(if (busy) "保存中…" else "確認使用補假（${fmtNum(total)} 天）") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onSkip != null)
                OutlinedButton(onClick = { onSkip(target) }, enabled = !busy,
                    modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                    Text("先保存，稍後選來源")
                }
            OutlinedButton(onClick = onCancel, enabled = !busy,
                modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp)) {
                Text("取消")
            }
        }
    }
}
