package com.pengxh.daily.app.mqtt.protocol

import com.google.gson.JsonObject

/**
 * 主动事件帧：受控端 → 指令端的上行通知（定时打卡结果、任务通知、告警）。
 * 与回执（带 re/state）区分：事件帧带 "type":"event" 和 "event" 枚举。
 */
data class EventFrame(
    val event: String,       // 事件枚举，如 NOTIFY / ALERT
    val title: String,
    val text: String,
    val ts: Long,
    val image: JsonObject?   // 可选图片元信息（与回执 image 结构一致）
) {
    companion object {
        const val TYPE_EVENT = "event"
        const val CURRENT_VERSION = 1
        const val EVENT_NOTIFY = "NOTIFY"

        fun of(event: String, title: String, text: String, image: JsonObject? = null): String =
            JsonObject().apply {
                addProperty("v", CURRENT_VERSION)
                addProperty("type", TYPE_EVENT)
                addProperty("event", event)
                addProperty("title", title)
                addProperty("text", text)
                addProperty("ts", System.currentTimeMillis())
                if (image != null) add("image", image)
            }.toString()

        fun parse(json: JsonObject): EventFrame? {
            if (json.get("type")?.takeIf {
                    it.isJsonPrimitive
                }?.asString != TYPE_EVENT) return null
            val event = json.get("event")?.takeIf {
                it.isJsonPrimitive
            }?.asString ?: return null
            val title = json.get("title")?.takeIf {
                it.isJsonPrimitive
            }?.asString ?: ""
            val text = json.get("text")?.takeIf {
                it.isJsonPrimitive
            }?.asString ?: ""
            val ts = json.get("ts")?.takeIf {
                it.isJsonPrimitive
            }?.asLong ?: return null
            val image = json.get("image")?.takeIf {
                it.isJsonObject
            }?.asJsonObject
            return EventFrame(event, title, text, ts, image)
        }
    }
}