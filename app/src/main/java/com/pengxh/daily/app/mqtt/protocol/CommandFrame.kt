package com.pengxh.daily.app.mqtt.protocol

import com.google.gson.JsonObject

/**
 * 指令信封（方案 5.2）：控制帧 AEAD 明文里的 JSON。
 * 字段缺失或类型不符一律解析失败返回 null。
 */
data class CommandFrame(
    val v: Int,
    val from: String,
    val to: String,
    val cmdId: String,
    val cmd: String,
    val args: JsonObject,
    val ts: Long,
    val n: Long
) {
    companion object {
        const val CURRENT_VERSION = 1

        fun hello(execId: String, model: String): JsonObject = JsonObject().apply {
            addProperty("cmd", "HELLO")
            add("args", JsonObject().apply {
                addProperty("execId", execId)
                addProperty("proto", CURRENT_VERSION)
                addProperty("model", model)
            })
        }

        // 明文 JSON → 指令帧；不合法返回 null。只能手动解析，不能用Gson直接解析，因为字段缺失或类型不符一律解析失败返回 null。
        fun parse(json: JsonObject): CommandFrame? {
            val v = json.get("v")?.takeIf {
                it.isJsonPrimitive
            }?.asInt ?: return null
            val from = json.get("from")?.takeIf {
                it.isJsonPrimitive
            }?.asString?.takeIf { it.isNotEmpty() } ?: return null
            val to = json.get("to")?.takeIf {
                it.isJsonPrimitive
            }?.asString?.takeIf { it.isNotEmpty() } ?: return null
            val cmdId = json.get("cmdId")?.takeIf {
                it.isJsonPrimitive
            }?.asString?.takeIf { it.isNotEmpty() } ?: return null
            val cmd = json.get("cmd")?.takeIf {
                it.isJsonPrimitive
            }?.asString?.takeIf { it.isNotEmpty() } ?: return null
            val args = json.get("args")?.takeIf {
                it.isJsonObject
            }?.asJsonObject ?: JsonObject()
            val ts = json.get("ts")?.takeIf {
                it.isJsonPrimitive
            }?.asLong ?: return null
            val n = json.get("n")?.takeIf {
                it.isJsonPrimitive
            }?.asLong ?: return null
            return CommandFrame(v, from, to, cmdId, cmd, args, ts, n)
        }

        // 构建回执（方案 5.4）：state 取 ACKED / RUNNING / SUCCESS / FAILED / UNSUPPORTED / DENIED
        fun receipt(
            from: String,
            to: String,
            re: String,
            state: String,
            text: String,
            ts: Long,
            n: Long
        ): JsonObject = JsonObject().apply {
            addProperty("v", CURRENT_VERSION)
            addProperty("from", from)
            addProperty("to", to)
            addProperty("re", re)
            addProperty("state", state)
            addProperty("text", text)
            addProperty("ts", ts)
            addProperty("n", n)
        }
    }
}