package com.pengxh.daily.app.events

/**
 * 通知监听服务 → UI 事件
 * 通过 NotificationMonitorService.events: SharedFlow 传递
 */
sealed class MonitorEvent {
    /**
     * 打卡成功通知
     * */
    data object ClockInSuccess : MonitorEvent()

    data object ReturnToApp : MonitorEvent()
}
