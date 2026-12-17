package com.pengxh.daily.app.mqtt

import android.content.Context
import android.os.BatteryManager
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.pengxh.daily.app.DailyTaskApplication
import com.pengxh.daily.app.extensions.hexToBytes
import com.pengxh.daily.app.extensions.notificationEnable
import com.pengxh.daily.app.mqtt.codec.MqttCipher
import com.pengxh.daily.app.mqtt.codec.MqttCounterStore
import com.pengxh.daily.app.mqtt.codec.MqttFrame
import com.pengxh.daily.app.mqtt.protocol.CommandFrame
import com.pengxh.daily.app.mqtt.protocol.CommandPolicy
import com.pengxh.daily.app.mqtt.protocol.EventFrame
import com.pengxh.daily.app.sqlite.DatabaseWrapper
import com.pengxh.daily.app.sqlite.bean.RemoteCommandBean
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import com.pengxh.daily.app.utils.ProjectionSession
import com.pengxh.daily.app.utils.TaskScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.MqttMessage
import java.security.SecureRandom
import kotlin.math.abs

/**
 * 指令分发（方案 8.2）：
 * 完整校验链
 *  - 解密 →
 *  - 分帧 →
 *  - 信封解析 →
 *  - 版本/目标/白名单/时间窗校验 →
 *  - cmdId 去重 →
 *  - 回 ACKED。
 *
 * 业务执行（AutomationGate 排队 → RUNNING → 终态）在 4d 接入。
 */
object RemoteCommandDispatcher : MqttTransport.TransportListener {

    private const val TIME_WINDOW_MILLIS = 5 * 60 * 1000L
    private const val STATE_REFRESH_INTERVAL_MILLIS = 5 * 60 * 1000L
    private const val MAX_PENDING_EVENTS = 20

    private var scope: CoroutineScope? = null
    private var cipher: MqttCipher? = null
    private var roomId = ""
    private var stateJob: Job? = null

    private val _pairedEvents = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val pairedEvents = _pairedEvents.asSharedFlow()

    /**
     * 服务启动时调用。受控端是二维码生成方，未进过绑定页时 psk 为空、cipher 为 null
     */
    fun attach(scope: CoroutineScope, roomId: String, psk: String) {
        this.scope = scope
        this.roomId = roomId
        this.cipher = if (psk.isNotEmpty()) {
            MqttCipher(psk.hexToBytes(), roomId, MqttCounterStore())
        } else {
            null
        }
    }

    /**
     * 配对凭据轮换后立即生效：重建 cipher 并用新凭据重连，无需重启进程。
     * scope 为 null 表示前台服务未运行，此时无连接可切，等服务 onCreate 读最新凭据即可。
     */
    fun rebind(context: Context) {
        val s = scope ?: return
        val newRoomId = AppConfig.loadString(Constant.MQTT_ROOM_ID_KEY, "")
        val newPsk = AppConfig.loadString(Constant.MQTT_PSK_KEY, "")
        attach(s, newRoomId, newPsk)
        MqttTransport.stop(context)
        MqttTransport.start(context, s, newRoomId, this)
    }

    private fun execId(): String = AppConfig.loadString(Constant.MQTT_DEVICE_ID_KEY, "")

    override fun onConnected() {
        // 方案 3.2 第 4 步：每次连接成功发布一次 HELLO（指令端收到后确认受控端在线）
        val payload = JsonObject().apply {
            addProperty("cmd", "HELLO")
            add("args", JsonObject().apply {
                addProperty("execId", execId())
                addProperty("proto", 1)
            })
        }
        publishUp(payload.toString())
        publishState(online = true)
        startStateRefreshLoop()
        scope?.launch(Dispatchers.IO) {
            flushPendingEvents()
        }
    }

    // 连接恢复后按序补发；单条失败放回队头并终止本轮，等下次重连再试
    private fun flushPendingEvents() {
        val cip = cipher ?: return
        while (true) {
            val next = synchronized(pendingEvents) {
                if (pendingEvents.isEmpty()) return
                pendingEvents.removeFirst()
            }
            if (!sendEventNow(cip, next)) {
                synchronized(pendingEvents) {
                    pendingEvents.addFirst(next)
                }
                return
            }
            LogFileManager.writeLog("补发待发事件：${next.event} ${next.title}")
        }
    }

    private fun publishState(online: Boolean) {
        val cip = cipher ?: return
        val sealed =
            cip.seal(MqttFrame.buildMessage(buildStateJson(online).toString()), Direction.UP)
        if (!MqttTransport.publish("dt/$roomId/state", sealed, retained = true)) {
            LogFileManager.writeLog("状态快照发布失败（未连接或超时）")
        }
    }

    /**
     * 服务停止前调用：正常断开不会触发 LWT（MQTT 规范），必须先主动发布 offline 快照，
     * 否则 retained state 残留 online=true，指令端会误判在线。
     */
    fun publishOfflineState() {
        if (cipher == null || !MqttTransport.isConnected()) return
        publishState(online = false)
    }

    private data class PendingEvent(
        val event: String,
        val title: String,
        val text: String,
        val imagePath: String?
    )

    private val pendingEvents = ArrayDeque<PendingEvent>()

    /**
     * 发布主动事件（消息渠道选择 MQTT 时使用：定时打卡结果、任务通知、告警）。
     * 未连接或发布失败时入队，重连后由 flushPendingEvents 按序补发；
     * 返回 false 仅表示无法受理（未配对/未生成凭据）。
     */
    fun publishEvent(
        event: String,
        title: String,
        text: String,
        imagePath: String? = null
    ): Boolean {
        val cip = cipher ?: return false
        val pending = PendingEvent(event, title, text, imagePath)
        if (!MqttTransport.isConnected()) {
            return enqueuePending(pending)
        }
        if (!sendEventNow(cip, pending)) {
            return enqueuePending(pending)
        }
        return true
    }

    private fun enqueuePending(event: PendingEvent): Boolean {
        synchronized(pendingEvents) {
            if (pendingEvents.size >= MAX_PENDING_EVENTS) {
                val dropped = pendingEvents.removeFirst()
                LogFileManager.writeLog("待发事件队列已满，丢弃最早一条：${dropped.event} ${dropped.title}")
            }
            pendingEvents.addLast(event)
        }
        LogFileManager.writeLog("事件已入待发队列：${event.event} ${event.title}")
        return true
    }

    private fun sendEventNow(cip: MqttCipher, pending: PendingEvent): Boolean {
        val upload = pending.imagePath?.let {
            MqttImageChunker.chunkFile(it)
        }

        val msgId = ByteArray(MqttFrame.MSG_ID_BYTES).also { SecureRandom().nextBytes(it) }
        val imageMeta = upload?.let {
            JsonObject().apply {
                addProperty("msgId", msgId.joinToString("") { "%02x".format(it) })
                addProperty("width", it.width)
                addProperty("height", it.height)
                addProperty("size", it.totalBytes)
                addProperty("total", it.chunks.size)
            }
        }

        val sealed = cip.seal(
            MqttFrame.buildMessage(
                EventFrame.of(
                    pending.event,
                    pending.title,
                    pending.text,
                    imageMeta
                )
            ),
            Direction.UP
        )
        if (!MqttTransport.publish("dt/$roomId/up", sealed)) {
            LogFileManager.writeLog("事件发布失败（未连接或超时）")
            return false
        }

        upload?.chunks?.forEachIndexed { seq, part ->
            publishUpFrame(MqttFrame.buildChunk(msgId, seq, upload.chunks.size, part))
        }
        return true
    }

    private fun startStateRefreshLoop() {
        stateJob?.cancel()
        stateJob = scope?.launch(Dispatchers.IO) {
            while (isActive) {
                delay(STATE_REFRESH_INTERVAL_MILLIS)
                publishState(online = true)
            }
        }
    }

    override fun onMessageArrived(topic: String, message: MqttMessage) {
        LogFileManager.writeLog("收到消息 topic=$topic 期望=dt/$roomId/down cipher=${cipher != null}")
        val c = scope ?: return
        if (cipher == null || topic != "dt/$roomId/down") return
        c.launch(Dispatchers.IO) {
            handleDown(message.payload)
        }
    }

    override fun onConnectionLost() {
        stateJob?.cancel()
    }

    override fun offlineWillPayload(): ByteArray? {
        val cip = cipher ?: return null
        return cip.seal(MqttFrame.buildMessage(buildStateJson(false).toString()), Direction.UP)
    }

    private fun publishUp(json: String) {
        val cip = cipher ?: return
        val sealed = cip.seal(MqttFrame.buildMessage(json), Direction.UP)
        if (!MqttTransport.publish("dt/$roomId/up", sealed)) {
            LogFileManager.writeLog("回执发布失败（未连接或超时）")
        }
    }

    private fun publishUpFrame(frameBytes: ByteArray) {
        val cip = cipher ?: return
        val sealed = cip.seal(frameBytes, Direction.UP)
        if (!MqttTransport.publish("dt/$roomId/up", sealed)) {
            LogFileManager.writeLog("分片发布失败（未连接或超时）")
        }
    }

    private fun handleDown(payload: ByteArray) {
        val cip = cipher ?: return

        // 1. 解密 + AAD 校验 + 分帧（MqttCipher.open 内部已完成帧解码；失败 = 对端无 psk 或报文被篡改）
        val decoded = cip.open(payload, Direction.DOWN)
        if (decoded == null) {
            LogFileManager.writeLog("指令解密失败，已丢弃")
            return
        }

        // 2. 非消息帧（如分片帧）不该出现在 down 主题，丢弃
        if (decoded !is MqttFrame.Message) {
            LogFileManager.writeLog("down 主题收到非消息帧，已丢弃")
            return
        }

        // 3. 信封解析（从这里起与原代码相同）
        val json = runCatching { JsonParser.parseString(decoded.json).asJsonObject }.getOrNull()
        if (json == null) {
            LogFileManager.writeLog("控制帧 JSON 非法，已丢弃")
            return
        }

        val frame = CommandFrame.parse(json)
        if (frame == null) {
            LogFileManager.writeLog("指令信封字段缺失，已丢弃")
            return
        }

        // 4. 版本校验
        if (frame.v != CommandFrame.CURRENT_VERSION) {
            reply(frame, "UNSUPPORTED", "协议版本不支持")
            return
        }

        // 5. 目标校验：to 不匹配本机即丢弃（方案 5.2）
        if (frame.to != execId()) {
            LogFileManager.writeLog("to 不匹配本机，丢弃 from=${frame.from} cmd=${frame.cmd}")
            return
        }

        // 6 首次确认归属本机的有效通信 → 置位配对状态并记录指令端标识（方案 3.2 第 5 步）
        markPaired(frame.from)

        // 7. 白名单校验：未知命令回 UNSUPPORTED，绝不执行
        val policy = CommandPolicy.of(frame.cmd)
        if (policy == null) {
            reply(frame, "UNSUPPORTED", "未知命令 ${frame.cmd}")
            return
        }

        // 8. 时间窗校验（方案 6.4，±5 分钟）
        val now = System.currentTimeMillis()
        if (abs(now - frame.ts) > TIME_WINDOW_MILLIS) {
            reply(frame, "FAILED", "指令已过期，请检查双端时间")
            return
        }

        // 9. cmdId 去重（方案 5.7）：已存在 → 终态重发终态 / 进行中重发当前 state，不重复执行
        val existing = DatabaseWrapper.queryRemoteCommand(frame.cmdId)
        if (existing != null) {
            reply(frame, existing.state, "指令重复，重发状态")
            return
        }

        // 9.5 CLOCK_IN 额外护栏：同一设备 60 秒内只接受一次（方案 5.7）
        if (frame.cmd == CommandPolicy.CLOCK_IN.cmd) {
            val last = AppConfig.loadLong(Constant.MQTT_LAST_CLOCK_IN_AT_KEY, 0L)
            if (now - last < 60_000L) {
                LogFileManager.writeLog("CLOCK_IN 60 秒护栏触发，已拒绝 cmdId=${frame.cmdId}")
                reply(frame, "FAILED", "打卡指令过于频繁，请稍后再试")
                return
            }
            AppConfig.saveLong(Constant.MQTT_LAST_CLOCK_IN_AT_KEY, now)
        }

        // 10. 落库 ACKED 并回执；业务执行在 4d 接入
        val bean = RemoteCommandBean().apply {
            cmdId = frame.cmdId
            cmd = frame.cmd
            argsJson = frame.args.toString()
            state = "ACKED"
            receivedAt = now
            finishedAt = null
        }
        DatabaseWrapper.insertRemoteCommand(bean)
        reply(frame, "ACKED", "指令已接收")

        // 11. 业务执行：RUNNING → 终态，落库状态与回执闭环（方案 8.2）
        val c = scope ?: return
        c.launch(Dispatchers.IO) {
            var running = false
            try {
                val outcome = RemoteCommandExecutor.execute(frame) {
                    if (!running) {
                        running = true
                        DatabaseWrapper.updateRemoteCommandState(frame.cmdId, "RUNNING", null)
                        reply(frame, "RUNNING", "指令执行中")
                    }
                }
                val finalState = if (outcome.success) "SUCCESS" else "FAILED"
                DatabaseWrapper.updateRemoteCommandState(
                    frame.cmdId, finalState, System.currentTimeMillis()
                )
                val upload = if (outcome.success) {
                    outcome.imagePath?.let { MqttImageChunker.chunkFile(it) }
                } else null

                if (upload != null) {
                    // 元信息附着在 SUCCESS 回执上，先于分片到达（方案 5.5 第 5 条）
                    val msgId = ByteArray(MqttFrame.MSG_ID_BYTES).also {
                        SecureRandom().nextBytes(it)
                    }
                    val imageMeta = JsonObject().apply {
                        addProperty("msgId", msgId.joinToString("") { "%02x".format(it) })
                        addProperty("width", upload.width)
                        addProperty("height", upload.height)
                        addProperty("size", upload.totalBytes)
                        addProperty("total", upload.chunks.size)
                    }
                    reply(frame, finalState, outcome.text, imageMeta)

                    // 紧跟其后按序发布分片数据帧（方案 5.5 第 3 条）
                    upload.chunks.forEachIndexed { seq, part ->
                        val chunk = MqttFrame.buildChunk(msgId, seq, upload.chunks.size, part)
                        publishUpFrame(chunk)
                    }
                    LogFileManager.writeLog("截图分片已发布 total=${upload.chunks.size} size=${upload.totalBytes}")
                } else {
                    reply(frame, finalState, outcome.text)
                }
                publishState(online = true)
                LogFileManager.writeLog("指令执行结束 $finalState cmd=${frame.cmd} cmdId=${frame.cmdId}")
            } catch (e: Exception) {
                LogFileManager.writeLog("指令执行异常 cmdId=${frame.cmdId}，${e::class.simpleName}: ${e.message}")
                runCatching {
                    DatabaseWrapper.updateRemoteCommandState(
                        frame.cmdId,
                        "FAILED",
                        System.currentTimeMillis()
                    )
                }
                runCatching {
                    reply(frame, "FAILED", "指令执行异常")
                }
                runCatching {
                    publishState(online = true)
                }
            }
        }
    }

    private fun markPaired(from: String) {
        if (AppConfig.loadBoolean(Constant.MQTT_PAIRED_KEY, false)) {
            return
        }
        AppConfig.saveBoolean(Constant.MQTT_PAIRED_KEY, true)
        AppConfig.saveString(Constant.MQTT_CTL_ID_KEY, from)
        LogFileManager.writeLog("首次收到有效通信，配对完成 ctlId=$from")
        _pairedEvents.tryEmit(from)
    }

    private fun reply(frame: CommandFrame, state: String, text: String, image: JsonObject? = null) {
        val receipt = CommandFrame.receipt(
            from = execId(),
            to = frame.from,
            re = frame.cmdId,
            state = state,
            text = text,
            ts = System.currentTimeMillis(),
            n = 0L
        )
        if (image != null) receipt.add("image", image)
        publishUp(receipt.toString())
    }

    // 方案 7.4：状态快照密文版；在线时每 5 分钟刷新，异常掉线由 LWT 覆盖
    private fun buildStateJson(online: Boolean): JsonObject {
        val app = DailyTaskApplication.get()
        val battery = app.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        return JsonObject().apply {
            addProperty("online", online)
            addProperty("execId", execId())
            addProperty("proto", 1)
            addProperty("taskRunning", TaskScheduler.isRunning())
            addProperty("notifListener", app.notificationEnable())
            addProperty("projection", ProjectionSession.isStateActive())
            addProperty("battery", battery)
            addProperty("endpoint", MqttTransport.currentEndpoint())
            addProperty("ts", System.currentTimeMillis())
        }
    }
}