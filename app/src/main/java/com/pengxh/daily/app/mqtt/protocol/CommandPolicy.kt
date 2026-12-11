package com.pengxh.daily.app.mqtt.protocol

/**
 * 命令白名单（方案 5.3）：枚举匹配，未知命令回 UNSUPPORTED。
 */
enum class CommandPolicy(
    val cmd: String,
    val idempotent: Boolean,     // 否 → 业务层不得自动重发（CLOCK_IN）
    val autoRetryMax: Int,       // 业务层自动重试上限
    val timeoutSeconds: Long     // 控制端终态超时
) {
    CLOCK_IN("CLOCK_IN", false, 0, 180),
    START_TASK("START_TASK", true, 2, 60),
    STOP_TASK("STOP_TASK", true, 2, 60),
    RECYCLE_ON("RECYCLE_ON", true, 2, 60),
    RECYCLE_OFF("RECYCLE_OFF", true, 2, 60),
    SCREEN_OFF("SCREEN_OFF", true, 2, 60),
    SCREEN_ON("SCREEN_ON", true, 2, 60),
    ATTENDANCE_LOG("ATTENDANCE_LOG", true, 3, 60),
    STATUS("STATUS", true, 3, 60),
    SCREENSHOT("SCREENSHOT", true, 2, 120);

    companion object {
        fun of(cmd: String): CommandPolicy? = entries.firstOrNull { it.cmd == cmd }
    }
}