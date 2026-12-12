package com.pengxh.daily.app.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.pengxh.daily.app.service.ForegroundRunningService

class DailyResetAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            DailyResetAlarmScheduler.ACTION_DAILY_RESET -> {
                DailyResetAlarmScheduler.schedule(context)
                TaskScheduler.notifyResetWaiters()
                ContextCompat.startForegroundService(
                    context, Intent(context, ForegroundRunningService::class.java)
                )
            }

            TaskAlarmScheduler.ACTION_TASK_ALARM -> {
                // 闹钟本身的作用就是把 CPU 唤醒：协程倒计时被冻结时，
                // 这里唤醒后 delay 立刻恢复并看到时间已到，任务继续执行。
                // 不需要额外逻辑，记一条日志便于排查。
                LogFileManager.writeLog("任务唤醒闹钟触发")
            }
        }
    }
}