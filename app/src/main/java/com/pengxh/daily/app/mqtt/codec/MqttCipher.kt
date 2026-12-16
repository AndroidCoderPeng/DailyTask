package com.pengxh.daily.app.mqtt.codec

import com.pengxh.daily.app.mqtt.CounterStore
import com.pengxh.daily.app.mqtt.Direction
import com.pengxh.daily.app.mqtt.ReplayWindow
import com.pengxh.daily.app.utils.LogFileManager
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 端到端加密（方案 6.1-6.3）：HKDF 按 down/up 方向派生密钥，
 * AES-GCM 封套 = 版本(1B) + 计数器(8B BE) + 密文‖Tag；AAD 绑定信封头。
 */
class MqttCipher(
    psk: ByteArray,
    roomId: String,
    private val counterStore: CounterStore,
    replayWindowSize: Int = 64
) {
    private val keys = mapOf(
        Direction.DOWN to SecretKeySpec(
            hkdf(psk, roomId.toByteArray(Charsets.UTF_8), "dt/v1/down".toByteArray(Charsets.UTF_8)),
            "AES"
        ),
        Direction.UP to SecretKeySpec(
            hkdf(psk, roomId.toByteArray(Charsets.UTF_8), "dt/v1/up".toByteArray(Charsets.UTF_8)),
            "AES"
        )
    )

    private val replayWindows = mapOf(
        Direction.DOWN to ReplayWindow(replayWindowSize),
        Direction.UP to ReplayWindow(replayWindowSize)
    )

    // 加密帧字节为封套
    fun seal(frame: ByteArray, direction: Direction): ByteArray {
        val n = counterStore.next()
        val header = ByteBuffer.allocate(HEADER_BYTES)
            .put(VERSION.toByte())
            .putLong(n).array()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE, keys.getValue(direction),
            GCMParameterSpec(GCM_TAG_BITS, nonceOf(n))
        )
        cipher.updateAAD(header)
        return header + cipher.doFinal(frame)
    }

    // 校验版本 → 认证解密 → 重放窗口 → 帧解码；任一步失败返回 null
    fun open(envelope: ByteArray, direction: Direction): MqttFrame? {
        if (envelope.size < HEADER_BYTES + GCM_TAG_BYTES) return null
        if (envelope[0].toInt() != VERSION) return null
        val n = ByteBuffer.wrap(envelope, 1, 8).long

        val plain = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                keys.getValue(direction),
                GCMParameterSpec(GCM_TAG_BITS, nonceOf(n))
            )
            cipher.updateAAD(envelope.copyOfRange(0, HEADER_BYTES))
            cipher.doFinal(envelope, HEADER_BYTES, envelope.size - HEADER_BYTES)
        } catch (_: Exception) {
            LogFileManager.writeLog("open DOWN 认证失败 n=$n")
            return null
        }
        if (!replayWindows.getValue(direction).accept(n)) {
            LogFileManager.writeLog("open DOWN 重放拒绝 n=$n")
            return null
        }
        return FrameDecoder.decode(plain)
    }

    private fun nonceOf(n: Long): ByteArray {
        return ByteBuffer.allocate(NONCE_BYTES).putInt(0).putLong(n).array()
    }

    companion object {
        private const val VERSION = 1
        private const val HEADER_BYTES = 1 + 8
        private const val NONCE_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        // HKDF-SHA256 密钥派生
        private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            val out = ByteArray(32)
            var t = ByteArray(0)
            var pos = 0
            var counter = 1
            while (pos < out.size) {
                mac.update(t)
                mac.update(info)
                mac.update(counter.toByte())
                t = mac.doFinal()
                val n = minOf(t.size, out.size - pos)
                System.arraycopy(t, 0, out, pos, n)
                pos += n
                counter++
            }
            return out
        }
    }
}