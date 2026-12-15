package com.pengxh.daily.app.utils

/**
 * @author: Pengxh
 * @email: 290677893@qq.com
 * @date: 2019/12/29 12:42
 */
object Constant {
    // ============================================================
    // SharedPreferences 键
    // ============================================================
    const val TASK_SCHEDULER_RUNNING_KEY = "TASK_SCHEDULER_RUNNING_KEY" // 任务调度器是否正在运行(Boolean)
    const val WAIT_TIME_KEY = "STAY_OVERTIME_KEY" // 打卡等待时间(Int)
    const val TIME_RANGE_KEY = "TIME_RANGE_KEY" // 随机时间范围[0,range](Int)
    const val MSG_CHANNEL_KEY = "MSG_CHANNEL_KEY" // 消息渠道：0-企业微信，1-邮件，2-MQTT(Int)

    const val TARGET_APP_PKG_KEY = "TARGET_APP_PKG_KEY" // 目标应用包名(String)
    const val REMOTE_COMMAND_KEY = "REMOTE_COMMAND_KEY" // 打卡远程消息指令(String)
    const val MESSAGE_TITLE_KEY = "MESSAGE_TITLE_KEY" // 打卡消息标题(String)
    const val WX_WEB_HOOK_KEY = "WX_WEB_HOOK_KEY" // 企业微信消息Key(String)
    const val CUSTOM_WORKDAYS_KEY = "CUSTOM_WORKDAYS_KEY" // 自定义工作日(String)

    const val WX_CONFIG_SAVE_TIME_KEY = "WX_CONFIG_SAVE_TIME_KEY" // 企业微信配置保存时间(String)
    const val EMAIL_CONFIG_SAVE_TIME_KEY = "EMAIL_CONFIG_SAVE_TIME_KEY" // 邮箱配置保存时间(String)

    const val GESTURE_DETECTOR_KEY = "GESTURE_DETECTOR_KEY" // 检测手势(Boolean)
    const val BACK_TO_HOME_KEY = "BACK_TO_HOME_KEY" // 返回桌面(Boolean)
    const val TASK_AUTO_RECYCLE_KEY = "TASK_AUTO_RECYCLE_KEY" // 任务每日自动循环(Boolean)
    const val RANDOM_TIME_KEY = "RANDOM_TIME_KEY" // 随机时间(Boolean)
    const val SKIP_HOLIDAY_KEY = "SKIP_HOLIDAY_KEY" // 跳过节假日(Boolean)
    const val SKIP_REST_DAY_KEY = "SKIP_REST_DAY_KEY" // 跳过休息日(Boolean)
    const val POWER_SAVE_MODE_KEY = "POWER_SAVE_MODE_KEY" // 省电模式(Boolean)
    const val REMOTE_CLOCK_IN_CAPTURE_KEY = "REMOTE_CLOCK_IN_CAPTURE_KEY" // 远程打卡指令返回截图(Boolean)

    // 不导出的sp缓存
    const val LAST_RESET_DATE_KEY = "LAST_RESET_DATE_KEY"
    const val RESULT_SOURCE_KEY = "RESULT_SOURCE_KEY"
    const val REMOTE_MASK_MODE_KEY = "REMOTE_MASK_MODE_KEY"
    const val CAPTURE_FAIL_NOTIFY_TIME_KEY = "CAPTURE_FAIL_NOTIFY_TIME_KEY" // 截屏失效告警上次推送时间(Long)
    const val NOTIFICATION_FAIL_NOTIFY_TIME_KEY =
        "NOTIFICATION_FAIL_NOTIFY_TIME_KEY" // 通知监听失效告警上次推送时间(Long)
    const val MANUAL_STOP_UNTIL_KEY = "MANUAL_STOP_UNTIL_KEY" // 手动停止截止时间(下一个重置时刻, Long)

    // ============================================================
    // ConfigStore 键
    // ============================================================
    const val EMAIL_CONFIG_KEY = "emailConfig" // 邮箱配置

    // ============================================================
    // MQTT 配置
    // ============================================================
    const val MQTT_BROKER_HOST_KEY = "MQTT_BROKER_HOST_KEY"   // 用户自有 Broker 地址，空 = 用公共实例
    const val MQTT_BROKER_PORT_KEY = "MQTT_BROKER_PORT_KEY"   // 用户自有 Broker TLS 端口，如 8883
    const val MQTT_BROKER_SAVED_AT_KEY = "MQTT_BROKER_SAVED_AT_KEY" // 配置保存时间，状态展示用
    const val MQTT_ROOM_ID_KEY = "MQTT_ROOM_ID_KEY"          // 配对房间 ID，绑定页首次生成，重装前不变
    const val MQTT_DEVICE_ID_KEY = "MQTT_DEVICE_ID_KEY"      // 本机稳定标识，clientId 派生用，首次启动生成
    const val MQTT_BROKER_USERNAME_KEY = "MQTT_BROKER_USERNAME_KEY"
    const val MQTT_BROKER_PASSWORD_KEY = "MQTT_BROKER_PASSWORD_KEY"
    const val MQTT_COUNTER_KEY = "MQTT_COUNTER_KEY"
    const val MQTT_PAIRED_KEY = "MQTT_PAIRED_KEY" // 是否已与指令端完成配对
    const val MQTT_PSK_KEY = "MQTT_PSK_KEY" // 通道密钥，绑定页首次生成
    const val MQTT_CTL_ID_KEY = "MQTT_CTL_ID_KEY" // 指令端标识，首次收到有效指令时记录（方案 3.2 第 5 步）
    const val MQTT_LAST_CLOCK_IN_AT_KEY = "MQTT_LAST_CLOCK_IN_AT_KEY" // 上次受理 CLOCK_IN 的时刻，60 秒护栏用

    // ============================================================
    // 消息指令
    // ============================================================
    const val COMMAND_PREFIX = "DT#" // 远程指令前缀，避免日常对话误触发
    const val WECHAT = "com.tencent.mm" // 微信
    const val QQ = "com.tencent.mobileqq" // QQ
    const val TIM = "com.tencent.tim" // TIM
    const val ZFB = "com.eg.android.AlipayGphone" // 支付宝

    // ============================================================
    // webhook
    // ============================================================
    const val WX_WEB_HOOK_URL = "https://qyapi.weixin.qq.com"

    // ============================================================
    // 其他默认值
    // ============================================================
    const val DEFAULT_INDEX = -1
    const val DEFAULT_RESET_HOUR = 0
    const val DEFAULT_TIME_RANGE = 5
    const val DEFAULT_WAIT_TIME = 30
    const val MSG_CHANNEL_WX = 0        // 企业微信
    const val MSG_CHANNEL_EMAIL = 1     // QQ邮箱
    const val MSG_CHANNEL_MQTT = 2      // MQTT 指令端
    const val CAPTURE_IMAGE_SERVICE_NOTIFICATION_ID = 1001
    const val FOREGROUND_RUNNING_SERVICE_NOTIFICATION_ID = 1002
    const val CHINA_ZONE_ID = "Asia/Shanghai" // 日历分类统一时区（与节假日数据源对齐）
    const val DING_DING = "com.alibaba.android.rimet" // 钉钉

    // 目标APP
    fun getTargetApp(): String = AppConfig.loadString(TARGET_APP_PKG_KEY, DING_DING)

    fun saveTargetApp(pkg: String) {
        AppConfig.saveString(TARGET_APP_PKG_KEY, pkg)
    }

    fun isDingDing(): Boolean = getTargetApp() == DING_DING
}
