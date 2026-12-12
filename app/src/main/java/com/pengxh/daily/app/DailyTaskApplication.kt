package com.pengxh.daily.app

import android.app.Application
import androidx.room.Room.databaseBuilder
import com.pengxh.daily.app.extensions.notificationEnable
import com.pengxh.daily.app.sqlite.DailyTaskDataBase
import com.pengxh.daily.app.utils.AdbExecutor
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.ChinaHolidayManager
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import com.pengxh.daily.app.utils.MessageDispatcher
import com.pengxh.daily.app.utils.ResultSourceGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * @author: Pengxh
 * @email: 290677893@qq.com
 * @date: 2019/12/25 13:19
 */
class DailyTaskApplication : Application() {

    companion object {
        private lateinit var application: DailyTaskApplication

        fun get(): DailyTaskApplication = application

        internal fun initApplication(app: DailyTaskApplication) {
            application = app
        }
    }

    lateinit var dataBase: DailyTaskDataBase

    override fun onCreate() {
        super.onCreate()
        initApplication(this)
        AppConfig.initialize(this)

        // 一次性行为迁移
        if (!AppConfig.contains(Constant.SKIP_REST_DAY_KEY)) {
            AppConfig.saveBoolean(
                Constant.SKIP_REST_DAY_KEY,
                AppConfig.loadBoolean(Constant.SKIP_HOLIDAY_KEY, true)
            )
        }

        MessageDispatcher.initialize(this)
        LogFileManager.initLogFile(this)

        dataBase = databaseBuilder(this, DailyTaskDataBase::class.java, "DailyTask.db").build()

        ChinaHolidayManager.updateChinaHolidayData()

        // 通知监听失效（权限被撤销），无人值守兜底
        if (!notificationEnable()) {
            MessageDispatcher.sendNotificationDownAlert()
        }

        // 上次使用 ADB 截屏来源：冷启动异步探活，用真实结果校正来源并告警
        if (AppConfig.loadInt(Constant.RESULT_SOURCE_KEY, Constant.DEFAULT_INDEX) == 1) {
            CoroutineScope(Dispatchers.IO).launch {
                val adbReady = AdbExecutor.isAvailable()
                ResultSourceGuard.reconcile()
                if (!adbReady) {
                    MessageDispatcher.sendCaptureDownAlert()
                }
            }
        } else {
            // 通知来源/未选择：无 Adb 依赖，直接校正
            ResultSourceGuard.reconcile()
        }
    }
}
