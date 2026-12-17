package com.pengxh.daily.app.mqtt

import android.os.BatteryManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.pengxh.daily.app.BuildConfig
import com.pengxh.daily.app.DailyTaskApplication
import com.pengxh.daily.app.events.MonitorEvent
import com.pengxh.daily.app.extensions.notificationEnable
import com.pengxh.daily.app.extensions.openApplication
import com.pengxh.daily.app.mqtt.protocol.CommandFrame
import com.pengxh.daily.app.service.CaptureImageService
import com.pengxh.daily.app.service.NotificationMonitorService
import com.pengxh.daily.app.sqlite.DatabaseWrapper
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.AutomationGate
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.FloatingWindowController
import com.pengxh.daily.app.utils.MessageDispatcher
import com.pengxh.daily.app.utils.ProjectionSession
import com.pengxh.daily.app.utils.TaskScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 指令业务执行（方案 5.3 / 8.2）：白名单内 9 个命令的实现。
 * 只返回业务结果，ACKED / RUNNING / 终态回执与落库状态由 RemoteCommandDispatcher 负责。
 */
object RemoteCommandExecutor {

    private const val kTag = "RemoteCommandExecutor"

    data class Outcome(val success: Boolean, val text: String, val imagePath: String? = null)

    /**
     * 执行指令。需要占用设备的命令（CLOCK_IN / SCREENSHOT）在拿到 AutomationGate 后
     * 才回调 onRunning（对应 RUNNING 回执）；其余命令直接执行并返回终态结果。
     */
    suspend fun execute(frame: CommandFrame, onRunning: () -> Unit): Outcome {
        return when (frame.cmd) {
            "CLOCK_IN" -> clockIn(onRunning)
            "START_TASK" -> startTask()
            "STOP_TASK" -> stopTask()
            "RECYCLE_ON" -> setRecycle(true)
            "RECYCLE_OFF" -> setRecycle(false)
            "SCREEN_OFF" -> screenMask(true)
            "SCREEN_ON" -> screenMask(false)
            "ATTENDANCE_LOG" -> attendanceLog()
            "STATUS" -> status()
            "SCREENSHOT" -> screenshot(onRunning)
            else -> Outcome(false, "未知命令 ${frame.cmd}")
        }
    }

    // ===================== 需要占用设备的命令 =====================
    private suspend fun clockIn(onRunning: () -> Unit): Outcome {
        val app = DailyTaskApplication.get()
        val waitTimeSeconds = AppConfig.loadInt(Constant.WAIT_TIME_KEY, Constant.DEFAULT_WAIT_TIME)
        val waitStartMillis = System.currentTimeMillis()
        // 记录远程打卡时刻，供定时任务区分"被指令代打卡"与"真的超时"
        AutomationGate.markRemoteClockInQueued()
        try {
            return AutomationGate.withDevice(AutomationGate.Owner.REMOTE) {
                onRunning()
                val waitHint = waitHint(System.currentTimeMillis() - waitStartMillis)
                if (!withContext(Dispatchers.Main) { app.openApplication() }) {
                    return@withDevice Outcome(false, "无法打开目标应用，远程打卡未执行$waitHint")
                }
                countdownTargetApp(waitTimeSeconds)
                val outcome =
                    if (AppConfig.loadBoolean(Constant.REMOTE_CLOCK_IN_CAPTURE_KEY, true)) {
                        val imagePath = CaptureImageService.requestCaptureScreen().await()
                        when {
                            imagePath == null -> Outcome(
                                false,
                                "截屏请求超时，打卡结果未知，请勿盲目重复打卡$waitHint"
                            )

                            imagePath.isEmpty() -> Outcome(
                                false,
                                "截屏失败，打卡结果未知，请勿盲目重复打卡$waitHint"
                            )

                            else -> {
                                sendImageCopy(
                                    "打卡结果通知",
                                    "打卡完成，结果见附件$waitHint",
                                    imagePath
                                )
                                Outcome(true, "打卡完成$waitHint", imagePath)
                            }
                        }
                    } else {
                        Outcome(true, "打卡完成$waitHint")
                    }
                NotificationMonitorService.emitMonitorEvent(MonitorEvent.ReturnToApp)
                return@withDevice outcome
            }
        } finally {
            AutomationGate.markRemoteClockInFinished()
        }
    }

    private suspend fun screenshot(onRunning: () -> Unit): Outcome {
        if (!ProjectionSession.isStateActive()) {
            return Outcome(false, "截屏服务已断开，截屏失败")
        }
        val app = DailyTaskApplication.get()
        val waitStartMillis = System.currentTimeMillis()
        return AutomationGate.withDevice(AutomationGate.Owner.REMOTE) {
            onRunning()
            val waitHint = waitHint(System.currentTimeMillis() - waitStartMillis)
            if (!withContext(Dispatchers.Main) { app.openApplication() }) {
                return@withDevice Outcome(false, "无法打开目标应用，截屏未执行$waitHint")
            }
            countdownTargetApp(10)
            val imagePath = CaptureImageService.requestCaptureScreen().await()
            NotificationMonitorService.emitMonitorEvent(MonitorEvent.ReturnToApp)
            when {
                imagePath == null -> Outcome(false, "截屏请求超时$waitHint")
                imagePath.isEmpty() -> Outcome(false, "截图完成，但是无法获取截图$waitHint")
                else -> {
                    sendImageCopy("截屏状态通知", "截图完成$waitHint", imagePath)
                    Outcome(true, "截图完成$waitHint", imagePath)
                }
            }
        }
    }

    // ===================== 不占用设备的命令 =====================
    private fun startTask(): Outcome = when {
        TaskScheduler.isRunning() -> Outcome(true, "任务已在运行中")
        TaskScheduler.startTask() -> Outcome(true, "任务启动指令已执行")
        else -> Outcome(false, "任务启动失败，请检查前台服务状态")
    }

    private fun stopTask(): Outcome {
        // 无论是否在运行都记录今日停止标记，避免兜底检查把任务重新拉起
        val wasRunning = TaskScheduler.isRunning()
        TaskScheduler.stopTask()

        val message = if (wasRunning) {
            "任务已终止，今日不再自动执行，下次重置后恢复"
        } else {
            "已记录今日停止，任务不会再自动触发，下次重置后恢复"
        }
        return Outcome(true, message)
    }

    private fun setRecycle(enabled: Boolean): Outcome {
        AppConfig.saveBoolean(Constant.TASK_AUTO_RECYCLE_KEY, enabled)
        return Outcome(true, "循环任务状态已更新为：${if (enabled) "开启" else "关闭"}")
    }

    private fun screenMask(show: Boolean): Outcome {
        NotificationMonitorService.emitMonitorEvent(
            if (show) MonitorEvent.ShowMaskCommand else MonitorEvent.HideMaskCommand
        )
        return Outcome(true, if (show) "已执行息屏" else "已执行亮屏")
    }

    private suspend fun attendanceLog(): Outcome {
        val notices = try {
            DatabaseWrapper.loadCurrentDayNotice()
        } catch (e: Exception) {
            Log.e(kTag, "Load notices failed", e)
            emptyList()
        }
        val record = buildString {
            var index = 1
            notices.filter {
                it.noticeMessage.contains("考勤打卡")
            }.forEach {
                append("【第${index}次】${it.noticeMessage}，时间：${it.postTime}\r\n")
                index++
            }
        }
        return Outcome(true, record.ifBlank { "当天暂无考勤打卡记录" })
    }

    private fun status(): Outcome {
        val app = DailyTaskApplication.get()
        val type = AppConfig.loadInt(Constant.MSG_CHANNEL_KEY, Constant.DEFAULT_INDEX)
        val batteryManager = app.getSystemService(BatteryManager::class.java)
        val batteryLevel = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val versionInfo = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        val content = buildString {
            appendLine("任务状态：${if (TaskScheduler.isRunning()) "运行中" else "已停止"}")
            appendLine("悬浮权限：${if (Settings.canDrawOverlays(app)) "已获取" else "被拒绝"}")
            appendLine("通知监听：${if (app.notificationEnable()) "正常" else "断开"}")
            appendLine("截图服务：${if (ProjectionSession.isStateActive()) "正常" else "断开"}")
            appendLine("电池电量：$batteryLevel%")
            appendLine("应用版本：$versionInfo")
            append(
                "消息渠道：${
                    when (type) {
                        Constant.MSG_CHANNEL_WX -> "企业微信"
                        Constant.MSG_CHANNEL_EMAIL -> "QQ邮箱"
                        Constant.MSG_CHANNEL_MQTT -> "MQTT"
                        else -> "未配置"
                    }
                }"
            )
        }
        return Outcome(true, content)
    }

    // ===================== 公共辅助 =====================
    // 排队等待提示：等待超过 3 秒才有感知意义
    private fun waitHint(waitedMillis: Long): String =
        if (waitedMillis >= 3000) "（等待设备空闲 ${waitedMillis / 1000} 秒）" else ""

    private suspend fun countdownTargetApp(countdownSeconds: Int) {
        val target = SystemClock.elapsedRealtime() + countdownSeconds * 1000L
        while (true) {
            val remaining = target - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            FloatingWindowController.updateTime((remaining / 1000).toInt())
            delay(minOf(1_000L, remaining).coerceAtLeast(1))
        }
    }

    private fun sendImageCopy(title: String, message: String, imagePath: String) {
        // 消息渠道选 MQTT 时，回执已带图分片回传，无需再发副本
        if (AppConfig.loadInt(Constant.MSG_CHANNEL_KEY, Constant.DEFAULT_INDEX) ==
            Constant.MSG_CHANNEL_MQTT
        ) return
        MessageDispatcher.sendAttachmentMessage(
            title,
            message,
            imagePath,
            onFailure = { error ->
                Log.w(kTag, "Failed to send capture copy: $error")
            }
        )
    }
}