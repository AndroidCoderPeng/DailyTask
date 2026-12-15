package com.pengxh.daily.app.mqtt

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MqttDefaultFilePersistence
import java.security.SecureRandom
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * MQTT 传输层：只负责连接、端点降级、断线重连与订阅。
 * 不解析业务：解密与指令分发由上层 Listener 的实现方处理（方案 7.1-7.3）。
 */
object MqttTransport {
    private const val DEBOUNCE_MILLIS = 3_000L
    private const val CONNECT_TIMEOUT_MILLIS = 10_000L

    // 默认兜底：用户未配置自有 Broker 时使用
    private val DEFAULT_ENDPOINTS = arrayOf(
        "ssl://broker.emqx.io:8883",
        "wss://broker.emqx.io:8084/mqtt",
        "wss://mqtt.eclipseprojects.io:443/mqtt"
    )

    // 断线重连的退避策略，单位秒
    private val backoffSeconds = intArrayOf(1, 2, 4, 8, 16, 30)

    interface TransportListener {
        fun onConnected()
        fun onMessageArrived(topic: String, message: MqttMessage)
        fun onConnectionLost()
        fun offlineWillPayload(): ByteArray? = null
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // 网络恢复立即重连，不进退避；3 秒防抖合并连续回调
            requestReconnect()
        }
    }

    @Volatile
    private var connecting = false
    private var lastReconnectRequestAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var endpointIndex = 0
    private var client: MqttAsyncClient? = null
    private var failureCount = 0

    @Volatile
    private var connectedUri = ""

    fun currentEndpoint(): String = connectedUri.ifEmpty { endpoints[endpointIndex] }

    private fun requestReconnect() {
        if (!started || connecting) return
        val now = System.currentTimeMillis()
        if (now - lastReconnectRequestAt < DEBOUNCE_MILLIS) return
        lastReconnectRequestAt = now
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({ connect() }, DEBOUNCE_MILLIS)
    }

    private fun connect() {
        if (roomId.isEmpty()) return
        if (connecting) return
        if (client?.isConnected == true) return
        if (!hasNetwork()) {
            LogFileManager.writeLog("无可用网络，等待网络恢复后重连")
            return
        }
        val c = scope ?: return
        connecting = true
        c.launch(Dispatchers.IO) {
            destroyClient() // 端点可能变化，client 按端点重建
            val uri = endpoints[endpointIndex]
            LogFileManager.writeLog("尝试连接 $uri")
            try {
                val persistence = MqttDefaultFilePersistence(appContext!!.filesDir.absolutePath)
                val newClient = MqttAsyncClient(uri, "dt-$deviceId", persistence)
                client = newClient
                newClient.setCallback(callback)
                newClient.connect(buildOptions()).waitForCompletion(CONNECT_TIMEOUT_MILLIS)
            } catch (e: Exception) {
                connecting = false
                LogFileManager.writeLog("连接失败 $uri，${e.stackTraceToString()}")
                endpointIndex = (endpointIndex + 1) % endpoints.size
                failureCount++
                scheduleBackoffReconnect()
            }
        }
    }

    private fun hasNetwork(): Boolean {
        val ctx = appContext ?: return false
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun isConnected(): Boolean = client?.isConnected == true

    private fun destroyClient() {
        val c = client ?: return
        client = null
        runCatching {
            c.disconnectForcibly(0, 1000)
        }
        runCatching {
            c.close()
        }
    }

    private val callback = object : MqttCallbackExtended {

        override fun connectComplete(reconnect: Boolean, serverURI: String?) {
            LogFileManager.writeLog("连接成功 $serverURI (reconnect=$reconnect)")
            connecting = false
            connectedUri = serverURI ?: ""
            failureCount = 0
            try {
                client?.subscribe("dt/$roomId/down", 1)
                LogFileManager.writeLog("已订阅 dt/$roomId/down")
                listener?.onConnected()
            } catch (e: Exception) {
                LogFileManager.writeLog("订阅失败 ${e.message}")
            }
        }

        override fun messageArrived(topic: String, message: MqttMessage) {
            listener?.onMessageArrived(topic, message)
        }

        override fun connectionLost(cause: Throwable?) {
            LogFileManager.writeLog("连接断开，${cause?.message}")
            listener?.onConnectionLost()
            if (started) {
                scheduleBackoffReconnect()
            }
        }

        override fun deliveryComplete(token: IMqttDeliveryToken?) {

        }
    }

    private fun buildOptions(): MqttConnectOptions = MqttConnectOptions().apply {
        isCleanSession = false              // 稳定 clientId 恢复会话，离线消息由 Broker 暂存
        keepAliveInterval = 60              // 兼顾 4/5G NAT 超时与省电
        connectionTimeout = 20
        maxInflight = 10                    // 多分片截图不会串行卡住
        isAutomaticReconnect = false
        listener?.offlineWillPayload()?.let {
            setWill("dt/$roomId/state", it, 1, true)
        }
        val user = AppConfig.loadString(Constant.MQTT_BROKER_USERNAME_KEY, "")
        val pass = AppConfig.loadString(Constant.MQTT_BROKER_PASSWORD_KEY, "")
        if (user.isNotEmpty()) {
            userName = user
            password = pass.toCharArray()
        }
    }

    private var reconnectJob: Job? = null

    private fun scheduleBackoffReconnect() {
        reconnectJob?.cancel()
        reconnectJob = scope?.launch(Dispatchers.IO) {
            val base = backoffSeconds[failureCount.coerceAtMost(backoffSeconds.lastIndex)]
            // ±20% 抖动，避免两端同频重连
            val jitter = (base * 1000 * (Random.nextDouble(-0.2, 0.2))).roundToInt()
            val delayMillis = (base * 1000 + jitter).coerceAtLeast(500)
            LogFileManager.writeLog("断线重连，${delayMillis}ms 后尝试连接 ${endpoints[endpointIndex]}")
            delay(delayMillis.toLong())
            connect()
        }
    }

    private var appContext: Context? = null
    private var endpoints: Array<String> = DEFAULT_ENDPOINTS
    private var scope: CoroutineScope? = null
    private var roomId = ""
    private var listener: TransportListener? = null
    private var deviceId = ""
    private var started = false

    /**
     * roomId 为空（未配对）时只注册网络监听不连接。
     */
    fun start(
        context: Context,
        scope: CoroutineScope,
        roomId: String,
        listener: TransportListener
    ) {
        this.appContext = context.applicationContext
        this.endpoints = buildEndpoints()
        this.scope = scope
        this.roomId = roomId
        this.listener = listener
        this.deviceId = ensureDeviceId()
        this.started = true

        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(networkCallback)

        if (roomId.isEmpty()) {
            LogFileManager.writeLog("未配对，跳过 MQTT 连接")
            return
        }
        connect()
    }

    /**
     * 构建 MQTT 连接端点列表
     */
    private fun buildEndpoints(): Array<String> {
        val host = AppConfig.loadString(Constant.MQTT_BROKER_HOST_KEY, "")
        val port = AppConfig.loadString(Constant.MQTT_BROKER_PORT_KEY, "")
        if (host.isEmpty() || port.isEmpty()) return DEFAULT_ENDPOINTS
        // BYO 模式（自带IP）下只连用户自有服务器：回退公共 Broker 会让配对双方连到不同 Broker，消息永远收不到
        return arrayOf("ssl://$host:$port")
    }

    private fun ensureDeviceId(): String {
        var id = AppConfig.loadString(Constant.MQTT_DEVICE_ID_KEY, "")
        if (id.isEmpty()) {
            val bytes = ByteArray(16).also {
                SecureRandom().nextBytes(it)
            }
            id = bytes.joinToString("") { "%02x".format(it) }
            AppConfig.saveString(Constant.MQTT_DEVICE_ID_KEY, id)
            LogFileManager.writeLog("生成本机标识 $id")
        }
        return id
    }

    /**
     * 发布密文载荷（QoS 1，可选择 retained）。未连接或发布超时返回 false，
     */
    fun publish(
        topic: String,
        payload: ByteArray,
        qos: Int = 1,
        retained: Boolean = false
    ): Boolean {
        val c = client ?: return false
        return try {
            val message = MqttMessage(payload).apply {
                this.qos = qos
                isRetained = retained
            }
            c.publish(topic, message).waitForCompletion(CONNECT_TIMEOUT_MILLIS)
            true
        } catch (e: Exception) {
            LogFileManager.writeLog("发布失败 $topic，${e::class.simpleName}: ${e.message}")
            false
        }
    }

    fun stop(context: Context) {
        started = false
        reconnectJob?.cancel()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        runCatching {
            cm.unregisterNetworkCallback(networkCallback)
        }
        destroyClient()
    }
}