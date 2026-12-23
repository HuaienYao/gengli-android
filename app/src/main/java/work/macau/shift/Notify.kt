package work.macau.shift

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import com.google.gson.JsonParser
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/** 從緩存的 roster 讀某日班次（widget/通知共用，不聯網） */
fun cachedDay(date: LocalDate): DayEntry? {
    val month = date.toString().substring(0, 7)
    val raw = Store.cacheGet("/api/roster?month=$month") ?: return null
    return runCatching {
        JsonParser.parseString(raw).asJsonObject.a("days").objects()
            .mapNotNull { runCatching { DayEntry.from(it) }.getOrNull() }
            .firstOrNull { it.date == date.toString() }
    }.getOrNull()
}

fun daySummary(e: DayEntry?): String = when {
    e == null || e.displayLabel.isEmpty() -> "未排班"
    e.isWork -> "${e.displayLabel}（${e.effStart}–${e.effEnd}）"
    else -> e.displayLabel
}

class ShiftWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        runCatching { onUpdateInner(ctx, mgr, ids) }
    }
    private fun onUpdateInner(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        Store.init(ctx)
        val today = todayMacau()
        for (id in ids) {
            val v = RemoteViews(ctx.packageName, R.layout.widget_shift)
            v.setTextViewText(R.id.widget_title, "更曆 · ${today.monthValue}月${today.dayOfMonth}日")
            v.setTextViewText(R.id.widget_today, "今天 ${daySummary(cachedDay(today))}")
            v.setTextViewText(R.id.widget_tomorrow, "明天 ${daySummary(cachedDay(today.plusDays(1)))}")
            val pi = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            v.setOnClickPendingIntent(R.id.widget_root, pi)
            mgr.updateAppWidget(id, v)
        }
    }
    companion object {
        fun refresh(ctx: Context) {
            runCatching { refreshInner(ctx) }
        }
        private fun refreshInner(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, ShiftWidget::class.java))
            if (ids.isNotEmpty()) ShiftWidget().onUpdate(ctx, mgr, ids)
        }
    }
}

object Notify {
    private const val CHANNEL = "shift_reminders"
    fun ensureChannel(ctx: Context) {
        runCatching { ensureChannelInner(ctx) }
    }
    private fun ensureChannelInner(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "班次與打卡提醒", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    /** 根據緩存未來 14 天排班重排全部本地提醒 */
    fun reschedule(ctx: Context) {
        // 整體隔離：精確鬧鐘權限(ColorOS/Android14+ 默認拒)/AlarmManager 異常不許閃退
        runCatching { rescheduleInner(ctx) }
    }
    private fun rescheduleInner(ctx: Context) {
        Store.init(ctx)
        ensureChannel(ctx)
        val am = ctx.getSystemService(AlarmManager::class.java)
        // 先清舊的（固定 requestCode 區間）
        for (code in 1000 until 1400) {
            val pi = PendingIntent.getBroadcast(
                ctx, code, Intent(ctx, NotifyReceiver::class.java),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (pi != null) { am.cancel(pi); pi.cancel() }
        }
        if (!Store.notifyShift && !Store.notifyClock) return
        val now = LocalDateTime.now(MACAU)
        var code = 1000
        for (offset in 0..14) {
            val date = todayMacau().plusDays(offset.toLong())
            val e = cachedDay(date) ?: continue
            if (!e.isWork) continue
            val start = runCatching { LocalTime.parse(e.effStart) }.getOrNull() ?: continue
            val end = runCatching { LocalTime.parse(e.effEnd) }.getOrNull() ?: continue
            val startDT = LocalDateTime.of(date, start)
            var endDT = LocalDateTime.of(date, end)
            if (!endDT.isAfter(startDT)) endDT = endDT.plusDays(1)
            val jobs = mutableListOf<Pair<LocalDateTime, Pair<String, String>>>()
            if (Store.notifyShift) {
                // 多提前時間逐個排（如 24,1 = 提前24小時、1小時各一次）
                for (h in Store.leadHours()) {
                    jobs.add(startDT.minusHours(h.toLong()) to
                        ("班次提醒" to "${date.monthValue}月${date.dayOfMonth}日 ${e.effStart}–${e.effEnd} 上班（${e.displayLabel}）" +
                            if (h == 0) "，即將開始" else "，還有約${h}小時"))
                }
            }
            if (Store.notifyClock) {
                if (e.actualStart.isEmpty()) jobs.add(startDT.minusMinutes(Store.clockInAdvance.toLong()) to
                    ("打卡提醒" to "${e.effStart} 上班（${e.displayLabel}），記得打卡"))
                if (e.actualEnd.isEmpty()) {
                    val mins = Store.clockOutMinutes.toLong()
                    if (Store.clockOutMode == "before") jobs.add(endDT.minusMinutes(mins) to
                        ("打卡提醒" to "${e.effEnd} 下班（${e.displayLabel}），記得準備打卡下班"))
                    else jobs.add(endDT.plusMinutes(mins) to
                        ("打卡提醒" to "${e.effEnd} 下班（${e.displayLabel}），記得打卡下班"))
                }
            }
            for ((whenDT, msg) in jobs) {
                if (!whenDT.isAfter(now) || code >= 1400) continue
                val intent = Intent(ctx, NotifyReceiver::class.java).apply {
                    putExtra("title", msg.first); putExtra("text", msg.second); putExtra("id", code)
                }
                val pi = PendingIntent.getBroadcast(
                    ctx, code, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val trigger = whenDT.atZone(MACAU).toInstant().toEpochMilli()
                runCatching {
                    if (Build.VERSION.SDK_INT < 31 ||
                        runCatching { am.canScheduleExactAlarms() }.getOrDefault(false))
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
                    else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, pi)
                }
                code++
            }
        }
    }

    /** 立即發一條測試通知（設置頁驗證權限/渠道）；失敗不拋 */
    fun test(ctx: Context) {
        runCatching {
            Store.init(ctx)
            ensureChannel(ctx)
            val pi = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("更曆測試通知")
                .setContentText("通知正常，班次與打卡提醒會按設置發送")
                .setStyle(NotificationCompat.BigTextStyle()
                    .bigText("通知正常，班次與打卡提醒會按設置發送"))
                .setContentIntent(pi).setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            ctx.getSystemService(NotificationManager::class.java)?.notify(999, n)
        }
    }
}

class NotifyReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        runCatching { onReceiveInner(ctx, intent) }
    }
    private fun onReceiveInner(ctx: Context, intent: Intent) {
        Notify.ensureChannel(ctx)
        val pi = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, "shift_reminders")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(intent.getStringExtra("title") ?: "更曆提醒")
            .setContentText(intent.getStringExtra("text") ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(intent.getStringExtra("text") ?: ""))
            .setContentIntent(pi).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        runCatching {
            ctx.getSystemService(NotificationManager::class.java)
                .notify(intent.getIntExtra("id", 1), n)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        runCatching { Notify.reschedule(ctx) }
        runCatching { ShiftWidget.refresh(ctx) }
    }
}
