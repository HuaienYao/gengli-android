package work.macau.shift

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import com.google.gson.JsonObject
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.Text as MlText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.time.LocalDate
import java.time.YearMonth
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---------- 本地識別（ML Kit 中文離線 OCR，圖片不離開手機） ----------
// 解析規則移植自網站 ocrParse.js / holidayParse.js + App.vue（imagePieces /
// calendarPillItems / mergeImportItems，真圖驗證口徑）：
// 預處理 EXIF 校正/縮放/增強/銳化 → 寬圖灰底欄溝分欄 → 整頁解析 →
// <14 條時 MyDuty 月曆詞位置聚類定格 + 逐格彩色膠囊反色 OCR →
// 仍少時灰度對比第二路取多者。失敗分型並保留 OCR 原文供 UI 診斷。

enum class OcrFailKind { READ_IMAGE, DECODE_IMAGE, ENGINE, NO_TEXT, NO_DATE, CALENDAR_PILL, HOLIDAY_NO_DATE }

class LocalOcrException(val kind: OcrFailKind, message: String, cause: Throwable? = null) :
    Exception(message, cause)

/** 一張圖的本地識別結果：條目 + OCR 原文（診斷用）+ 0 條目時的具體原因 */
data class LocalImportResult(
    val items: List<JsonObject>,
    val rawText: String,
    val note: String = ""
)

/** 把真實異常（類名 + MlKit 錯誤碼 + 訊息 + cause 鏈）格式化給 UI 顯示，不吞錯 */
fun describeOcrError(e: Throwable): String {
    val parts = mutableListOf<String>()
    var cur: Throwable? = e
    var depth = 0
    while (cur != null && depth < 4) {
        val code = if (cur is MlKitException) " code=${cur.errorCode}" else ""
        val msg = cur.message?.takeIf { it.isNotBlank() } ?: "(無訊息)"
        parts += "${cur.javaClass.simpleName}$code: $msg"
        cur = cur.cause?.takeIf { it !== cur }
        depth++
    }
    val hint = when ((e as? MlKitException)?.errorCode) {
        MlKitException.UNAVAILABLE ->
            "（模型/引擎未就緒：bundled 模型應隨包提供，若反覆出現可能是系統限制了 ML Kit 初始化，建議重啟 App 再試或轉 AI）"
        MlKitException.INTERNAL ->
            "（ML Kit 內部錯誤：可能是模型初始化或原生庫問題，建議重啟 App 再試或轉 AI）"
        MlKitException.INVALID_ARGUMENT -> "（圖片尺寸/格式不被接受，建議換一張或先截圖再選）"
        else -> ""
    }
    return parts.joinToString(" ← ") + hint
}

// ---------- Bitmap 生命週期 ----------
private class BmpBag {
    private val list = mutableListOf<Bitmap>()
    fun track(b: Bitmap): Bitmap { if (list.none { it === b }) list += b; return b }
    fun recycleAll() {
        for (b in list) runCatching { if (!b.isRecycled) b.recycle() }
        list.clear()
    }
}

// ---------- 讀圖 + EXIF 校正 + 尺寸控制 ----------
private fun loadBaseBitmap(ctx: Context, uri: Uri, bag: BmpBag): Bitmap {
    val bytes = try {
        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    } catch (e: Exception) {
        throw LocalOcrException(OcrFailKind.READ_IMAGE,
            "讀不到所選圖片（${describeOcrError(e)}）。圖片可能已被刪除或授權失效，請重新選圖", e)
    } ?: throw LocalOcrException(OcrFailKind.READ_IMAGE,
        "讀不到所選圖片（openInputStream 返回空）。請重新選圖，或先把圖片存到相冊再選")
    if (bytes.isEmpty()) throw LocalOcrException(OcrFailKind.READ_IMAGE,
        "所選圖片是空文件（0 字節），請換一張")
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
        throw LocalOcrException(OcrFailKind.DECODE_IMAGE,
            "圖片格式無法解析（${bounds.outMimeType ?: "未知格式"}，${bytes.size} 字節），請換 JPG/PNG 截圖")
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / sample > 3200 ||
        (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > 12_000_000L) sample *= 2
    var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
        BitmapFactory.Options().apply { inSampleSize = sample })
        ?: throw LocalOcrException(OcrFailKind.DECODE_IMAGE,
            "圖片解碼失敗（${bounds.outWidth}×${bounds.outHeight}），請換一張 JPG/PNG")
    bag.track(bmp)
    // EXIF 旋轉/翻轉校正（截圖通常無 EXIF，拍照圖需要）
    val orientation = runCatching {
        ExifInterface(ByteArrayInputStream(bytes))
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
    }
    if (!matrix.isIdentity) {
        val rotated = runCatching {
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        }.getOrNull()
        if (rotated != null && rotated !== bmp) { bag.track(rotated); bmp = rotated }
    }
    return bmp
}

/** 長邊向 ~2000 靠：小圖放大（上限 2.5 倍），大圖縮到 2600 以內 */
private fun scaleToward(src: Bitmap, bag: BmpBag): Bitmap {
    val longEdge = max(src.width, src.height)
    val scale = when {
        longEdge < 2000 -> min(2.5f, 2000f / longEdge)
        longEdge > 2600 -> 2600f / longEdge
        else -> 1f
    }
    if (scale == 1f) return src
    val out = Bitmap.createScaledBitmap(src,
        max(1, (src.width * scale).roundToInt()),
        max(1, (src.height * scale).roundToInt()), true)
    return bag.track(out)
}

private fun contrastMatrix(c: Float): ColorMatrix {
    val t = (1f - c) * 127.5f
    return ColorMatrix(floatArrayOf(
        c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f))
}

/** 增強：彩色（飽和+對比，膠囊提取仍可用）或灰度+強對比（第二路） */
private fun enhance(src: Bitmap, gray: Boolean, bag: BmpBag): Bitmap {
    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    bag.track(out)
    val cm = ColorMatrix().apply { setSaturation(if (gray) 0f else 1.15f) }
    cm.postConcat(contrastMatrix(if (gray) 1.3f else 1.15f))
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(cm)
    }
    Canvas(out).drawBitmap(src, 0f, 0f, paint)
    return out
}

/** 3×3 銳化卷積；大圖（>4.5MP）跳過省內存/時間，原樣返回 */
private fun sharpen(src: Bitmap, bag: BmpBag): Bitmap {
    val w = src.width; val h = src.height
    if (w < 3 || h < 3 || w.toLong() * h > 4_500_000L) return src
    val px = IntArray(w * h)
    src.getPixels(px, 0, w, 0, 0, w, h)
    val outPx = px.copyOf()
    for (y in 1 until h - 1) {
        var i = y * w + 1
        for (x in 1 until w - 1) {
            val c = px[i]
            var r = 5 * Color.red(c) - Color.red(px[i - 1]) - Color.red(px[i + 1]) -
                Color.red(px[i - w]) - Color.red(px[i + w])
            var g = 5 * Color.green(c) - Color.green(px[i - 1]) - Color.green(px[i + 1]) -
                Color.green(px[i - w]) - Color.green(px[i + w])
            var b = 5 * Color.blue(c) - Color.blue(px[i - 1]) - Color.blue(px[i + 1]) -
                Color.blue(px[i - w]) - Color.blue(px[i + w])
            r = r.coerceIn(0, 255); g = g.coerceIn(0, 255); b = b.coerceIn(0, 255)
            outPx[i] = Color.argb(Color.alpha(c), r, g, b)
            i++
        }
    }
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    bag.track(out)
    out.setPixels(outPx, 0, w, 0, 0, w, h)
    return out
}

// ---------- ML Kit 識別（詞位置） ----------
private data class OcrWord(val text: String, val x0: Int, val y0: Int, val x1: Int, val y1: Int)
private data class OcrPage(val text: String, val words: List<OcrWord>)

private suspend fun recognize(rec: TextRecognizer, bmp: Bitmap): OcrPage {
    val result: MlText = try {
        suspendCancellableCoroutine { cont ->
            rec.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
            // 取消時不 close recognizer / 不回收 bitmap：等 Task 完成自然丟棄結果，
            // 避免原生層還在用已釋放資源（舊版 finally 立即回收的隱患）
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw LocalOcrException(OcrFailKind.ENGINE,
            "ML Kit 識別引擎失敗：${describeOcrError(e)}", e)
    }
    val words = mutableListOf<OcrWord>()
    for (block in result.textBlocks) for (line in block.lines) {
        val els = line.elements
        if (els.isEmpty()) {
            line.boundingBox?.let { words += OcrWord(line.text, it.left, it.top, it.right, it.bottom) }
        } else for (el in els) {
            el.boundingBox?.let { words += OcrWord(el.text, it.left, it.top, it.right, it.bottom) }
        }
    }
    return OcrPage(result.text, words)
}

private fun newRecognizer(): TextRecognizer = try {
    TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
} catch (e: Exception) {
    throw LocalOcrException(OcrFailKind.ENGINE,
        "ML Kit 中文識別器初始化失敗：${describeOcrError(e)}", e)
}

/** 兼容舊接口：單圖增強後 OCR 全文 */
suspend fun localOcrText(ctx: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    val bag = BmpBag()
    val rec = newRecognizer()
    try {
        val base = loadBaseBitmap(ctx, uri, bag)
        val ocrBmp = sharpen(enhance(scaleToward(base, bag), gray = false, bag), bag)
        recognize(rec, ocrBmp).text
    } finally {
        runCatching { rec.close() }
        bag.recycleAll()
    }
}

// ---------- 寬圖拼圖分欄（移植 findColumnSplits） ----------
/** grey = 每列 x 的灰底比例（170<=亮度<248 占比）；返回切分 x（2-4 欄），找不到 [] */
fun findColumnSplits(grey: FloatArray): List<Int> {
    val w = grey.size
    if (w < 300) return emptyList()
    val bands = mutableListOf<IntRange>()
    var s: Int? = null
    for (x in 0 until w) {
        if (grey[x] > 0.45f && s == null) s = x
        if (grey[x] <= 0.45f && s != null) { bands += s..(x - 1); s = null }
    }
    if (s != null) bands += s..(w - 1)
    val inner = bands.filter { it.last - it.first + 1 >= 10 && it.first > w * 0.12 && it.last < w * 0.88 }
    if (inner.isEmpty() || inner.size > 3) return emptyList()
    val centers = inner.map { (it.first + it.last) / 2 }
    val edges = listOf(0) + centers + listOf(w)
    val widths = edges.zipWithNext { a, b -> b - a }
    val mean = w.toFloat() / widths.size
    if (widths.any { it < mean * 0.55f || it > mean * 1.6f }) return emptyList()
    return centers
}

private fun columnPieces(base: Bitmap, bag: BmpBag): List<Bitmap> {
    if (base.width.toFloat() / base.height <= 1.25f) return listOf(base)
    val w = base.width; val h = base.height
    val greyCount = IntArray(w)
    var rows = 0
    val step = max(1, h / 800)
    val row = IntArray(w)
    var y = 0
    while (y < h) {
        base.getPixels(row, 0, w, 0, y, w, 1)
        for (x in 0 until w) {
            val p = row[x]
            val lum = 0.299f * Color.red(p) + 0.587f * Color.green(p) + 0.114f * Color.blue(p)
            if (lum >= 170f && lum < 248f) greyCount[x]++
        }
        rows++; y += step
    }
    if (rows == 0) return listOf(base)
    val grey = FloatArray(w) { greyCount[it].toFloat() / rows }
    val splits = findColumnSplits(grey)
    if (splits.isEmpty()) return listOf(base)
    val edges = listOf(0) + splits + listOf(w)
    return edges.zipWithNext { a, b ->
        bag.track(Bitmap.createBitmap(base, a, 0, b - a, h))
    }
}

// ---------- MyDuty 月曆格子規劃（移植 planCalendarCells） ----------
private data class CalCell(val date: String, val day: Int, val col: Int, val row: Int, val box: Rect)
private data class CalPlan(val year: Int, val month: Int, val cells: List<CalCell>)

private fun planCalendarCells(words: List<OcrWord>, imgW: Int, imgH: Int,
                              fallback: YearMonth): CalPlan? {
    val ws = words.map { it.copy(text = normalizeOcr(it.text).trim()) }.filter { it.text.isNotEmpty() }
    var year = fallback.year
    var month: Int? = fallback.monthValue
    // 年月標題：單詞「2027年1月」或年份詞 + 同行月份詞
    for (w in ws) {
        val m = Regex("""(19|20)(\d{2})\s*年\s*(\d{1,2})\s*月""").find(w.text)
        if (m != null) {
            year = (m.groupValues[1] + m.groupValues[2]).toInt()
            month = m.groupValues[3].toInt().takeIf { it in 1..12 } ?: month
            break
        }
    }
    val yi = ws.indexOfFirst { Regex("""^(19|20)\d{2}年?$""").matches(it.text) }
    if (yi >= 0) {
        year = ws[yi].text.filter { it.isDigit() }.toInt()
        for (i in yi + 1 until min(yi + 5, ws.size)) {
            val m = Regex("""^(\d{1,2})月?$""").find(ws[i].text) ?: continue
            val mv = m.groupValues[1].toInt()
            if (mv in 1..12 && kotlin.math.abs(ws[i].y0 - ws[yi].y0) < (ws[yi].y1 - ws[yi].y0)) {
                month = mv; break
            }
        }
    }
    val mo = month ?: return null
    // 日期數字詞：1-31（容「28日」），字高不大（排除標題大字）；太少時放寬字高重試
    fun numsWith(maxH: Float) = ws.mapNotNull { w ->
        val m = Regex("""^(\d{1,2})日?$""").find(w.text) ?: return@mapNotNull null
        val d = m.groupValues[1].toInt()
        if (d in 1..31 && (w.y1 - w.y0) <= maxH) w to d else null
    }
    var nums = numsWith(imgH * 0.035f)
    if (nums.size < 14) nums = numsWith(imgH * 0.06f)
    if (nums.size < 14) return null
    val tol = max(12f, imgH * 0.012f)
    data class Row(var y0: Int, val words: MutableList<Pair<OcrWord, Int>>)
    val rows = mutableListOf<Row>()
    for (nd in nums.sortedBy { it.first.y0 }) {
        val r = rows.firstOrNull { kotlin.math.abs(it.y0 - nd.first.y0) <= tol }
        if (r != null) r.words += nd else rows += Row(nd.first.y0, mutableListOf(nd))
    }
    val gridRows = rows.filter { it.words.size >= 5 }.sortedBy { it.y0 }
    if (gridRows.size < 3) return null
    // 列 x 聚類（日期詞在格左上角）
    data class Col(var x: Float, var n: Int)
    val colXs = mutableListOf<Col>()
    for (r in gridRows) for ((w, _) in r.words) {
        val c = colXs.firstOrNull { kotlin.math.abs(it.x - w.x0) <= tol * 2 }
        if (c != null) { c.x = (c.x * c.n + w.x0) / (c.n + 1); c.n++ }
        else colXs += Col(w.x0.toFloat(), 1)
    }
    val cols = colXs.filter { it.n >= 2 }.sortedBy { it.x }
    if (cols.size != 7) return null
    val pitchX = (cols[6].x - cols[0].x) / 6f
    val rowYs = gridRows.map { r -> r.words.minOf { it.first.y0 } }
    val diffs = rowYs.zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
    if (diffs.isEmpty()) return null
    val pitchY = diffs[diffs.size / 2].toFloat()
    if (pitchX <= 0 || pitchY <= 0) return null
    data class GridCell(val row: Int, val col: Int, val day: Int?)
    val grid = gridRows.flatMapIndexed { ri, r ->
        cols.mapIndexed { ci, c ->
            val hit = r.words.firstOrNull { kotlin.math.abs(it.first.x0 - c.x) <= tol * 2 }
            GridCell(ri, ci, hit?.second)
        }
    }
    val daysInMonth = YearMonth.of(year, mo).lengthOfMonth()
    val firstIdx = grid.indexOfFirst { it.day == 1 }.takeIf { it in 0 until 14 } ?: -1
    val cells = mutableListOf<CalCell>()
    grid.forEachIndexed { i, g ->
        val day: Int = if (firstIdx >= 0) {
            val d = i - firstIdx + 1
            if (d < 1 || d > daysInMonth) return@forEachIndexed // 淡色鄰月格排除
            d // 序號補漏：OCR 漏讀/誤讀以序號為準
        } else {
            val d = g.day ?: return@forEachIndexed
            if (d > daysInMonth) return@forEachIndexed
            d
        }
        val x0 = max(0, (cols[g.col].x - pitchX * 0.07f).roundToInt())
        val y0 = max(0, (rowYs[g.row] - pitchY * 0.03f).roundToInt())
        cells += CalCell(
            LocalDate.of(year, mo, day).toString(), day, g.col, g.row,
            Rect(x0, y0, min(imgW, (x0 + pitchX).roundToInt()),
                min(imgH, (y0 + pitchY).roundToInt())))
    }
    if (cells.size < 14) return null
    return CalPlan(year, mo, cells)
}

/** 膠囊標籤 OCR 文本 → 預覽條目（RDO 誤讀 R00/Rpo、年假AL 等容錯） */
fun labelToItem(date: String, text: String, shifts: List<Shift>): JsonObject? {
    val t = normalizeOcr(text)
        .replace(Regex("""\b[Rr][DdPpBb0][Oo0]\b"""), "RDO")
        .replace(Regex("""\bA1\b"""), "AL")
        .replace(Regex("""\b5L\b"""), "SL")
    var found = findShiftIn(t)
    if (found == null) found = findShiftIn(t.replace(" ", "")) // 膠囊小字常被拆詞
    return found?.let { matchItemJson(date, it, shifts) }
}

private fun isSatPixel(p: Int): Boolean {
    val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
    val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
    return mx > 80 && (mx - mn).toFloat() / mx > 0.25f
}
private fun lumPixel(p: Int): Float =
    0.299f * Color.red(p) + 0.587f * Color.green(p) + 0.114f * Color.blue(p)

/** 逐格找彩色飽和膠囊，亮度閾值反色（白字變黑字）放大加白邊單格 OCR。
 *  返回 (條目, 有膠囊的格數) 供診斷區分「定位到但讀不到」。 */
private suspend fun calendarPillItems(
    rec: TextRecognizer, bmp: Bitmap, plan: CalPlan, shifts: List<Shift>,
    bag: BmpBag, onProgress: (String) -> Unit
): Pair<List<JsonObject>, Int> {
    val items = mutableListOf<JsonObject>()
    var capsuleCells = 0
    plan.cells.forEachIndexed { idx, cell ->
        val box = cell.box
        val cw = box.width(); val ch = box.height()
        if (cw < 8 || ch < 8) return@forEachIndexed
        val px = IntArray(cw * ch)
        runCatching { bmp.getPixels(px, 0, cw, box.left, box.top, cw, ch) }
            .getOrElse { return@forEachIndexed }
        var bx0 = cw; var by0 = ch; var bx1 = -1; var by1 = -1; var satN = 0
        for (y in 0 until ch) for (x in 0 until cw) {
            if (isSatPixel(px[y * cw + x])) {
                satN++
                if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
                if (y < by0) by0 = y; if (y > by1) by1 = y
            }
        }
        if (satN < cw * ch * 0.02 || bx1 < 0) return@forEachIndexed // 空格/淡色格無膠囊
        capsuleCells++
        onProgress("本地識別月曆膠囊：第 ${idx + 1}/${plan.cells.size} 格")
        fun variant(th: Float, clean: Boolean): Bitmap {
            val w = bx1 - bx0 + 1; val h = by1 - by0 + 1
            val outPx = IntArray(w * h) { Color.WHITE }
            for (y in by0..by1) {
                var lo = bx0; var hi = bx1
                if (clean) { // 行內飽和跨度外填白，去掉膠囊四角黑塊
                    lo = cw; hi = -1
                    for (x in bx0..bx1) if (isSatPixel(px[y * cw + x])) {
                        if (x < lo) lo = x; if (x > hi) hi = x
                    }
                    if (hi < 0) continue
                }
                for (x in lo..hi) {
                    outPx[(y - by0) * w + (x - bx0)] =
                        if (lumPixel(px[y * cw + x]) > th) Color.BLACK else Color.WHITE
                }
            }
            val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            small.setPixels(outPx, 0, w, 0, 0, w, h)
            val scale = min(4f, 1100f / max(w, h)).coerceAtLeast(1f)
            val bigW = (w * scale).roundToInt() + 80
            val bigH = (h * scale).roundToInt() + 80
            val big = Bitmap.createBitmap(bigW, bigH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(big)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(small, null,
                Rect(40, 40, 40 + (w * scale).roundToInt(), 40 + (h * scale).roundToInt()),
                Paint(Paint.FILTER_BITMAP_FLAG))
            runCatching { small.recycle() }
            return big
        }
        var item: JsonObject? = null
        // 三級兜底（網站真圖 25/25 口徑）+ 淡膠囊多一級低閾值
        for ((th, clean) in listOf(200f to true, 200f to false, 210f to false, 180f to true)) {
            val vb = variant(th, clean)
            val page = try {
                runCatching { recognize(rec, vb) }.getOrNull()
            } finally { runCatching { if (!vb.isRecycled) vb.recycle() } }
            if (page == null) continue
            item = labelToItem(cell.date, page.text, shifts)
            if (item != null) break
        }
        if (item != null) items += item
    }
    return items to capsuleCells
}

// ---------- 多圖/多欄合併（移植 mergeImportItems） ----------
/** 按日期去重，衝突保留後者並標 conflict=true，按日期排序 */
fun mergeImportItems(lists: List<List<JsonObject>>): List<JsonObject> {
    val byDate = linkedMapOf<String, JsonObject>()
    for (list in lists) for (it in list) {
        val prev = byDate[it.s("date")]
        if (prev != null && (prev.s("label") != it.s("label") ||
                prev.s("systemCode") != it.s("systemCode") ||
                prev.s("leaveCode") != it.s("leaveCode")))
            it.addProperty("conflict", true)
        byDate[it.s("date")] = it
    }
    return byDate.values.sortedBy { it.s("date") }
}

fun mergeHolidayItems(lists: List<List<JsonObject>>): List<JsonObject> {
    val byDate = linkedMapOf<String, JsonObject>()
    for (list in lists) for (it in list) {
        val prev = byDate[it.s("date")]
        if (prev != null && (prev.s("name") != it.s("name") || prev.s("kind") != it.s("kind")))
            it.addProperty("conflict", true)
        byDate[it.s("date")] = it
    }
    return byDate.values.sortedBy { it.s("date") }
}

// ---------- 單圖完整本地識別（排班 / 假期） ----------
suspend fun localOcrRoster(
    ctx: Context, uri: Uri, shifts: List<Shift>, fallback: YearMonth,
    onProgress: (String) -> Unit = {}
): LocalImportResult = withContext(Dispatchers.IO) {
    val bag = BmpBag()
    val rec = newRecognizer()
    try {
        val base = loadBaseBitmap(ctx, uri, bag)
        val pieces = columnPieces(base, bag)
        val lists = mutableListOf<List<JsonObject>>()
        val rawParts = mutableListOf<String>()
        var calCells = 0; var calCapsules = 0; var calRead = 0
        pieces.forEachIndexed { pi, piece ->
            if (pieces.size > 1) onProgress("本地識別第 ${pi + 1}/${pieces.size} 欄…")
            val scaled = scaleToward(piece, bag)
            val colorBmp = sharpen(enhance(scaled, gray = false, bag), bag)
            val page = recognize(rec, colorBmp)
            rawParts += page.text
            var items = parseRosterLocal(page.text, shifts, fallback)
            suspend fun tryCalendar(words: List<OcrWord>): List<JsonObject> {
                val plan = planCalendarCells(words, colorBmp.width, colorBmp.height, fallback)
                    ?: return emptyList()
                calCells = max(calCells, plan.cells.size)
                val (pillItems, capsules) = calendarPillItems(
                    rec, colorBmp, plan, shifts, bag, onProgress)
                calCapsules = max(calCapsules, capsules)
                calRead = max(calRead, pillItems.size)
                return pillItems
            }
            if (items.size < 14) {
                val cal = tryCalendar(page.words)
                if (cal.size > items.size) items = cal
            }
            if (items.size < 7) { // 灰度對比第二路，取條目多者（避免無謂多次）
                onProgress("本地識別（灰度增強第二路）…")
                val grayBmp = sharpen(enhance(scaled, gray = true, bag), bag)
                val page2 = recognize(rec, grayBmp)
                if (page2.text.isNotBlank()) rawParts += page2.text
                var items2 = parseRosterLocal(page2.text, shifts, fallback)
                if (items2.size < 14 && calCells == 0) {
                    val cal2 = tryCalendar(page2.words)
                    if (cal2.size > items2.size) items2 = cal2
                }
                if (items2.size > items.size) items = items2
            }
            lists += items
        }
        val merged = mergeImportItems(lists)
        val raw = rawParts.joinToString("\n----\n").trim()
        val note = if (merged.isNotEmpty()) "" else when {
            raw.isBlank() ->
                "圖片裡沒讀到任何文字。建議：用原截圖（不要拍照/轉發壓縮圖）、確保畫面完整不反光，再試或轉 AI 識別"
            calCells > 0 && calCapsules > 0 && calRead == 0 ->
                "已定位到月曆 ${calCells} 格、其中 $calCapsules 格有彩色膠囊，但膠囊文字讀不到。" +
                    "建議：截圖放大到月曆佔滿畫面再截，或轉 AI 識別"
            calCells > 0 ->
                "已定位到月曆 ${calCells} 格但沒找到彩色膠囊標籤（可能是淡色/無排班月曆）。建議轉 AI 識別核對"
            !Regex("""\d{1,2}\s*月\s*\d{1,2}|\d{4}[-/]\d{1,2}[-/]\d{1,2}""").containsMatchIn(raw) ->
                "讀到了文字但沒有日期（見下方 OCR 原文）。建議：截圖要包含日期欄/表頭年月，" +
                    "週列表請截完整一週，或轉 AI 識別"
            else ->
                "讀到了日期但沒解析出班次（見下方 OCR 原文）。建議：截圖更清晰完整，或轉 AI 識別"
        }
        LocalImportResult(merged, raw, note)
    } catch (e: CancellationException) {
        throw e
    } catch (e: LocalOcrException) {
        throw e
    } catch (e: Exception) {
        throw LocalOcrException(OcrFailKind.ENGINE,
            "本地識別失敗：${describeOcrError(e)}", e)
    } finally {
        runCatching { rec.close() }
        bag.recycleAll()
    }
}

suspend fun localOcrHolidays(
    ctx: Context, uri: Uri, fallbackYear: Int,
    onProgress: (String) -> Unit = {}
): LocalImportResult = withContext(Dispatchers.IO) {
    val bag = BmpBag()
    val rec = newRecognizer()
    try {
        val base = loadBaseBitmap(ctx, uri, bag)
        val pieces = columnPieces(base, bag)
        val lists = mutableListOf<List<JsonObject>>()
        val rawParts = mutableListOf<String>()
        pieces.forEachIndexed { pi, piece ->
            if (pieces.size > 1) onProgress("本地識別第 ${pi + 1}/${pieces.size} 欄…")
            val scaled = scaleToward(piece, bag)
            val colorBmp = sharpen(enhance(scaled, gray = false, bag), bag)
            val page = recognize(rec, colorBmp)
            rawParts += page.text
            var items = parseHolidaysLocal(page.text, fallbackYear)
            if (items.isEmpty()) { // 灰度對比第二路
                onProgress("本地識別（灰度增強第二路）…")
                val grayBmp = sharpen(enhance(scaled, gray = true, bag), bag)
                val page2 = recognize(rec, grayBmp)
                if (page2.text.isNotBlank()) rawParts += page2.text
                val items2 = parseHolidaysLocal(page2.text, fallbackYear)
                if (items2.size > items.size) items = items2
            }
            lists += items
        }
        val merged = mergeHolidayItems(lists)
        val raw = rawParts.joinToString("\n----\n").trim()
        val note = if (merged.isNotEmpty()) "" else when {
            raw.isBlank() ->
                "圖片裡沒讀到任何文字。建議：用原截圖（不要拍照/轉發壓縮圖）、確保畫面完整，再試或轉 AI 識別"
            else ->
                "讀到了文字但沒有可解析的假期日期行（見下方 OCR 原文）。" +
                    "建議：截圖包含完整假期表（日期+名稱同行、表頭年份），或轉 AI 識別"
        }
        LocalImportResult(merged, raw, note)
    } catch (e: CancellationException) {
        throw e
    } catch (e: LocalOcrException) {
        throw e
    } catch (e: Exception) {
        throw LocalOcrException(OcrFailKind.ENGINE,
            "本地識別失敗：${describeOcrError(e)}", e)
    } finally {
        runCatching { rec.close() }
        bag.recycleAll()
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
    // ML Kit 常在年月日/星期之間加空格（「12 月 28 日」「星期 一」），先收緊
    t = Regex("""(?<=[\d年月日])\s+(?=[\d年月日])""").replace(t, "")
    t = Regex("""星期\s+""").replace(t, "星期")
    t = Regex("""(\d)\s+(\d)(?=[日月])""").replace(t, "$1$2")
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

private fun findShiftIn(rawSegment: String): Found? {
    val segment = rawSegment.replace(Regex("""\b[Rr][DdPpBb0][Oo0]\b"""), "RDO")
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
    // 兜底錨點：12月28（無日字）/ 28/12（ML Kit 常漏「日」或用斜線日期）
    if (items.isEmpty()) {
        val altRe = Regex("""(\d{1,2})\s*月\s*(\d{1,2})(?![\d日])|(\d{1,2})\s*/\s*(\d{1,2})(?![\d/])""")
        val alts = altRe.findAll(body).toList()
        alts.forEachIndexed { i, m ->
            val a = (m.groupValues[1].ifEmpty { m.groupValues[3] }).toInt()
            val b = (m.groupValues[2].ifEmpty { m.groupValues[4] }).toInt()
            // 月/日：第一組是月；斜線：>12 者為日，否則按 d/M（港澳習慣）
            val (mo, d) = if (m.groupValues[1].isNotEmpty()) a to b
                else if (a > 12) b to a else if (b > 12) a to b else b to a
            var y = baseYear
            if (baseMonth != null && mo < baseMonth!! && baseMonth!! - mo >= 6) y++
            val date = inRangeDate(mo, d)
                ?: runCatching { LocalDate.of(y, mo, d) }.getOrNull()
                ?: return@forEachIndexed
            val segEnd = alts.getOrNull(i + 1)?.range?.first ?: body.length
            push(date, findShiftIn(body.substring(m.range.last + 1, segEnd)))
        }
    }
    // 月曆文本兜底（移植網站 step 2）：已知年月時，行首日期數字 + 班次標籤
    if (items.isEmpty() && baseMonth != null) {
        for (line in body.lines()) {
            val lm = Regex("""^\s*(\d{1,2})(?![\d:：])\s*(.*)$""").find(line) ?: continue
            val d = lm.groupValues[1].toInt()
            val date = runCatching { LocalDate.of(baseYear, baseMonth!!, d) }.getOrNull()
                ?: continue
            push(date, findShiftIn(lm.groupValues[2]))
        }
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

/** 本地解析假期表文本 -> 預覽條目 JSON（形狀同 AI 接口 items）。
 *  容錯加強（ML Kit 行序/格式與 Tesseract 不同）：英文 d Mon yyyy / Mon d（無年份）、
 *  d/m/yyyy、名稱在日期前一行或後一行、MH/Bank 在行尾、星期名剔除。 */
fun parseHolidaysLocal(rawText: String, fallbackYear: Int): List<JsonObject> {
    val text = normalizeOcr(rawText)
    var year = fallbackYear
    var kind = ""
    val out = mutableListOf<JsonObject>()
    val seen = mutableSetOf<String>()
    val lines = text.lines().map { it.trim() }
    var pendingName = "" // 上一行疑似假期名稱（日期在下一行時用）
    fun monthOf(name: String): Int? =
        MONTHS_EN[name.lowercase().take(4)] ?: MONTHS_EN[name.lowercase().take(3)]
    for (idx in lines.indices) {
        val line = lines[idx]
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
        Regex("""\b(MH|BH|Bank)\b""", RegexOption.IGNORE_CASE).find(line)?.let {
            // 行首或行尾的 MH/BH/Bank 才算類別標記，避免名稱中誤判
            val atEdge = it.range.first <= 3 || it.range.last >= line.length - 4
            if (atEdge) lineKind = if (it.groupValues[1].uppercase() == "MH") "MH" else "BANK"
        }
        var date: LocalDate? = null
        var namePart = ""
        // 英文日期 Jan 01,2026 / Jan 1（無年份用表頭年）
        Regex("""\b([A-Za-z]{3,9})\.?\s*(\d{1,2})(?:\s*[,.]?\s*(20\d{2}))?\b""")
            .find(line)?.let { m ->
                val mon = monthOf(m.groupValues[1])
                if (mon != null) {
                    val y = m.groupValues[3].toIntOrNull() ?: year
                    date = runCatching { LocalDate.of(y, mon, m.groupValues[2].toInt()) }.getOrNull()
                    if (date != null) namePart = line.removeRange(m.range)
                }
            }
        // 英文日期 01 Jan 2026 / 1 Jan
        if (date == null) Regex("""\b(\d{1,2})\s+([A-Za-z]{3,9})\.?(?:\s*[,.]?\s*(20\d{2}))?\b""")
            .find(line)?.let { m ->
                val mon = monthOf(m.groupValues[2])
                if (mon != null) {
                    val y = m.groupValues[3].toIntOrNull() ?: year
                    date = runCatching { LocalDate.of(y, mon, m.groupValues[1].toInt()) }.getOrNull()
                    if (date != null) namePart = line.removeRange(m.range)
                }
            }
        // ISO / 阿拉伯年月日
        if (date == null) Regex("""(20\d{2})[-/.年]\s*(\d{1,2})[-/.月]\s*(\d{1,2})\s*日?""")
            .find(line)?.let { m ->
                date = runCatching { LocalDate.of(m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
                if (date != null) namePart = line.removeRange(m.range)
            }
        // d/m/yyyy（港澳常見）；星期不符且可互換時互換日/月
        if (date == null) Regex("""\b(\d{1,2})[-/](\d{1,2})[-/](20\d{2})\b""")
            .find(line)?.let { m ->
                val a = m.groupValues[1].toInt(); val b = m.groupValues[2].toInt()
                val y = m.groupValues[3].toInt()
                var d = runCatching { LocalDate.of(y, b, a) }.getOrNull() // d/m
                if (d == null) d = runCatching { LocalDate.of(y, a, b) }.getOrNull()
                if (d != null && weekday >= 0 && weekday != d.dayOfWeek.value % 7 &&
                    a in 1..12 && b in 1..12) {
                    val swapped = runCatching { LocalDate.of(y, a, b) }.getOrNull()
                    if (swapped != null && weekday == swapped.dayOfWeek.value % 7) d = swapped
                }
                if (d != null) { date = d; namePart = line.removeRange(m.range) }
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
                if (date != null) namePart = line.removeRange(m.range)
            }
        val dt = date
        if (dt == null) {
            // 無日期行：可能是下一行日期的名稱（ML Kit 分行），先記下
            val cand = cleanHolName(line)
            if (cand.length in 2..30 && Regex("[\\u4e00-\\u9fffA-Za-z]").containsMatchIn(cand) &&
                !Regex("假期表|Holidays|年度", RegexOption.IGNORE_CASE).containsMatchIn(cand))
                pendingName = cand
            continue
        }
        var name = cleanHolName(namePart)
            .replace(Regex("""\b(Sunday|Monday|Tuesday|Wednesday|Thursday|Friday|Saturday)\b""",
                RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""\s+"""), " ").trim()
        if (name.isEmpty() && pendingName.isNotEmpty()) name = pendingName
        if (name.isEmpty()) { // 名稱可能在下一行
            val next = lines.getOrNull(idx + 1) ?: ""
            if (next.length in 2..30 &&
                !Regex("""\d{1,2}\s*月|\b(19|20)\d{2}\b""").containsMatchIn(next))
                name = cleanHolName(next)
        }
        pendingName = ""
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
