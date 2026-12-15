package com.pengxh.daily.app.mqtt

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.pengxh.daily.app.extensions.hexToBytes
import com.pengxh.daily.app.mqtt.codec.MqttCipher
import com.pengxh.daily.app.mqtt.codec.MqttCounterStore
import com.pengxh.daily.app.mqtt.codec.MqttFrame
import com.pengxh.daily.app.mqtt.protocol.CommandFrame
import com.pengxh.daily.app.mqtt.protocol.CommandPolicy
import com.pengxh.daily.app.sqlite.DatabaseWrapper
import com.pengxh.daily.app.sqlite.bean.RemoteCommandBean
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.MqttMessage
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

    private var scope: CoroutineScope? = null
    private var cipher: MqttCipher? = null
    private var roomId = ""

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
    }

    override fun onMessageArrived(topic: String, message: MqttMessage) {
        val c = scope ?: return
        if (cipher == null || topic != "dt/$roomId/down") return
        c.launch(Dispatchers.IO) {
            handleDown(message.payload)
        }
    }

    override fun onConnectionLost() {

    }

    private fun publishUp(json: String) {
        val cip = cipher ?: return
        val sealed = cip.seal(MqttFrame.buildMessage(json), Direction.UP)
        if (!MqttTransport.publish("dt/$roomId/up", sealed)) {
            LogFileManager.writeLog("回执发布失败（未连接或超时）")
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

        // 4. 首次有效通信 → 置位配对状态并记录指令端标识（方案 3.2 第 5 步）
        markPaired(json.get("from")?.takeIf { it.isJsonPrimitive }?.asString ?: "")

        val frame = CommandFrame.parse(json)
        if (frame == null) {
            LogFileManager.writeLog("指令信封字段缺失，已丢弃")
            return
        }

        // 5. 版本校验
        if (frame.v != CommandFrame.CURRENT_VERSION) {
            reply(frame, "UNSUPPORTED", "协议版本不支持")
            return
        }

        // 6. 目标校验：to 不匹配本机即丢弃（方案 5.2）
        if (frame.to != execId()) {
            LogFileManager.writeLog("to 不匹配本机，丢弃 from=${frame.from} cmd=${frame.cmd}")
            return
        }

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
            val outcome = RemoteCommandExecutor.execute(frame) {
                if (!running) {
                    running = true
                    DatabaseWrapper.updateRemoteCommandState(frame.cmdId, "RUNNING", null)
                    reply(frame, "RUNNING", "指令执行中")
                }
            }
            val finalState = if (outcome.success) "SUCCESS" else "FAILED"
            DatabaseWrapper.updateRemoteCommandState(
                frame.cmdId,
                finalState,
                System.currentTimeMillis()
            )
            reply(frame, finalState, outcome.text)
            LogFileManager.writeLog("指令执行结束 $finalState cmd=${frame.cmd} cmdId=${frame.cmdId}")
        }
    }

    private fun markPaired(from: String) {
        if (AppConfig.loadBoolean(Constant.MQTT_PAIRED_KEY, false)) return
        AppConfig.saveBoolean(Constant.MQTT_PAIRED_KEY, true)
        AppConfig.saveString(Constant.MQTT_CTL_ID_KEY, from)
        LogFileManager.writeLog("首次收到有效通信，配对完成 ctlId=$from")
    }

    private fun reply(frame: CommandFrame, state: String, text: String) {
        val receipt = CommandFrame.receipt(
            from = execId(),
            to = frame.from,
            re = frame.cmdId,
            state = state,
            text = text,
            ts = System.currentTimeMillis(),
            n = 0L
        )
        publishUp(receipt.toString())
    }
}