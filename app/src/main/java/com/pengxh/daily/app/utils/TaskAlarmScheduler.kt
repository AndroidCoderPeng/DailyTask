package com.pengxh.daily.app.utils

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 任务级精确唤醒闹钟
 *
 * wake lock 在 EMUI 电池供电 + 息屏场景下可能被省电策略无视（PowerGenie），
 * 协程 delay 会被冻结；精确闹钟（setExactAndAllowWhileIdle）由系统保证
 * 在 Doze 深睡中也能唤醒 CPU，是不依赖 wake lock / 充电状态的硬兜底。
 */
object TaskAlarmScheduler {
    const val ACTION_TASK_ALARM = "com.pengxh.daily.app.action.TASK_ALARM"

    private const val REQUEST_CODE = 1003

    fun schedule(context: Context, triggerAtMillis: Long) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, DailyResetAlarmReceiver::class.java).setAction(ACTION_TASK_ALARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
        if (triggerAtMillis <= System.currentTimeMillis()) {
            return
        }

        // Android 12+ 精确闹钟需要 SCHEDULE_EXACT_ALARM 且用户未撤销；被撤销时退化为 setAndAllowWhileIdle（Doze 内可触发但不精确）
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
        if (canExact) {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent
            )
        } else {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent
            )
        }
        val time = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(triggerAtMillis))
        LogFileManager.writeLog("已设置任务唤醒闹钟: $time")
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, DailyResetAlarmReceiver::class.java).setAction(ACTION_TASK_ALARM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pendingIntent)
    }
}
