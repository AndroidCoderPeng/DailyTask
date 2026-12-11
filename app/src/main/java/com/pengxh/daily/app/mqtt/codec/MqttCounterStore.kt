package com.pengxh.daily.app.mqtt.codec

import com.pengxh.daily.app.mqtt.CounterStore
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant

class MqttCounterStore : CounterStore {
    override fun next(): Long {
        val next = AppConfig.loadLong(Constant.MQTT_COUNTER_KEY, 0L) + 1
        AppConfig.saveLongSync(Constant.MQTT_COUNTER_KEY, next)
        return next
    }
}