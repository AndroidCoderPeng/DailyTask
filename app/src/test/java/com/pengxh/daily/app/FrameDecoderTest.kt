package com.pengxh.daily.app

import com.pengxh.daily.app.mqtt.codec.FrameDecoder
import com.pengxh.daily.app.mqtt.codec.MqttFrame
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNull
import junit.framework.TestCase.assertTrue
import org.junit.Test

class FrameDecoderTest {
    private fun rawChunkBytes(seq: Int, total: Int): ByteArray {
        val bytes = ByteArray(22) // 1(type) + 16(msgId) + 2(seq) + 2(total) + 1(payload)
        bytes[0] = MqttFrame.TYPE_CHUNK.toByte()
        bytes[17] = ((seq shr 8) and 0xFF).toByte()
        bytes[18] = (seq and 0xFF).toByte()
        bytes[19] = ((total shr 8) and 0xFF).toByte()
        bytes[20] = (total and 0xFF).toByte()
        return bytes
    }

    @Test
    fun messageFrameRoundTrip() {
        val json = """{"cmd":"STATUS","cmdId":"01J8Z3K4Q9"}"""
        val parsed = FrameDecoder.decode(MqttFrame.buildMessage(json)) as MqttFrame.Message
        assertEquals(json, parsed.json)
    }

    @Test
    fun chunkFrameRoundTrip() {
        val msgId = ByteArray(16) { it.toByte() }
        val payload = ByteArray(5) { (it + 1).toByte() }
        val parsed = FrameDecoder.decode(
            MqttFrame.buildChunk(
                msgId, 0, 3, payload
            )
        ) as MqttFrame.Chunk
        assertTrue(msgId.contentEquals(parsed.msgId))
        assertEquals(0, parsed.seq)
        assertEquals(3, parsed.total)
        assertTrue(payload.contentEquals(parsed.payload))
    }

    @Test
    fun bigEndianSeqAndTotalRoundTrip() {
        val parsed = FrameDecoder.decode(
            MqttFrame.buildChunk(ByteArray(16), 65534, 65535, ByteArray(1))
        ) as MqttFrame.Chunk
        assertEquals(65534, parsed.seq)
        assertEquals(65535, parsed.total)
    }

    @Test
    fun seqBeyondTotalReturnsNull() {
        assertNull(FrameDecoder.decode(rawChunkBytes(seq = 1, total = 1)))
    }

    @Test
    fun invalidInputReturnsNull() {
        assertNull(FrameDecoder.decode(ByteArray(0)))
        assertNull(FrameDecoder.decode(byteArrayOf(0x03) + "x".toByteArray()))          // unknown type
        assertNull(
            FrameDecoder.decode(
                byteArrayOf(
                    MqttFrame.TYPE_CHUNK.toByte(),
                    1,
                    2
                )
            )
        ) // truncated header
        assertNull(
            FrameDecoder.decode(
                rawChunkBytes(
                    seq = 0,
                    total = 0
                )
            )
        )                // total = 0
    }
}