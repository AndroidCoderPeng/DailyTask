package com.pengxh.daily.app.ui

import android.graphics.Color
import android.os.Bundle
import android.text.format.DateFormat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.pengxh.daily.app.R
import com.pengxh.daily.app.base.KotlinBaseActivity
import com.pengxh.daily.app.databinding.ActivityMqttServerConfigBinding
import com.pengxh.daily.app.extensions.show
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.Date

/**
 * MQTT 服务器配置（方案 1.3）：用户自备 EMQX Cloud Serverless 等托管实例。
 * 测试连接成功才保存；配置后绑定页二维码携带该服务器信息，
 * 指令端扫码即得。留空则走默认公共实例，保存并重启应用后生效。
 */
class MqttServerConfigActivity : KotlinBaseActivity<ActivityMqttServerConfigBinding>() {

    companion object {
        private const val TEST_CONNECT_TIMEOUT_MILLIS = 10_000L
    }

    override fun initViewBinding(): ActivityMqttServerConfigBinding {
        return ActivityMqttServerConfigBinding.inflate(layoutInflater)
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
        binding.hostView.setText(AppConfig.loadString(Constant.MQTT_BROKER_HOST_KEY, ""))
        binding.portView.setText(AppConfig.loadString(Constant.MQTT_BROKER_PORT_KEY, ""))
        binding.usernameView.setText(AppConfig.loadString(Constant.MQTT_BROKER_USERNAME_KEY, ""))
        binding.passwordView.setText(AppConfig.loadString(Constant.MQTT_BROKER_PASSWORD_KEY, ""))
        refreshStateViews()
    }

    private fun refreshStateViews() {
        val configured = AppConfig.loadString(Constant.MQTT_BROKER_HOST_KEY, "").isNotEmpty()
        binding.stateTextView.text = if (configured) "已配置" else "未配置"
        binding.stateTextView.setTextColor(
            if (configured) getColor(R.color.theme_color) else getColor(R.color.text_secondary_color)
        )
        if (configured) {
            val savedAt = AppConfig.loadLong(Constant.MQTT_BROKER_SAVED_AT_KEY, 0L)
            binding.updateTimeView.text =
                if (savedAt > 0L) {
                    "配置保存于 ${DateFormat.format("yyyy-MM-dd HH:mm", Date(savedAt))}"
                } else {
                    "配置保存于本机"
                }
        }
    }

    override fun observeRequestState() {

    }

    override fun initEvent() {
        binding.testButton.setOnClickListener {
            runConnectionTest()
        }

        binding.resetServerButton.setOnClickListener {
            AppConfig.saveString(Constant.MQTT_BROKER_HOST_KEY, "")
            AppConfig.saveString(Constant.MQTT_BROKER_PORT_KEY, "")
            AppConfig.saveString(Constant.MQTT_BROKER_USERNAME_KEY, "")
            AppConfig.saveString(Constant.MQTT_BROKER_PASSWORD_KEY, "")
            AppConfig.saveLong(Constant.MQTT_BROKER_SAVED_AT_KEY, 0L)
            // 清空输入框 + 刷新状态
            binding.hostView.setText("")
            binding.portView.setText("")
            binding.usernameView.setText("")
            binding.passwordView.setText("")
            binding.updateTimeView.text = "测试连接成功后才保存"
            refreshStateViews()
            LogFileManager.writeLog("MQTT 服务器配置已恢复默认公共实例")
            "已恢复默认公共服务器，重启应用后生效".show(this)
        }

    }

    private fun runConnectionTest() {
        val host = binding.hostView.text.toString().trim()
        if (host.isEmpty()) {
            binding.hostView.shakeIfEmpty()
            "请填写服务器地址".show(this)
            return
        }
        val portText = binding.portView.text.toString().trim()
        val port = if (portText.isEmpty()) 8883 else portText.toIntOrNull() ?: run {
            binding.portView.shakeIfEmpty()
            "端口格式不正确".show(this)
            return
        }

        val username = binding.usernameView.text.toString().trim()
        val password = binding.passwordView.text.toString()

        binding.testButton.isEnabled = false
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                testConnection(host, port, username, password)
            }
            binding.testButton.isEnabled = true
            if (!ok) {
                "连接失败，请检查地址/端口/凭据".show(this@MqttServerConfigActivity)
                return@launch
            }

            // 测试连接成功才保存（与消息渠道页约定一致）
            AppConfig.saveString(Constant.MQTT_BROKER_HOST_KEY, host)
            AppConfig.saveString(Constant.MQTT_BROKER_PORT_KEY, port.toString())
            AppConfig.saveString(Constant.MQTT_BROKER_USERNAME_KEY, username)
            AppConfig.saveString(Constant.MQTT_BROKER_PASSWORD_KEY, password)
            AppConfig.saveLong(Constant.MQTT_BROKER_SAVED_AT_KEY, System.currentTimeMillis())
            LogFileManager.writeLog("MQTT 服务器配置已保存 host=$host")
            "连接成功，配置已保存".show(this@MqttServerConfigActivity)
            refreshStateViews()
        }
    }

    private fun testConnection(host: String, port: Int, username: String, pwd: String): Boolean {
        var client: MqttAsyncClient? = null
        return try {
            client = MqttAsyncClient(
                "ssl://$host:$port",
                "dt-${System.currentTimeMillis()}",
                MemoryPersistence()
            )
            val options = MqttConnectOptions().apply {
                isCleanSession = true
                connectionTimeout = 10
                if (username.isNotEmpty()) {
                    userName = username
                    password = pwd.toCharArray()
                }
            }
            client.connect(options).waitForCompletion(TEST_CONNECT_TIMEOUT_MILLIS)
            client.disconnect()
            true
        } catch (e: Exception) {
            LogFileManager.writeLog("连接测试失败 $host:$port，${e::class.simpleName}: ${e.message}")
            false
        } finally {
            runCatching {
                client?.close()
            }
        }
    }
}