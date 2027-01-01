package work.macau.shift

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 啟動動畫（約 3 秒，可點擊跳過）：
 * 日曆框光繪描邊 → 「更」字放大浮現帶光暈 → 班次膠囊（9-18 綠 / RDO 紅 / AL）從四周匯聚落位
 * → 標題「更曆 Shift Calendar」逐字淡入。背景用當前主題 cardA→cardB 漸變，深淺主題自動適配。
 * 主界面在底層並行預載（loadAll 不等動畫），動畫結束淡出。
 */
@Composable
fun SplashOverlay(theme: AppTheme, onDone: () -> Unit) {
    val progress = remember { Animatable(0f) }
    var done by remember { mutableStateOf(false) }
    fun finish() { if (!done) { done = true; onDone() } }
    LaunchedEffect(Unit) {
        launch { progress.animateTo(1f, tween(3000, easing = LinearEasing)) }
        delay(3100); finish()
    }
    val p = progress.value
    fun seg(from: Float, to: Float): Float =
        ((p - from) / (to - from)).coerceIn(0f, 1f).let { FastOutSlowInEasing.transform(it) }

    Box(
        Modifier.fillMaxSize()
            .background(Brush.linearGradient(listOf(theme.cardA, theme.cardB)))
            .clickable { finish() },
        contentAlignment = Alignment.Center
    ) {
        // 背景星點粒子緩慢漂移
        Canvas(Modifier.fillMaxSize()) {
            val t = p * 2f * PI.toFloat()
            for (i in 0 until 36) {
                val fx = ((i * 37) % 100) / 100f
                val fy = ((i * 53) % 100) / 100f
                val drift = sin(t + i) * 6f
                drawCircle(
                    Color.White.copy(alpha = 0.05f + 0.10f * ((i % 5) / 4f)),
                    radius = 1.5f + (i % 3),
                    center = Offset(size.width * fx + drift, size.height * fy - p * 30f * ((i % 4) + 1) / 4f)
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(190.dp), contentAlignment = Alignment.Center) {
                // 日曆框光繪 + 翻頁線 + 裝訂環
                Canvas(Modifier.fillMaxSize()) {
                    val w = size.width; val h = size.height
                    val left = w * 0.14f; val top = h * 0.16f
                    val cw = w * 0.72f; val ch = h * 0.68f
                    val drawP = seg(0f, 0.30f)
                    val rect = Path().apply {
                        moveTo(left + 18f, top)
                        lineTo(left + cw - 18f, top); quadraticBezierTo(left + cw, top, left + cw, top + 18f)
                        lineTo(left + cw, top + ch - 18f); quadraticBezierTo(left + cw, top + ch, left + cw - 18f, top + ch)
                        lineTo(left + 18f, top + ch); quadraticBezierTo(left, top + ch, left, top + ch - 18f)
                        lineTo(left, top + 18f); quadraticBezierTo(left, top, left + 18f, top)
                    }
                    drawPath(rect, Color.White.copy(alpha = 0.14f),
                        style = Stroke(width = 5f, cap = StrokeCap.Round))
                    val total = 2f * (cw + ch)
                    drawPath(rect, Color.White,
                        style = Stroke(width = 5f, cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(
                                floatArrayOf(total * drawP, total), 0f)))
                    // 日曆頭部分隔線（翻頁感：隨進度下移淡入）
                    val headP = seg(0.24f, 0.40f)
                    if (headP > 0f) drawLine(
                        Color.White.copy(alpha = 0.75f * headP),
                        Offset(left + 6f, top + ch * 0.20f + (1f - headP) * 14f),
                        Offset(left + cw - 6f, top + ch * 0.20f + (1f - headP) * 14f),
                        strokeWidth = 4f, cap = StrokeCap.Round)
                    // 紅色裝訂環彈出
                    val ringP = seg(0.32f, 0.46f)
                    if (ringP > 0f) for (fx in listOf(0.30f, 0.70f)) {
                        val cx = left + cw * fx
                        drawRoundRect(LEAVE_RED.copy(alpha = ringP),
                            topLeft = Offset(cx - 5f, top - 16f * ringP),
                            size = Size(10f, 30f * ringP), cornerRadius = CornerRadius(5f, 5f))
                    }
                    // 「更」字光暈
                    val glowP = seg(0.30f, 0.58f)
                    if (glowP > 0f) drawCircle(
                        Brush.radialGradient(listOf(
                            Color.White.copy(alpha = 0.28f * glowP), Color.Transparent)),
                        radius = w * 0.34f * (0.7f + 0.3f * glowP), center = center)
                }
                // 「更」大字放大浮現
                val gengP = seg(0.28f, 0.54f)
                Text("更", color = Color.White, fontSize = 84.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .offset(y = 14.dp)
                        .alpha(gengP)
                        .scale(0.55f + 0.45f * gengP)
                        .graphicsLayer { rotationY = (1f - gengP) * 55f; cameraDistance = 14f * density })
                // 班次膠囊匯聚
                Capsule("9-18", WORK_GREEN, seg(0.52f, 0.70f), fromX = -150f, fromY = -90f, toX = -62f, toY = 74f)
                Capsule("RDO", LEAVE_RED, seg(0.57f, 0.75f), fromX = 150f, fromY = -70f, toX = 62f, toY = 74f)
                Capsule("AL", LEAVE_RED, seg(0.62f, 0.80f), fromX = 0f, fromY = 150f, toX = 0f, toY = 108f)
            }
            Spacer(Modifier.height(26.dp))
            // 標題逐字淡入
            Row {
                "更曆".forEachIndexed { i, ch ->
                    val cp = seg(0.66f + i * 0.06f, 0.82f + i * 0.06f)
                    Text(ch.toString(), color = Color.White, fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.alpha(cp).offset(y = ((1f - cp) * 18).dp))
                }
                Spacer(Modifier.width(10.dp))
                val enP = seg(0.78f, 0.92f)
                Text("Shift Calendar", color = Color.White.copy(alpha = 0.85f), fontSize = 19.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.alpha(enP).offset(y = (10 + (1f - enP) * 14).dp))
            }
            Spacer(Modifier.height(14.dp))
            val subP = seg(0.84f, 0.96f)
            Text("上班綠 · 放假紅 · 一眼看清", color = Color.White.copy(alpha = 0.75f),
                fontSize = 14.sp, modifier = Modifier.alpha(subP))
        }
        // 底部進度細線 + 跳過提示
        Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 42.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.width(120.dp).height(3.dp).clip(RoundedCornerShape(2.dp))
                .background(Color.White.copy(alpha = 0.25f))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(p)
                    .background(Color.White.copy(alpha = 0.9f)))
            }
            Spacer(Modifier.height(10.dp))
            Text("點擊任意處跳過", color = Color.White.copy(alpha = 0.55f), fontSize = 12.sp)
        }
    }
}

@Composable
private fun Capsule(label: String, color: Color, p: Float,
                    fromX: Float, fromY: Float, toX: Float, toY: Float) {
    if (p <= 0f) return
    val arc = sin(p * PI.toFloat()) * -18f // 匯聚弧線
    Box(
        Modifier
            .offset(x = (fromX + (toX - fromX) * p).dp, y = (fromY + (toY - fromY) * p + arc).dp)
            .alpha(p.coerceIn(0f, 1f))
            .scale(0.6f + 0.4f * p)
            .clip(RoundedCornerShape(9.dp))
            .background(color)
            .padding(horizontal = 10.dp, vertical = 3.dp)
    ) {
        Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}
