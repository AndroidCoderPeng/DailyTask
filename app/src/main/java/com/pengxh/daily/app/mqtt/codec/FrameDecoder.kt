package com.pengxh.daily.app.mqtt.codec

import com.pengxh.daily.app.mqtt.codec.MqttFrame.Chunk
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Companion.MSG_ID_BYTES
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Companion.TYPE_CHUNK
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Companion.TYPE_MESSAGE
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Message
import java.nio.ByteBuffer

/**
 * 帧解码：任何非法输入（空帧、未知类型、分片帧头不完整、seq/total 越界）
 * 一律返回 null
 */
object FrameDecoder {

    // 首字节 + msgId(16B) + seq(2B BE) + total(2B BE)
    private const val CHUNK_HEADER_BYTES = 1 + MSG_ID_BYTES + 2 + 2

    /**
     * 解析帧；任何非法输入（空帧、未知类型、分片帧头不完整、seq/total 越界）
     * 一律返回 null
     */
    fun decode(bytes: ByteArray): MqttFrame? {
        if (bytes.isEmpty()) return null
        return when (bytes[0].toInt()) {
            TYPE_MESSAGE -> {
                Message(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
            }

            TYPE_CHUNK -> {
                if (bytes.size < CHUNK_HEADER_BYTES) return null
                val buffer = ByteBuffer.wrap(bytes, 1, bytes.size - 1)
                val msgId = ByteArray(MSG_ID_BYTES).also { buffer.get(it) }
                val seq = buffer.short.toInt() and 0xFFFF
                val total = buffer.short.toInt() and 0xFFFF
                if (total < 1 || seq >= total) return null
                val payload = ByteArray(bytes.size - CHUNK_HEADER_BYTES).also { buffer.get(it) }
                Chunk(msgId, seq, total, payload)
            }

            else -> null
        }
    }
}
