package com.pengxh.daily.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.gson.JsonObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.pengxh.daily.app.R
import com.pengxh.daily.app.base.KotlinBaseActivity
import com.pengxh.daily.app.databinding.ActivityMqttBindingBinding
import com.pengxh.daily.app.extensions.showCustomDialog
import com.pengxh.daily.app.mqtt.RemoteCommandDispatcher
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * 设备绑定页：生成并展示配对二维码（方案 3.2）。
 * 受控端是二维码生成方，首次进入生成 roomId/psk 并持久化，重装前不变；
 * 「重置配对」轮换 roomId/psk，已绑定的指令端需重新扫码。
 */
class MqttBindingActivity : KotlinBaseActivity<ActivityMqttBindingBinding>() {

    companion object {
        private const val QR_SIZE = 512
    }

    override fun initViewBinding(): ActivityMqttBindingBinding {
        return ActivityMqttBindingBinding.inflate(layoutInflater)
    }

    override fun setupTopBarLayout() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, systemBars.top, view.paddingRight, systemBars.bottom)
            insets
        }

        WindowInsetsControllerCompat(window, binding.rootView).isAppearanceLightStatusBars = true
        binding.toolbar.setNavigationOnClickListener { finish() }
    }

    override fun initOnCreate(savedInstanceState: Bundle?) {
        renderQrCode()
        renderPairStatus()
        lifecycleScope.launch {
            RemoteCommandDispatcher.pairedEvents.collect {
                renderPairStatus()
            }
        }
    }

    private fun renderQrCode() {
        val (roomId, psk) = ensurePairing()
        val host = AppConfig.loadString(Constant.MQTT_BROKER_HOST_KEY, "")
        val port = AppConfig.loadString(Constant.MQTT_BROKER_PORT_KEY, "").ifEmpty { "8883" }
        val username = AppConfig.loadString(Constant.MQTT_BROKER_USERNAME_KEY, "")
        val password = AppConfig.loadString(Constant.MQTT_BROKER_PASSWORD_KEY, "")

        val payload = JsonObject().apply {
            addProperty("v", 1)
            addProperty("roomId", roomId)
            addProperty("psk", psk)
            addProperty("execId", AppConfig.loadString(Constant.MQTT_DEVICE_ID_KEY, ""))
            addProperty("role", "executor")
            addProperty(
                "broker", if (host.isEmpty()) "ssl://broker.emqx.io:8883" else "ssl://$host:$port"
            )
            if (host.isNotEmpty() && username.isNotEmpty()) {
                addProperty("username", username)
                addProperty("password", password)
            }
        }.toString()
        binding.qrImageView.setImageBitmap(encodeQr(payload))
    }

    private fun ensurePairing(): Pair<String, String> {
        val roomId = AppConfig.loadString(Constant.MQTT_ROOM_ID_KEY, "")
        val psk = AppConfig.loadString(Constant.MQTT_PSK_KEY, "")
        if (roomId.isNotEmpty() && psk.isNotEmpty()) return roomId to psk

        val newRoomId = randomHex(16)
        val newPsk = randomHex(32)
        AppConfig.saveString(Constant.MQTT_ROOM_ID_KEY, newRoomId)
        AppConfig.saveString(Constant.MQTT_PSK_KEY, newPsk)
        LogFileManager.writeLog("生成配对凭据 roomId=$newRoomId")
        return newRoomId to newPsk
    }

    private fun randomHex(byteCount: Int): String {
        return ByteArray(byteCount)
            .also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
    }

    private fun encodeQr(content: String): Bitmap {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 1
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, QR_SIZE, QR_SIZE, hints)
        val pixels = IntArray(QR_SIZE * QR_SIZE)
        for (y in 0 until QR_SIZE) {
            for (x in 0 until QR_SIZE) {
                pixels[y * QR_SIZE + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, QR_SIZE, QR_SIZE, Bitmap.Config.ARGB_8888)
    }

    private fun renderPairStatus() {
        val paired = AppConfig.loadBoolean(Constant.MQTT_PAIRED_KEY, false)
        binding.pairStatusView.text = if (paired) "已配对，指令端已连接" else "等待指令端扫码绑定"
        binding.pairStatusView.setTextColor(
            getColor(if (paired) R.color.theme_color else R.color.text_secondary_color)
        )
    }

    override fun observeRequestState() {

    }

    override fun initEvent() {
        binding.resetPairingButton.setOnClickListener {
            showCustomDialog(R.layout.dialog_reset_pair) { view, dialog ->
                view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                    resetPairing()
                    dialog.dismiss()
                }
                view.findViewById<MaterialButton>(R.id.cancelButton).setOnClickListener {
                    dialog.dismiss()
                }
            }
        }
    }

    private fun resetPairing() {
        val roomId = randomHex(16)
        val psk = randomHex(32)
        AppConfig.saveString(Constant.MQTT_ROOM_ID_KEY, roomId)
        AppConfig.saveString(Constant.MQTT_PSK_KEY, psk)
        AppConfig.saveBoolean(Constant.MQTT_PAIRED_KEY, false)   // 通道凭据已轮换，旧配对作废
        LogFileManager.writeLog("重置配对凭据 roomId=$roomId")
        renderQrCode()
        renderPairStatus()
        RemoteCommandDispatcher.rebind(this)
    }
}