package work.macau.shift

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.gson.JsonObject
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.YearMonth
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// ---------- 本地識別（ML Kit 中文離線 OCR，圖片不離開手機） ----------
// 解析規則移植自網站 ocrParse.js / holidayParse.js 的基礎格式：
// 班表：週列表（表頭日期範圍+星期序列推日期、逐日期錨點切段）、時間範圍、
//       系統關鍵詞、賭桌部假期代碼；假期表：英文 MH/Bank 行、中文分段+中文數字日期。
// 本地識別不到時由 UI 提示切換 AI 模式。

suspend fun localOcrText(ctx: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: throw Exception("讀不到所選圖片，請換一張")
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2400) sample *= 2
    val bmp: Bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample })
        ?: throw Exception("圖片格式無法解析，請換一張（JPG/PNG）")
    val recognizer = TextRecognition.getClient(
        ChineseTextRecognizerOptions.Builder().build())
    try {
        suspendCancellableCoroutine { cont ->
            recognizer.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { cont.resume(it.text) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
    } finally {
        runCatching { recognizer.close() }
        runCatching { bmp.recycle() }
    }
}

private val LEAVE_CODES: Map<String, Pair<String, String?>> = linkedMapOf(
    "RDO" to ("週假" to "RDO"), "AL" to ("年假" to "AL"),
    "NHOL" to ("公眾假期休假" to "PH"), "BL" to ("恩恤假" to null),
    "MATERN" to ("產假" to null), "ML" to ("婚假" to null),
    "PAT" to ("待產假" to null), "SICKH" to ("住院假" to null),
    "SL" to ("病假" to "SL"), "NOSHOW" to ("缺勤" to null),
    "LWOP" to ("無薪假" to null), "TRNA" to ("培訓" to null),
    "OA" to ("其他的工作分配" to null), "NPML" to ("無薪產假" to null),
    "NPPL" to ("無薪待產假" to null),
    "CL-CPH" to ("補假（公司特別批准公眾假上班）" to "COMP"),
    "CL-SPH" to ("補假（法定強制假上班）" to "COMP"),
    "CL-SL" to ("未使用病假之補償休假" to "COMP"),
    "CL-OT" to ("補假（連續2個工作日加班）" to "COMP"),
    "CL-WDO" to ("補假（非工作時間參加活動）" to "COMP"),
    "CL-TYP" to ("颱風超時工作補假" to "COMP"),
    "TYPNW" to ("颱風豁免上班" to null),
    "RDOSUB" to ("週假與強制假重疊補償" to "COMP"),
    "CRDO" to ("調動週假" to null), "REST" to ("休息日" to null),
    "REWARD" to ("獎勵假" to null), "NPRDO" to ("無薪週假" to null),
    "NPWRL" to ("工傷休假" to null), "SPL" to ("特別休假" to null)
)
private val SYSTEM_LABEL = mapOf("RDO" to "RDO", "AL" to "AL", "SL" to "SL",
    "COMP" to "補假", "PH" to "公假")

private fun leaveCodeRe(code: String): Regex {
    val body = code.map { ch ->
        when (ch) { '-' -> "[-_ ]?"; 'O' -> "[O0]"; else -> ch.toString() }
    }.joinToString("")
    return Regex("(?<![A-Za-z0-9])$body(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
}
private val LEAVE_CODE_RES = LEAVE_CODES.keys.sortedByDescending { it.length }
    .map { it to leaveCodeRe(it) }

private fun normalizeOcr(raw: String): String {
    var t = raw.map { c ->
        if (c.code in 0xFF01..0xFF5E) (c.code - 0xFEE0).toChar() else c
    }.joinToString("").replace('　', ' ')
    t = Regex("[0-9Oo:]{3,}").replace(t) { m ->
        if (m.value.any { it.isDigit() }) m.value.replace('O', '0').replace('o', '0')
        else m.value
    }
    return t
}

private data class Found(val label: String, val systemCode: String = "",
    val startTime: String = "", val endTime: String = "",
    val leaveCode: String = "", val leaveDesc: String = "",
    val noteAppend: String = "", val unknownLeave: Boolean = false)

private fun pad2(n: Int) = n.toString().padStart(2, '0')
private fun timeLabel(sh: Int, sm: Int, eh: Int, em: Int): String {
    val a = if (sm == 0) "$sh" else "$sh:${pad2(sm)}"
    val b = if (em == 0) "$eh" else "$eh:${pad2(em)}"
    return "$a-$b"
}

private fun findShiftIn(segment: String): Found? {
    Regex("""(\d{1,2})\s*[:：]\s*(\d{2})\s*(?:至|到|~|—|–|-)\s*(\d{1,2})\s*[:：]\s*(\d{2})""")
        .find(segment)?.let { m ->
            val (sh, sm, eh, em) = m.groupValues.drop(1).map { it.toInt() }
            if (sh <= 23 && eh <= 23 && sm <= 59 && em <= 59)
                return Found(timeLabel(sh, sm, eh, em),
                    startTime = "${pad2(sh)}:${pad2(sm)}", endTime = "${pad2(eh)}:${pad2(em)}")
        }
    for ((code, re) in LEAVE_CODE_RES) {
        if (re.containsMatchIn(segment)) {
            val (desc, mapped) = LEAVE_CODES[code]!!
            return if (mapped != null) Found(SYSTEM_LABEL[mapped]!!, systemCode = mapped,
                leaveCode = code, leaveDesc = desc,
                noteAppend = if (mapped == "COMP") code else "")
            else Found(code, leaveCode = code, leaveDesc = desc, unknownLeave = true)
        }
    }
    val keywords = listOf(
        Regex("休息日|例假") to "RDO", Regex("年假") to "AL",
        Regex("病假") to "SL", Regex("補假|补假") to "COMP",
        Regex("公假|公眾假期|公众假期") to "PH")
    for ((re, code) in keywords)
        if (re.containsMatchIn(segment)) return Found(SYSTEM_LABEL[code]!!, systemCode = code)
    Regex("""(?<![\d/-])(\d{1,2})\s*[-~]\s*(\d{1,2})(?![\d/-])""").find(segment)?.let { m ->
        val sh = m.groupValues[1].toInt(); val eh = m.groupValues[2].toInt()
        if (sh <= 23 && eh <= 23)
            return Found("$sh-$eh", startTime = "${pad2(sh)}:00", endTime = "${pad2(eh)}:00")
    }
    return null
}

private fun matchItemJson(date: String, f: Found, shifts: List<Shift>): JsonObject =
    JsonObject().apply {
        addProperty("date", date); addProperty("label", f.label)
        when {
            f.systemCode.isNotEmpty() -> {
                addProperty("match", "system"); addProperty("systemCode", f.systemCode)
                addProperty("leaveCode", f.leaveCode); addProperty("leaveDesc", f.leaveDesc)
                addProperty("noteAppend", f.noteAppend)
            }
            f.unknownLeave -> {
                val hit = shifts.firstOrNull {
                    it.kind == "leave" && it.label.uppercase() == f.leaveCode }
                if (hit != null) {
                    addProperty("match", "shift"); addProperty("shiftId", hit.id)
                    addProperty("label", hit.label)
                    addProperty("leaveCode", f.leaveCode); addProperty("leaveDesc", f.leaveDesc)
                } else {
                    addProperty("match", "unknown-leave")
                    addProperty("leaveCode", f.leaveCode); addProperty("leaveDesc", f.leaveDesc)
                    addProperty("action", ""); addProperty("mapTo", "COMP")
                }
            }
            else -> {
                val hit = shifts.firstOrNull {
                    it.label == f.label ||
                        (f.startTime.isNotEmpty() && it.start == f.startTime && it.end == f.endTime)
                }
                if (hit != null) {
                    addProperty("match", "shift"); addProperty("shiftId", hit.id)
                    addProperty("label", hit.label)
                } else {
                    addProperty("match", "new")
                    addProperty("startTime", f.startTime); addProperty("endTime", f.endTime)
                }
            }
        }
    }

/** 本地解析班表文本 -> 預覽條目 JSON（形狀同 AI 接口 items） */
fun parseRosterLocal(rawText: String, shifts: List<Shift>, fallback: YearMonth): List<JsonObject> {
    val text = normalizeOcr(rawText)
    var baseYear = fallback.year
    var baseMonth: Int? = fallback.monthValue
    // 表頭日期範圍
    val rangeRe = Regex("""(?:由\s*)?(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*[日晶曰]\s*(?:至|到|~|-)\s*(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*[日晶曰]""")
    data class Range(val start: LocalDate, val end: LocalDate)
    val ranges = mutableListOf<Range>()
    for (m in rangeRe.findAll(text)) {
        val sm = m.groupValues[2].toInt(); val sd = m.groupValues[3].toInt()
        val em = m.groupValues[5].toInt(); val ed = m.groupValues[6].toInt()
        var sy = m.groupValues[1].toIntOrNull(); var ey = m.groupValues[4].toIntOrNull()
        if (sy != null && ey == null) ey = if (em < sm) sy + 1 else sy
        if (sy == null && ey != null) sy = if (sm > em) ey - 1 else ey
        if (sy == null || ey == null) continue
        val start = runCatching { LocalDate.of(sy, sm, sd) }.getOrNull() ?: continue
        val end = runCatching { LocalDate.of(ey, em, ed) }.getOrNull() ?: continue
        val days = end.toEpochDay() - start.toEpochDay() + 1
        if (days in 1..62) ranges += Range(start, end)
    }
    var body = text
    if (ranges.isNotEmpty()) {
        body = rangeRe.replace(text, " ")
        baseYear = ranges[0].start.year; baseMonth = ranges[0].start.monthValue
    } else {
        Regex("""(\d{4})\s*年\s*(\d{1,2})\s*月(?!\s*\d+\s*日)""").find(text)?.let {
            baseYear = it.groupValues[1].toInt(); baseMonth = it.groupValues[2].toInt()
        }
    }
    val items = mutableListOf<JsonObject>()
    val seen = mutableSetOf<String>()
    fun push(date: LocalDate, f: Found?) {
        if (f == null || !seen.add(date.toString())) return
        items += matchItemJson(date.toString(), f, shifts)
    }
    fun inRangeDate(mo: Int, d: Int): LocalDate? {
        for (r in ranges) {
            var cur = r.start
            while (!cur.isAfter(r.end)) {
                if (cur.monthValue == mo && cur.dayOfMonth == d) return cur
                cur = cur.plusDays(1)
            }
        }
        return null
    }
    // 週列表：星期序列推日期
    val wdMap = mapOf('日' to 0, '天' to 0, '一' to 1, '二' to 2,
        '三' to 3, '四' to 4, '五' to 5, '六' to 6)
    val parts = Regex("""星期\s*([一二三四五六日天])""").split(body)
    val wdChars = Regex("""星期\s*([一二三四五六日天])""").findAll(body)
        .map { wdMap[it.groupValues[1][0]]!! }.toList()
    val segs = wdChars.indices.map { i -> wdChars[i] to (parts.getOrNull(i + 1) ?: "") }
    if (ranges.size == 1) {
        val r = ranges[0]
        val days = (r.end.toEpochDay() - r.start.toEpochDay() + 1).toInt()
        val startWd = r.start.dayOfWeek.value % 7
        if (days in 2..31 && segs.size == days && segs[0].first == startWd &&
            segs.indices.all { segs[it].first == (startWd + it) % 7 }) {
            segs.forEachIndexed { i, s -> push(r.start.plusDays(i.toLong()), findShiftIn(s.second)) }
            if (items.isNotEmpty()) return items.sortedBy { it.s("date") }
        }
    }
    if (segs.size in 2..31 &&
        segs.indices.all { it == 0 || segs[it].first == (segs[it - 1].first + 1) % 7 }) {
        var anchorIdx = -1; var anchorDate: LocalDate? = null
        for ((i, sg) in segs.withIndex()) {
            if (anchorIdx >= 0) break
            val m = Regex("""(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*[日晶曰]""")
                .find(sg.second) ?: continue
            val mo = m.groupValues[2].toInt(); val d = m.groupValues[3].toInt()
            val inR = inRangeDate(mo, d)
            if (inR != null) { anchorIdx = i; anchorDate = inR; break }
            var y = m.groupValues[1].toIntOrNull() ?: baseYear
            if (m.groupValues[1].isEmpty() && baseMonth != null &&
                mo < baseMonth!! && baseMonth!! - mo >= 6) y++
            runCatching { LocalDate.of(y, mo, d) }.getOrNull()?.let {
                anchorIdx = i; anchorDate = it
            }
        }
        if (anchorIdx >= 0 && anchorDate != null) {
            val start = anchorDate!!.minusDays(anchorIdx.toLong())
            if (start.dayOfWeek.value % 7 == segs[0].first) {
                segs.forEachIndexed { i, s -> push(start.plusDays(i.toLong()), findShiftIn(s.second)) }
                if (items.isNotEmpty()) return items.sortedBy { it.s("date") }
            }
        }
    }
    // 逐日期錨點切段
    val dateRe = Regex("""(?:(\d{4})\s*年\s*)?(\d{1,2})\s*月\s*(\d{1,2})\s*[日晶曰]|(\d{4})[-/](\d{1,2})[-/](\d{1,2})""")
    val anchors = dateRe.findAll(body).toList()
    var curYear = baseYear; var prevMonth = baseMonth; var wrapped = false
    anchors.forEachIndexed { i, m ->
        val y = m.groupValues[1].toIntOrNull() ?: m.groupValues[4].toIntOrNull()
        val mo = (m.groupValues[2].ifEmpty { m.groupValues[5] }).toInt()
        val d = (m.groupValues[3].ifEmpty { m.groupValues[6] }).toInt()
        val date: LocalDate? = when {
            y != null -> { curYear = y; wrapped = false
                runCatching { LocalDate.of(y, mo, d) }.getOrNull() }
            inRangeDate(mo, d) != null -> inRangeDate(mo, d)
            else -> {
                if (prevMonth != null && mo < prevMonth!! &&
                    prevMonth!! - mo >= 6 && !wrapped) { curYear++; wrapped = true }
                runCatching { LocalDate.of(curYear, mo, d) }.getOrNull()
            }
        }
        prevMonth = mo
        if (date == null) return@forEachIndexed
        val segEnd = anchors.getOrNull(i + 1)?.range?.first ?: body.length
        push(date, findShiftIn(body.substring(m.range.last + 1, segEnd)))
    }
    return items.sortedBy { it.s("date") }
}

// ---------- 假期表本地解析 ----------
private val CN_NUM = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '兩' to 2,
    '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
private fun cnNumber(s: String): Int? {
    val t = s.replace("廿", "二十").replace("卅", "三十")
    t.toIntOrNull()?.let { return it }
    val i = t.indexOf('十')
    if (i < 0) return if (t.length == 1) CN_NUM[t[0]] else null
    val tens = if (i == 0) 1 else CN_NUM[t[i - 1]] ?: return null
    val ones = if (i == t.length - 1) 0 else CN_NUM[t[i + 1]] ?: return null
    return tens * 10 + ones
}
private val MONTHS_EN = mapOf("jan" to 1, "feb" to 2, "mar" to 3, "apr" to 4,
    "may" to 5, "jun" to 6, "jul" to 7, "aug" to 8, "sep" to 9, "sept" to 9,
    "oct" to 10, "nov" to 11, "dec" to 12)
private val WEEKDAYS_EN = mapOf("sunday" to 0, "monday" to 1, "tuesday" to 2,
    "wednesday" to 3, "thursday" to 4, "friday" to 5, "saturday" to 6)

private fun cleanHolName(s: String): String = s
    .replace(Regex("""[|｜\[\]「」=＝*_~^]+"""), " ")
    .replace(Regex("""\b(MH|BH|Bank)\b""", RegexOption.IGNORE_CASE), " ")
    .replace(Regex("""\s+"""), " ")
    .trim(' ', '-', '–', '—', ':', '：', ',', '，', '.', '。', '·')

/** 本地解析假期表文本 -> 預覽條目 JSON（形狀同 AI 接口 items） */
fun parseHolidaysLocal(rawText: String, fallbackYear: Int): List<JsonObject> {
    val text = normalizeOcr(rawText)
    var year = fallbackYear
    var kind = ""
    val out = mutableListOf<JsonObject>()
    val seen = mutableSetOf<String>()
    for (rawLine in text.lines()) {
        val line = rawLine.trim()
        if (line.length < 3) continue
        if (Regex("總計|总计|政策|重疊|重叠|SPH").containsMatchIn(line)) continue
        Regex("""\b(20\d{2})\b""").find(line)?.let {
            if (Regex("假期|假日|Holidays|年度", RegexOption.IGNORE_CASE).containsMatchIn(line))
                year = it.groupValues[1].toInt()
        }
        val compact = line.replace(Regex("""\s+"""), "")
        if (compact.length <= 30 && !Regex("[=＝]|重疊|重叠|政策|總計|总计").containsMatchIn(compact)) {
            val sk = when {
                Regex("強制|强制|Mandatory", RegexOption.IGNORE_CASE).containsMatchIn(compact) &&
                    compact.contains('假') -> "MH"
                Regex("公司.*假").containsMatchIn(compact) -> "COMPANY"
                Regex("銀行假|银行假|Bank\\s*Holidays", RegexOption.IGNORE_CASE)
                    .containsMatchIn(compact) -> "BANK"
                else -> ""
            }
            if (sk.isNotEmpty()) { kind = sk; continue }
        }
        var weekday = -1
        Regex("""\b(Sunday|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday)\b""",
            RegexOption.IGNORE_CASE).find(line)?.let {
            weekday = WEEKDAYS_EN[it.groupValues[1].lowercase()] ?: -1
        }
        Regex("""星期\s*([一二三四五六日天])""").find(line)?.let {
            weekday = "日一二三四五六".indexOf(
                if (it.groupValues[1] == "天") '日' else it.groupValues[1][0])
        }
        var lineKind = ""
        Regex("""^[\s|｜\[「【]*(MH|BH|Bank)\b""", RegexOption.IGNORE_CASE)
            .find(line)?.let {
                lineKind = if (it.groupValues[1].uppercase() == "MH") "MH" else "BANK"
            }
        var date: LocalDate? = null
        var namePart = ""
        // 英文日期 Jan 01,2026
        Regex("""\b([A-Za-z]{2,9})\.?\s*(\d{1,2})\s*[,.]?\s*(20\d{2})\b""")
            .find(line)?.let { m ->
                val mon = MONTHS_EN[m.groupValues[1].lowercase().take(4)]
                    ?: MONTHS_EN[m.groupValues[1].lowercase().take(3)]
                if (mon != null) {
                    date = runCatching { LocalDate.of(
                        m.groupValues[3].toInt(), mon, m.groupValues[2].toInt()) }.getOrNull()
                    if (date != null) namePart = line.substring(m.range.last + 1)
                }
            }
        // ISO / 阿拉伯年月日
        if (date == null) Regex("""(20\d{2})[-/.年]\s*(\d{1,2})[-/.月]\s*(\d{1,2})\s*日?""")
            .find(line)?.let { m ->
                date = runCatching { LocalDate.of(m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
                if (date != null) namePart = line.replace(m.value, " ")
            }
        // 中文數字日期 十二月二十五日（名稱在前）
        if (date == null) {
            val norm = line.replace(Regex("""\s+"""), "")
            Regex("""([十上+][一二]|[一二三四五六七八九十上+])月([二三廿卅][十上+][一二三四五六七八九人]?|[十上+][一二三四五六七八九人]?|[一二三四五六七八九人])[日晶曰]""")
                .find(norm)?.let { m ->
                    val fix = { s: String -> s.replace(Regex("[上+]"), "十").replace('人', '八') }
                    val mo = cnNumber(fix(m.groupValues[1]))
                    val d = cnNumber(fix(m.groupValues[2]))
                    if (mo != null && d != null) {
                        date = runCatching { LocalDate.of(year, mo, d) }.getOrNull()
                        if (date != null) namePart = norm.substring(0, m.range.first)
                    }
                }
        }
        // 阿拉伯月日 1月1日
        if (date == null) Regex("""(?:^|\s)(\d{1,2})\s*月\s*(\d{1,2})\s*日""")
            .find(line)?.let { m ->
                date = runCatching { LocalDate.of(year,
                    m.groupValues[1].toInt(), m.groupValues[2].toInt()) }.getOrNull()
                if (date != null) namePart = line.replace(m.value, " ")
            }
        val dt = date ?: continue
        var name = cleanHolName(namePart)
        if (!Regex("[A-Za-z]{3}").containsMatchIn(namePart)) name = name.replace(" ", "")
        name = name.replace(Regex("""星期[一二三四五六日天]$""")) { m ->
            if ((name.startsWith("復活節") || name.startsWith("复活节")) &&
                name.dropLast(m.value.length).endsWith(m.value)) m.value else ""
        }
        if (name.isEmpty() || !seen.add(dt.toString())) continue
        val suspect = weekday >= 0 && weekday != dt.dayOfWeek.value % 7
        out += JsonObject().apply {
            addProperty("date", dt.toString()); addProperty("name", name)
            addProperty("kind", lineKind.ifEmpty { kind.ifEmpty { "BANK" } })
            addProperty("suspect", suspect)
            addProperty("reason", if (suspect) "星期與日期不符，請核對" else "")
        }
    }
    return out.sortedBy { it.s("date") }
}
