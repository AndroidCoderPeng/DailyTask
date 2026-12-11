package com.pengxh.daily.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.pengxh.daily.app.R
import com.pengxh.daily.app.mqtt.MqttTransport
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.DailyResetAlarmScheduler
import com.pengxh.daily.app.utils.Key
import com.pengxh.daily.app.utils.LogFileManager
import com.pengxh.daily.app.utils.MessageDispatcher
import com.pengxh.daily.app.utils.TaskScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.MqttMessage
import java.util.Calendar
import java.util.Locale

/**
 * APP 前台服务，降低 APP 被系统杀死的可能性。
 * 同时托管 TaskScheduler 的协程作用域。
 */
class ForegroundRunningService : Service() {

    companion object {
        private val _notificationText = MutableSharedFlow<String>(extraBufferCapacity = 1)
        val notificationText = _notificationText.asSharedFlow()

        /**
         * 更新通知文字
         * */
        fun emitNotificationText(text: String) {
            _notificationText.tryEmit(text)
        }

        private val _resetTickTime = MutableSharedFlow<String>(replay = 1, extraBufferCapacity = 1)
        val resetTickTime = _resetTickTime.asSharedFlow()

        /**
         * 更新任务重置时间倒计时文字
         * */
        fun emitResetTickTime(text: String) {
            _resetTickTime.tryEmit(text)
        }

    }

    private val batteryManager: BatteryManager? by lazy { getSystemService(BatteryManager::class.java) }
    private var lastRemindTime = 0L
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private lateinit var notificationBuilder: NotificationCompat.Builder

    override fun onCreate() {
        super.onCreate()
        /***
         * 恢复判断必须与 checkAndTriggerReset 对齐：
         *  - 仍在运行则恢复；
         *  - 或"曾运行 且 今天尚未跑完 且 允许自动循环"才恢复。
         */
        val today = Key.todayDateKey()
        val shouldResumeTask = TaskScheduler.isRunning() ||
                (AppConfig.loadBoolean(Constant.TASK_SCHEDULER_RUNNING_KEY, false)
                        && AppConfig.loadString(Constant.LAST_RESET_DATE_KEY, "") != today
                        && AppConfig.loadBoolean(Constant.TASK_AUTO_RECYCLE_KEY, true))
        TaskScheduler.attach(serviceScope, shouldResumeTask)
        // TODO临时联调用，配对实现后删除
        AppConfig.saveString(Constant.MQTT_ROOM_ID_KEY, "debug-test-room")
        MqttTransport.start(
            this,
            serviceScope,
            AppConfig.loadString(Constant.MQTT_ROOM_ID_KEY, ""),
            object : MqttTransport.TransportListener {
                override fun onConnected() {

                }

                override fun onMessageArrived(topic: String, message: MqttMessage) {
                    LogFileManager.writeLog("收到消息 $topic，${message.payload.size} 字节")
                }

                override fun onConnectionLost() {

                }
            })
        checkAndTriggerReset()
        DailyResetAlarmScheduler.schedule(this)

        val name = "${resources.getString(R.string.app_name)}前台服务"
        val channel = NotificationChannel(
            "foreground_running_service_channel", name, NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Channel for Foreground Running Service"
        }
        notificationManager.createNotificationChannel(channel)
        notificationBuilder =
            NotificationCompat.Builder(this, "foreground_running_service_channel").apply {
                setSmallIcon(R.mipmap.ic_launcher)
                setContentText("为保证程序正常运行，请勿移除此通知")
                setPriority(NotificationCompat.PRIORITY_LOW) // 设置通知优先级
                setOngoing(true)
                setOnlyAlertOnce(true)
                setSilent(true)
                setCategory(NotificationCompat.CATEGORY_SERVICE)
                setShowWhen(true)
                setSound(null) // 禁用声音
                setVibrate(null) // 禁用振动
            }
        val notification = notificationBuilder.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                Constant.FOREGROUND_RUNNING_SERVICE_NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(Constant.FOREGROUND_RUNNING_SERVICE_NOTIFICATION_ID, notification)
        }

        serviceScope.launch {
            notificationText.collect { text ->
                val notification = notificationBuilder.apply {
                    setContentText(text)
                }.build()
                notificationManager.notify(
                    Constant.FOREGROUND_RUNNING_SERVICE_NOTIFICATION_ID, notification
                )
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK) // 每分钟广播
            addAction(Intent.ACTION_BATTERY_CHANGED) // 电池状态改变广播
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemBroadcastReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemBroadcastReceiver, filter)
        }

        // 立即更新一次倒计时显示
        updateResetTimeView()

        // 检查电量
        checkLowBattery()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        checkAndTriggerReset()
        DailyResetAlarmScheduler.schedule(this)
        checkLowBattery()
        return START_STICKY
    }

    private val systemBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.action?.let {
                when (it) {
                    Intent.ACTION_TIME_TICK -> {
                        updateResetTimeView()
                        checkAndTriggerReset()
                    }

                    Intent.ACTION_BATTERY_CHANGED -> checkLowBattery()
                }
            }
        }
    }

    private fun updateResetTimeView() {
        val seconds = resetTaskSeconds()

        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val time = String.format(Locale.getDefault(), "%02d小时%02d分钟", hours, minutes)
        emitResetTickTime(time)
    }

    private fun resetTaskSeconds(): Int {
        val calendar = Calendar.getInstance()
        val target = calendar.clone() as Calendar
        target.set(Calendar.HOUR_OF_DAY, Constant.DEFAULT_RESET_HOUR)
        target.set(Calendar.MINUTE, 0)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)
        if (target.timeInMillis <= calendar.timeInMillis) {
            target.add(Calendar.DATE, 1)
        }
        return ((target.timeInMillis - calendar.timeInMillis) / 1000).toInt()
    }

    private fun checkLowBattery() {
        val battery = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?: return  // 读不到电量就不提醒，绝不抛异常，避免前台服务启动失败
        if (battery < 20) {
            val currentTime = System.currentTimeMillis()
            if (currentTime - lastRemindTime < 5 * 60 * 1000) {
                return
            }

            MessageDispatcher.sendMessage(
                "低电量提醒", "手机电量低于20%，请及时充电",
                onFailure = { emitNotificationText("低电量提醒发送失败：$it") }
            )
            lastRemindTime = currentTime
        } else {
            // 电量恢复到20%以上，重置提醒时间
            lastRemindTime = 0L
        }
    }

    /**
     * 每分钟检查是否需要触发任务重置
     * 作为协程 delay 的兜底，防止长时间运行后协程异常退出导致任务不重置
     */
    private fun checkAndTriggerReset() {
        // 今日已手动停止（本地 / 远程），交给下一个重置周期
        if (TaskScheduler.isManuallyStopped()) {
            return
        }

        val today = Key.todayDateKey()
        val lastResetDate = AppConfig.loadString(Constant.LAST_RESET_DATE_KEY, "")

        // 今天已重置，跳过
        if (lastResetDate == today) {
            return
        }

        if (AppConfig.loadBoolean(Constant.TASK_AUTO_RECYCLE_KEY, true)) {
            TaskScheduler.startTask()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(systemBroadcastReceiver)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 还原通知文本
        val notification = notificationBuilder.apply {
            setContentText("为保证程序正常运行，请勿移除此通知")
        }.build()
        notificationManager.notify(
            Constant.FOREGROUND_RUNNING_SERVICE_NOTIFICATION_ID, notification
        )

        MqttTransport.stop(this)

        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
