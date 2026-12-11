package com.pengxh.daily.app

import com.pengxh.daily.app.mqtt.CounterStore
import com.pengxh.daily.app.mqtt.Direction
import com.pengxh.daily.app.mqtt.codec.MqttCipher
import com.pengxh.daily.app.mqtt.codec.MqttFrame
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertNotNull
import junit.framework.TestCase.assertNull
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class MqttCipherTest {
    private class MemoryCounterStore : CounterStore {
        private val counter = AtomicLong(0)
        override fun next(): Long = counter.incrementAndGet()
    }

    private fun newCipher(window: Int = 64) =
        MqttCipher(ByteArray(32) { it.toByte() }, "debug-test-room", MemoryCounterStore(), window)

    private val down = Direction.DOWN
    private val up = Direction.UP

    @Test
    fun sealAndOpenControlFrameRoundTrip() {
        val sender = newCipher()
        val receiver = newCipher()
        val json = """{"cmd":"STATUS","cmdId":"01J8Z3K4Q9"}"""
        val opened =
            receiver.open(
                sender.seal(MqttFrame.buildControl(json), down),
                down
            ) as MqttFrame.CommandFrame
        assertEquals(json, opened.json)
    }

    @Test
    fun sealAndOpenDataFrameRoundTrip() {
        val sender = newCipher()
        val receiver = newCipher()
        val msgId = ByteArray(16) { it.toByte() }
        val payload = ByteArray(3) { 9 }
        val frame = MqttFrame.buildData(msgId, 0, 2, payload)
        val opened = receiver.open(sender.seal(frame, down), down) as MqttFrame.DataFrame
        assertArrayEquals(
            frame,
            MqttFrame.buildData(opened.msgId, opened.seq, opened.total, opened.payload)
        )
    }

    @Test
    fun tamperedHeaderFailsToOpen() {
        val sender = newCipher()
        val receiver = newCipher()
        val envelope = sender.seal(MqttFrame.buildControl("{}"), down)
        val tampered = envelope.copyOf().also { it[3] = (it[3].toInt() xor 0x01).toByte() }
        assertNull(receiver.open(tampered, down))
    }

    @Test
    fun tamperedCiphertextFailsToOpen() {
        val sender = newCipher()
        val receiver = newCipher()
        val envelope = sender.seal(MqttFrame.buildControl("{}"), down)
        val tampered = envelope.copyOf().also {
            it[envelope.size - 1] = (it[envelope.size - 1].toInt() xor 0x01).toByte()
        }
        assertNull(receiver.open(tampered, down))
    }

    @Test
    fun wrongDirectionKeyFailsToOpen() {
        val sender = newCipher()
        val receiver = newCipher()
        val envelope = sender.seal(MqttFrame.buildControl("hi"), down)
        assertNull(receiver.open(envelope, up)) // 用 up 方向的密钥解 down 的封套必败
    }

    @Test
    fun duplicateEnvelopeRejected() {
        val sender = newCipher()
        val receiver = newCipher()
        val envelope = sender.seal(MqttFrame.buildControl("1"), down)
        assertNotNull(receiver.open(envelope, down))
        assertNull(receiver.open(envelope, down))
    }

    @Test
    fun envelopeOlderThanWindowRejected() {
        val sender = newCipher(window = 4)
        val receiver = newCipher(window = 4)
        val envelopes = (1..6).map { sender.seal(MqttFrame.buildControl(it.toString()), down) }
        assertNotNull(receiver.open(envelopes[5], down))  // n=6，lastN 推进到 6
        assertNull(receiver.open(envelopes[0], down))     // n=1 <= 6-4，超出窗口
        assertNotNull(receiver.open(envelopes[3], down))  // n=4 在窗口内且未见 → 乱序放行
    }
}