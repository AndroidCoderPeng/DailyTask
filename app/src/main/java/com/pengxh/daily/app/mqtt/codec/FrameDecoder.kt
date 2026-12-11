package com.pengxh.daily.app.mqtt.codec

import com.pengxh.daily.app.mqtt.codec.MqttFrame.CommandFrame
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Companion.MSG_ID_BYTES
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Companion.TYPE_CONTROL
import com.pengxh.daily.app.mqtt.codec.MqttFrame.Companion.TYPE_DATA
import com.pengxh.daily.app.mqtt.codec.MqttFrame.DataFrame
import java.nio.ByteBuffer

/**
 * 帧解码：任何非法输入（空帧、未知类型、数据帧头不完整、seq/total 越界）
 * 一律返回 null
 */
object FrameDecoder {

    // 首字节 + msgId(16B) + seq(2B BE) + total(2B BE)
    private const val DATA_HEADER_BYTES = 1 + MSG_ID_BYTES + 2 + 2

    /**
     * 解析帧；任何非法输入（空帧、未知类型、数据帧头不完整、seq/total 越界）
     * 一律返回 null
     */
    fun decode(bytes: ByteArray): MqttFrame? {
        if (bytes.isEmpty()) return null
        return when (bytes[0].toInt()) {
            TYPE_CONTROL -> {
                CommandFrame(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))
            }

            TYPE_DATA -> {
                if (bytes.size < DATA_HEADER_BYTES) return null
                val buffer = ByteBuffer.wrap(bytes, 1, bytes.size - 1)
                val msgId = ByteArray(MSG_ID_BYTES).also { buffer.get(it) }
                val seq = buffer.short.toInt() and 0xFFFF
                val total = buffer.short.toInt() and 0xFFFF
                if (total < 1 || seq >= total) return null
                val payload = ByteArray(bytes.size - DATA_HEADER_BYTES).also { buffer.get(it) }
                DataFrame(msgId, seq, total, payload)
            }

            else -> null
        }
    }
}