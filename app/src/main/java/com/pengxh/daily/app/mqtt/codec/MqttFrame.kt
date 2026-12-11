package com.pengxh.daily.app.mqtt.codec

import java.nio.ByteBuffer

/**
 * MQTT 载荷分帧（方案 5.1）：首字节区分消息帧与分片帧，整帧字节数组作为 AEAD 明文加解密。
 * 分片帧的 msgId / seq / total 由 MqttCipher 纳入 AAD，防止篡改后错序重组。
 */
sealed class MqttFrame {

    // 消息帧：UTF-8 JSON（指令信封 / 回执），帧层不解析内容
    data class Message(val json: String) : MqttFrame()

    // 分片帧：截图等二进制分片；seq 从 0 开始，total 为分片总数
    class Chunk(
        val msgId: ByteArray,
        val seq: Int,
        val total: Int,
        val payload: ByteArray
    ) : MqttFrame() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Chunk) return false
            return msgId.contentEquals(other.msgId)
                    && seq == other.seq
                    && total == other.total
                    && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            return 31 * msgId.contentHashCode() + 31 * seq + 31 * total + payload.contentHashCode()
        }
    }

    companion object {
        const val TYPE_MESSAGE = 0x01
        const val TYPE_CHUNK = 0x02
        const val MSG_ID_BYTES = 16

        // 构建消息帧字节数组
        fun buildMessage(json: String): ByteArray {
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            val buffer = ByteBuffer.allocate(1 + jsonBytes.size)
            buffer.put(TYPE_MESSAGE.toByte()).put(jsonBytes)
            return buffer.array()
        }

        fun buildChunk(msgId: ByteArray, seq: Int, total: Int, payload: ByteArray): ByteArray {
            require(msgId.size == MSG_ID_BYTES) { "msgId 必须为 $MSG_ID_BYTES 字节" }
            require(total >= 1) { "total 至少为 1" }
            require(seq in 0 until total) { "seq 超出 [0, total)" }
            require(payload.isNotEmpty()) { "分片不允许为空" }
            val buffer = ByteBuffer.allocate(1 + MSG_ID_BYTES + 4 + payload.size)
            buffer.put(TYPE_CHUNK.toByte())
                .put(msgId)
                .putShort(seq.toShort())   // 大端序
                .putShort(total.toShort())
                .put(payload)
            return buffer.array()
        }
    }
}