# MQTT 设备间通信方案（文字 + ≤300KB 图片）

## 1. 概述

本方案实现两个 Android 设备之间的小段文字和 ≤300KB 图片通信。两台设备在公司局域网或公网环境下通过二维码完成绑定；之后无论双方处于何种网络（公司 Wi-Fi、家庭 Wi-Fi、蜂窝），只要能联网即可随时收发消息。对端不在线时，消息由 Broker 暂存，对端上线后自动送达。

### 1.1 核心原则

- **数据链路**：文字与图片统一通过 MQTT 发布/订阅传输，经托管 Broker 路由
- **异步送达**：QoS 1 + 持久会话，对端离线期间消息不丢失，上线即收到
- **端到端加密**：`preSharedKey` 对消息体做 AES-GCM 认证加密，Broker 只见密文
- **不自建服务器**：MQTT Broker 使用第三方托管服务（如 EMQX Cloud 等），启用 TLS + 账号认证

### 1.2 适用场景

- 两台设备首次在公司局域网或公网扫码绑定
- 绑定后双方可能分别处于公司网络与家庭网络，无需再次人工操作
- 单条消息 ≤300KB（文字与图片均在此范围内）
- 双方不需要同时在线即可通信（异步消息，类似离线留言）
- 可接受消息经由第三方托管 Broker 转发（传输内容为端到端加密密文）

---

## 2. 整体架构

```mermaid
flowchart TB
    subgraph DEV_A["手机 A · App A（公司网络）"]
        direction TB
        A_APP["应用层：UI / 消息收发 / 加解密"]
        A_MM["MQTT 客户端"]
        A_APP --> A_MM
    end

    subgraph DEV_B["手机 B · App B（家庭网络）"]
        direction TB
        B_APP["应用层：UI / 消息收发 / 加解密"]
        B_MM["MQTT 客户端"]
        B_APP --> B_MM
    end

    subgraph CLOUD["第三方托管 MQTT Broker"]
        MQTT["MQTT Broker
        TLS + 账号认证 + 主题 ACL
        持久会话（离线消息暂存）"]
    end

    A_MM -- "① 发布密文消息（QoS 1）" --> MQTT
    MQTT -- "② 在线推送 / 离线暂存后补投" --> B_MM
    B_MM -- "应答消息" --> MQTT
    MQTT -- "推送" --> A_MM
```

| 路径 | 内容 | 是否经过服务器 |
|---|---|---|
| ① 发布 | AES-GCM 加密后的文字/图片消息 | 经过第三方托管 Broker（TLS 传输，内容为密文） |
| ② 投递 | 在线实时推送；对端离线时由持久会话暂存，上线补投 | 同上 |

---

## 3. 阶段 0：扫码绑定

目的：建立绑定关系并分发通信凭据。绑定操作在公司局域网或公网下均可完成（扫码本身不依赖局域网直连）。

1. App A 生成随机 `roomId`（16 字节随机值的 Hex 编码，32 字符）和 `preSharedKey`（32 字节随机密钥）：
   ```
   roomId = "a3f1b2c4d5e6f708091a2b3c4d5e6f70"   // 16字节随机 → hex，防扫描枚举
   preSharedKey = "k9f2a1b3..."                   // 32字节（256-bit），用于消息 AES-GCM 加密
   ```
2. App A 显示二维码，内容包含：
   - `roomId`（16 字节随机 Hex）
   - `preSharedKey`（32 字节随机密钥，用于消息 AES-GCM 加密）
   - 邀请方 `deviceId`
   - Broker 连接信息（地址、端口）

   > 注意：不要把 Broker 的账号密码或服务端 API Secret 放入二维码；客户端应使用独立的、权限受限的 Broker 凭据（见 7.3 节）。
3. App B 扫码解析后，回传自己的稳定 `deviceId`（通过一条绑定确认消息），两端完成绑定。
4. 两端本地持久化保存：`roomId`、`preSharedKey`、本机 `deviceId`、对方 `deviceId`。
5. 两端连接 Broker 并订阅本房间主题（见 4.1 节），进入可通信状态。

本方案**无需协商角色**，双方地位对等，任意一方可随时发起消息。

---

## 4. 消息协议设计

### 4.1 主题设计

```
c2c/{roomId}/msg    文字消息、绑定确认、消息回执、心跳
c2c/{roomId}/img    图片消息
```

- 文字类消息与图片分主题，便于针对图片设置独立的流量控制与清理策略
- 两端订阅同一房间主题，通过消息体中的 `from` 字段过滤自发消息

> **自发消息过滤**：两端订阅同一主题会收到自己发的消息，必须通过 `from` 字段与本地 `deviceId` 比较来丢弃。

### 4.2 消息格式

明文 JSON 结构（发布前整体 AES-GCM 加密，见 4.5 节）：

```json
{
  "type": "msg_text | msg_image | bind_confirm | msg_ack | bye",
  "from": "device_id",
  "messageId": "每条消息唯一 ID",
  "ts": 1735000000000,
  "text": "消息文字（仅 msg_text）",
  "imgId": "图片唯一 ID（仅 msg_image / msg_ack）",
  "imgMime": "image/jpeg",
  "imgData": "图片二进制的 Base64 编码（仅 msg_image）"
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `type` | string | 消息类型 |
| `from` | string | 发送方 deviceId，用于过滤自发消息和校验来源 |
| `messageId` | string | 每条消息唯一 ID（UUID），用于 QoS 1 重复消息去重 |
| `ts` | long | 发送时间戳，用于会话排序与过期丢弃 |
| `text` | string? | 文字内容，仅 `msg_text` |
| `imgId` | string? | 图片唯一 ID，`msg_image` 携带；`msg_ack` 引用 |
| `imgMime` | string? | 图片 MIME 类型（`image/jpeg` / `image/png` 等） |
| `imgData` | string? | 图片二进制 Base64，仅 `msg_image` |

### 4.3 消息类型

| type | 方向 | QoS | retained | 说明 |
|---|---|---|---|---|
| `bind_confirm` | App B → App A | 1 | false | 扫码后回传本机 `deviceId`，完成绑定 |
| `msg_text` | 双向 | 1 | false | 小段文字 |
| `msg_image` | 双向 | 1 | false | ≤300KB 图片（Base64 编码后约 400KB） |
| `msg_ack` | 接收方 → 发送方 | 1 | false | 收到 `msg_text` / `msg_image` 后的应用层回执，按 `messageId` / `imgId` 关联 |
| `bye` | 任一端 | 1 | false | 主动解绑/清除房间前通知对方 |

> QoS 1 是"至少一次"投递，可能重复；接收方按 `messageId` 去重。所有消息一律 `retained = false`：retained 只保存主题最后一条消息，不能作为离线消息队列，且会导致重放旧消息。

### 4.4 离线消息与持久会话

这是本方案的核心能力：**对端不在线时，消息也能送达**。

- 使用 **MQTT 5.0** 时：连接参数设置 `Session Expiry Interval`（如 7 天）+ `Clean Start = false`，Broker 为客户端保留订阅和未确认的 QoS 1 消息
- 使用 **MQTT 3.1.1** 时：`cleanSession = false`，Broker 同样持久化会话
- 接收方必须手动 `client Acknowledge`（Paho 的 `messageArrived` 返回后确认），确保消息真正处理完成才从会话队列移除
- 对端离线超过会话有效期后，期间的消息会丢失；发送方可依据 `msg_ack` 超时感知并提示

> 注意托管服务的会话限制：部分服务商对免费版限制会话有效期、离线消息条数或最大报文尺寸。选型时核对：最大报文 ≥400KB（Base64 后的图片）、会话有效期、离线队列上限。

### 4.5 端到端加密

- 发布前，将 4.2 的明文 JSON 用 `preSharedKey` 做 **AES-GCM** 认证加密，密文（含 nonce、版本号、认证标签）作为 MQTT payload 发布
- 接收方先校验认证标签，解密后再解析 JSON；解密失败或来源 `from` 不匹配的消息直接丢弃并记录日志
- **Nonce 管理**：建议使用 HKDF 从 PSK 和每轮绑定的随机 salt 派生按发送方向区分的密钥；同一密钥下使用不回绕的 64-bit 计数器，与随机会话前缀组成 96-bit nonce。每条消息的 nonce 必须唯一
- **重放防护**：认证后校验 `from` 为绑定双方、`messageId` 未见过、`ts` 在合理窗口内（如 ±5 分钟），拒绝旧消息重放
- Broker TLS 只保护传输层，端到端加密保证 Broker 服务方也无法读出消息内容

---

## 5. Android 端状态机

```
IDLE → BOUND → CONNECTED
           ↑        │
           │        ↓
      （保留绑定） DISCONNECTED ──自动重连──→ CONNECTED
```

| 状态 | 说明 |
|---|---|
| `IDLE` | 未绑定设备 |
| `BOUND` | 已扫码绑定，MQTT 未连接（如断网） |
| `CONNECTED` | MQTT 已连接且已订阅，可收发消息 |
| `DISCONNECTED` | MQTT 连接丢失（网络切换、服务不可达），客户端自动重连中 |

### 核心迁移逻辑

- MQTT 连接丢失 → `DISCONNECTED`，依赖客户端 `automaticReconnect` 按退避策略重连
- 重连成功后**必须重新订阅**主题，并重发未收到回执的消息（按 `messageId` 去重兜底）
- 收到 `bye` → 清理本地绑定数据回到 `IDLE`（或按产品需求仅提示）
- 网络切换（Wi-Fi ↔ 蜂窝）由 `ConnectivityManager` 监听；Paho 的自动重连通常能自行恢复，无需手动干预

本方案不存在连接协商：任何时刻只有一条到 Broker 的出站 TCP/TLS 连接，设备在 NAT 后面、换网络、换 IP 都不影响，断线后由客户端自动重连恢复。

---

## 6. 实现要点

### 6.1 MQTT 依赖

```gradle
implementation 'org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5'
implementation 'org.eclipse.paho:org.eclipse.paho.android.service:1.1.2'
```

> Paho Android Service 依赖较旧，如遇 Android 12+ 前台服务限制，可改用 HiveMQ MQTT Client（纯 Java/Kotlin，无 Service 依赖）或 Paho v5 客户端自行管理连接生命周期。

### 6.2 连接与订阅

```kotlin
val client = MqttAsyncClient(
    context,
    "ssl://<broker-host>:<tls-port>",
    "c2c_${deviceId}"   // 稳定 clientId，持久会话按 clientId 保留
)

val options = MqttConnectOptions().apply {
    isCleanSession = false          // 持久会话，离线消息由 Broker 暂存
    connectionTimeout = 30
    keepAliveInterval = 30
    isAutomaticReconnect = true
    maxReconnectDelay = 30_000
    userName = brokerUsername
    password = brokerPassword.toCharArray()
}

// 必须先设置回调，再开始连接。
client.setCallback(object : MqttCallbackExtended {
    override fun connectComplete(reconnect: Boolean, serverURI: String) {
        // 重连成功（含首次）必须重新订阅
        client.subscribe("c2c/$roomId/msg", 1)
        client.subscribe("c2c/$roomId/img", 1)
    }

    override fun messageArrived(topic: String, message: MqttMessage) {
        val plaintext = decryptAndAuthenticate(message.payload, preSharedKey)
        val json = JSONObject(String(plaintext))
        if (json.optString("from") == deviceId) return  // 过滤自发消息
        when (json.getString("type")) {
            "bind_confirm" -> handleBindConfirm(json)
            "msg_text"     -> handleText(json)
            "msg_image"    -> handleImage(json)
            "msg_ack"      -> handleAck(json)
            "bye"          -> handleBye(json)
        }
    }

    override fun connectionLost(cause: Throwable?) {
        // automaticReconnect 会接管重连；此处更新 UI 状态
    }

    override fun deliveryComplete(token: IMqttDeliveryToken?) {}
})

client.connect(options)
```

### 6.3 发布消息

```kotlin
fun send(type: String, payload: JSONObject) {
    val message = JSONObject(payload.toString())
        .put("type", type)
        .put("from", deviceId)
        .put("messageId", UUID.randomUUID().toString())
        .put("ts", System.currentTimeMillis())

    // encryptAndAuthenticate：AES-GCM，唯一 96-bit nonce，认证消息头 AAD
    val encrypted = encryptAndAuthenticate(message.toString().toByteArray(), preSharedKey)
    val mqttMessage = MqttMessage(encrypted).apply {
        qos = 1
        isRetained = false
    }
    val topic = if (type == "msg_image") "c2c/$roomId/img" else "c2c/$roomId/msg"
    client.publish(topic, mqttMessage)
}
```

- 发布必须检查完成/失败回调；失败或长时间无 `msg_ack` 时按有限次数退避重发（`messageId` 不变，接收方去重）
- 发送文字用 `msg_text`，发送图片用 `msg_image`

### 6.4 图片发送

1. 压缩优先：发送前将图片压缩为 JPEG/WebP 并控制长边分辨率，目标 ≤300KB
2. 单条消息直接发布：300KB 原图 Base64 后约 400KB，仍在 EMQX 等服务默认 1MB 报文上限内
3. `msg_image` 携带 `imgId` 与 `imgMime`；接收方 Base64 解码落盘到应用私有目录并按 MIME 保存扩展名
4. 接收成功后回 `msg_ack`（携带 `imgId`）；发送方超时未收到回执则退避重发
5. 若未来图片上限提升到接近 Broker 报文上限，再考虑分片传输协议；当前 ≤300KB 单条即可，**不提前引入分片复杂度**

### 6.5 消息去重与排序

- 按 `messageId` 维护本会话已处理集合（LRU，容量如 256），重复消息丢弃
- 会话内排序以 `ts` 为准；时钟偏差仅影响排序不影响送达，UI 展示以本机接收时间为准亦可

---

## 7. 注意事项与风险

### 7.1 托管 Broker 可用性

- 生产环境必须使用托管 Broker 并启用 TLS、账号认证、主题 ACL（限制 `c2c/{roomId}/#` 仅绑定双方账号可访问）
- 公共匿名 Broker 仅适合验证原型，不作为私密通道与稳定性保证
- Broker 中断期间：在线消息延迟，离线消息由会话暂存（未超会话有效期时不丢失）

### 7.2 报文与会话限制

| 项目 | 要求 | 说明 |
|---|---|---|
| 最大报文 | ≥400KB | 300KB 图片 Base64 后约 400KB；EMQX 默认 1MB |
| 会话有效期 | 覆盖典型离线时长 | 如 7 天；超期未上线的离线消息丢失 |
| 离线队列上限 | 满足业务量 | 部分服务商限制单会话离线消息条数 |

### 7.3 凭据安全

| 措施 | 说明 |
|---|---|
| 随机 roomId | 16 字节随机值 → 32 字符 Hex，熵足够，防扫描枚举 |
| 随机 preSharedKey | 32 字节（256-bit）随机密钥 |
| 端到端加密 | AES-GCM 加密全部业务消息；Broker TLS 不能替代端到端认证 |
| Broker 凭据 | 客户端使用独立账号（非管理员），ACL 限定只能访问本房间主题；凭据硬编码仅限原型，生产应随包内混淆存储或由账号体系下发 |
| Nonce 管理 | 每条消息唯一 96-bit nonce；不回绕计数器 + 随机会话前缀 |
| 重放防护 | 校验发送方、messageId 去重、ts 时间窗口 |
| 前向保密 | 不作保证；PSK 泄露后历史密文可解，需通过密钥轮换缓解（如定期重新扫码换发 preSharedKey） |

### 7.4 验收测试

1. 公司局域网内扫码绑定，验证 `bind_confirm` 到达，双方订阅成功。
2. 设备 A 在公司网络发送文字与 300KB 图片，设备 B 关闭 App；B 回家打开 App 后验证离线消息完整送达、图片可打开、回执到达 A。
3. 双方分别处于家庭 Wi-Fi 与蜂窝网络下实时互发文字与图片，验证在线收发与去重（人为重放同一 `messageId` 不重复显示）。
4. 切网测试：发送途中 Wi-Fi → 蜂窝切换，验证自动重连、重新订阅、未回执消息重发且不重复。
5. 安全测试：使用错误 PSK 的消息被拒绝；篡改密文后认证标签校验失败被丢弃；旧消息重放被 `ts` 窗口 / `messageId` 拦截。

---

## 8. 权限清单

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
```

按实际使用的 MQTT SDK 检查是否还需声明其他权限；本方案不需要后台保活、前台服务或精确闹钟权限（App 前台收发即可）。

---

## 9. 方案总结

| 维度 | 方案 |
|---|---|
| 数据传输 | 文字与 ≤300KB 图片统一经托管 MQTT Broker 传输，QoS 1 |
| 离线能力 | 持久会话（`cleanSession = false` / Session Expiry），对端上线自动补投 |
| 首次绑定 | 二维码交换 `roomId` + `preSharedKey` + Broker 配置，公司局域网或公网均可 |
| 端到端加密 | AES-GCM + 唯一 nonce + 重放防护，Broker 只见密文 |
| 状态机 | 仅 3 态（BOUND / CONNECTED / DISCONNECTED），无协商、无角色 |
| 自建服务器 | 不自建 MQTT Broker |
