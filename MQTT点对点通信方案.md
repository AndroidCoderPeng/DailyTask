# MQTT 远程指令方案（指令端 TaskController / 受控端 DailyTask）

> 本文替代原「微信/QQ 通知文本 + 企业微信/QQ 邮箱回执」的远程指令链路。

## 1. 概述

指令端 App（TaskController）通过 MQTT 向受控端 App（DailyTask）下发加密指令；受控端执行后回传状态与结果，必要时附截图。两端为
**两个独立工程**：受控端是长期前台常驻的打卡自动化 App，指令端是轻量的指令面板
App，仅需要网络与相机（扫码）权限，不搭建任何自有服务器。

### 1.1 核心原则

| 原则     | 说明                                                                                                     |
|--------|--------------------------------------------------------------------------------------------------------|
| 单一通道   | 指令、回执、状态快照全部走 MQTT，不再使用通知监听解析指令                                                                        |
| 角色固定   | 一台永远是受控端（executor，DailyTask），一台永远是指令端（controller，TaskController）；角色由安装的 App 决定，配对时校验二维码 `role` 字段与自身一致 |
| 必达优先   | QoS 1 + 持久会话；延迟目标 1 秒内，允许短时断连补投                                                                        |
| 端到端加密  | Broker 只见密文；TLS 只保护传输，不能替代应用层 AEAD                                                                     |
| 零自建服务器 | EMQX公共实例                                                                                               |
| 副作用可控  | 去重与幂等优先于重试；`CLOCK_IN` 永不自动重试                                                                           |

### 1.2 与旧链路的差异

| 维度   | 旧：微信/QQ 通知                                     | 新：MQTT 直连                             |
|------|------------------------------------------------|---------------------------------------|
| 指令入口 | `NotificationListenerService` 解析通知文本，依赖折叠格式与前缀 | 结构化 JSON，未知命令直接拒绝                     |
| 前置条件 | 通知使用权、微信不被折叠、辅助应用列表                            | 仅需网络                                  |
| 回执   | 企业微信 webhook（20 条/分钟限流）或 QQ 邮箱                 | 指令端直收，无第三方限流                          |
| 状态查询 | 发一条「状态查询」指令去问                                  | retained 快照，连上即得                      |
| 送达确认 | 无（发出去就不知道了）                                    | `ACKED → RUNNING → SUCCESS/FAILED` 四态 |
| 重复执行 | 可能（通知重复、人工重发）                                  | `cmdId` 持久去重 + 业务护栏                   |
| 内容保密 | 依赖微信隐私                                         | AES-GCM 端到端加密                         |

### 1.3 容量与并发（生产化前提）

规划规模：约 1000 用户 = 1000 对设备（受控端 + 指令端）；受控端前台常驻意味着 7×24 持久连接，
早晚打卡高峰（约 20 分钟窗口）集中收发。

**负载估算**（按最坏情况）：

| 指标          | 高峰估算                                    | 结论                          |
|-------------|-----------------------------------------|-----------------------------|
| 并发连接        | 受控端 1000 常驻 + 指令端高峰约 1000 = 2000        | EMQX 单节点基准 10 万+ 连接，余量 50 倍 |
| 指令 + 回执     | 1000 次打卡摊在约 20 分钟 ≈ 平均 1 条/s，突发 <50 条/s | EMQX 单节点 10 万+ 条/s，差三个数量级   |
| 心跳          | 1000 连接 × 60s keepalive ≈ 33 包/s，几 KB/s | 可忽略                         |
| retained 快照 | 1000 受控端 × 每 5 分钟 ≈ 3 条/s               | 可忽略                         |

**结论一：协议与数据链路不用改。** roomId 主题隔离、QoS 1 补投、AES-GCM 端到端加密、128KB
分片，在万级并发下仍是 EMQX 的常规用法，并发强度不是本方案的瓶颈。

**结论二：`broker.emqx.io` 公共实例撑不起这个规模。** 三个硬伤：

| 硬伤    | 说明                                                                       |
|-------|--------------------------------------------------------------------------|
| 无 SLA | 公共沙箱无可用性承诺，随时限流/踢线；早高峰打卡失败 = 用户考勤异常，不可接受                                 |
| 会话成本  | 受控端常驻 ≈ 4300 万会话分钟/月，仍远超 EMQX Cloud Serverless 免费额度（约 100 万），付费需核价       |
| 多租户缺失 | 1000 对设备共享匿名准入；生产要求独立账号 + 主题 ACL（每对仅可访问 `dt/{roomId}/#`），只有可控 Broker 能做到 |

**演进路径**：

| 用户量       | 基础设施                                                                                        |
|-----------|---------------------------------------------------------------------------------------------|
| 原型 ~几百    | 公共实例可容忍                                                                                     |
| 本方案 ~1000 | **自建单节点 EMQX（推荐）**：2C4G VPS + Docker，月成本约 ¥50~100，扛 2000 并发余量充足；运维仅镜像升级 + 数据目录备份，到数万连接前无需集群 |
| 数千稳定运行    | 自建单节点 + 监控告警（连接数 / 消息率 / 磁盘）                                                                |

**迁移成本为零**：二维码 `broker` 字段与 7.1 端点候选本就为换 Broker 设计，把二维码指向自有
EMQX 地址，客户端代码零改动。自建后补两件生产化事项：Broker 开启账号认证；下发按设备独立凭据，
ACL 限定 `dt/{roomId}/#` 主题隔离。

---

## 2. 整体架构

```mermaid
flowchart TB
    subgraph CTL["指令端 App · TaskController（角色 controller）"]
        C_UI["指令面板 / 命令历史"]
        C_TR["MqttTransport"]
        C_CR["PSK · HKDF · AES-GCM"]
        C_UI --> C_CR --> C_TR
    end

    subgraph EXE["受控端 App · DailyTask（角色 executor，前台常驻）"]
        E_TR["MqttTransport"]
        E_CR["PSK · HKDF · AES-GCM"]
        E_DISP["命令分发 when(cmd)"]
        E_GATE["AutomationGate 排队"]
        E_BIZ["打卡 / 任务 / 截屏 / 查询"]
        E_TR --> E_CR --> E_DISP --> E_GATE --> E_BIZ
    end

subgraph CLOUD["第三方托管（不自建）"]
MQTT["MQTT Broker
        broker.emqx.io
TLS 8883 / WSS 8084"]
end

C_TR -- " ① dt/{roomId}/down QoS1 " --> MQTT
MQTT -- " ② 投递指令 " --> E_TR
E_TR -- " ③ dt/{roomId}/up QoS1（回执 / 截图分片）" --> MQTT
MQTT -- " ④ 投递回执 " --> C_TR
E_TR -. " ⑤ retained 状态快照 + LWT " .-> MQTT
MQTT -. " ⑥ 订阅即得最新状态" .-> C_TR
```

| 路径       | 内容                      | 是否经过第三方       |
|----------|-------------------------|---------------|
| ① / ② 下行 | 加密指令信封（几十字节）            | 经过 Broker，仅密文 |
| ③ / ④ 上行 | 回执、结果文字、截图分片（≤ 128KB/片） | 经过 Broker，仅密文 |
| ⑤ / ⑥ 状态 | 在线、任务状态、权限快照（retained）  | 经过 Broker，仅密文 |

第三方只承担消息路由，不参与业务、不持有密钥、不解密。

---

## 3. 角色与配对

### 3.1 角色固定

| 角色           | 工程             | 职责               | 订阅           | 发布           |
|--------------|----------------|------------------|--------------|--------------|
| `controller` | TaskController | 下发指令、接收回执、展示历史   | `up`、`state` | `down`       |
| `executor`   | DailyTask      | 执行指令、回传结果、维护状态快照 | `down`       | `up`、`state` |

角色由安装的 App 决定，不提供运行时切换（避免两端同为同一角色导致互相踢线）。配对时扫码方校验二维码
`role` 字段与自身角色一致，不一致直接拒绝绑定。

### 3.2 配对流程（一次性，面对面）

**二维码由受控端生成**：受控端是稳定的一方（固定设备、长期常驻），持有通道凭据的所有权；指令端是易变的
一方（可能重装、换机），作为扫码方，重绑时扫一下受控端展示的二维码即可，受控端零改动。

1. 受控端（DailyTask）首次进入绑定页时生成并持久化：
   ```
   roomId = 16 字节随机 → 32 字符 hex        // 防扫描枚举，重装才轮换
   psk    = 32 字节随机（256-bit）            // 通道密钥
   execId = 受控端稳定标识（首次启动生成的 16 字节 deviceId）
   ```
2. 受控端展示二维码，内容为：
   ```json
   { "v":1, "roomId":"…", "psk":"…", "execId":"…", "role":"executor",
     "broker":"ssl://broker.emqx.io:8883" }
   ```
   使用 Serverless 时额外携带该实例的 `username` / `password`。
3. 指令端（TaskController）扫码 → 校验 `v` 与 `role` → 保存 `roomId` / `psk` / `execId` →
   本地生成自己的 `ctlId`（随机 hex，仅用于消息 `from`）→ 连接 Broker → 订阅 `up` 与 `state` → 配对完成。
4. 受控端**每次连接成功（含重连）后**向 `up` 发布一次 `HELLO`：
   ```json
   { "cmd":"HELLO", "args":{ "execId":"…", "proto":1, "model":"手机型号" } }
   ```
   指令端收到 `HELLO`（AEAD 校验通过且 `roomId` 匹配）→ 确认受控端在线；配对完成但尚未收到
   `HELLO` 前显示「待受控端上线」。加密的 retained `state` 快照也包含 `model`，供晚订阅的指令端读取。
5. 受控端记录首次收到的有效指令 `from` 作为指令端标识并展示，同时再次发布含手机型号的 `HELLO`；
   两端 UI 均显示对方标识与最近一次配对时间；
   解除绑定需要在本机主动操作。

> 二维码含 `psk` 与 Broker 凭据，等同通道所有权凭证。拍照留存即等于泄露。重新配对入口放在受控端绑定页
> （重新配对即轮换 `psk` 与 `roomId`），指令端换机/重装只需重新扫码，无需触碰受控端配置。

---

## 4. 主题设计

```
dt/{roomId}/down      指令端 → 受控端   指令
dt/{roomId}/up        受控端 → 指令端   回执 / 结果 / 截图分片
dt/{roomId}/state     受控端 → retained 状态快照 + 遗嘱消息
```

| 主题      | QoS | retained | 载荷                          |
|---------|-----|----------|-----------------------------|
| `down`  | 1   | false    | 加密信封（控制帧）                   |
| `up`    | 1   | false    | 加密信封（控制帧 / 数据帧）             |
| `state` | 1   | **true** | 状态快照；连接期间周期性刷新，异常掉线由 LWT 覆盖 |

**clientId 必须稳定且唯一**，因为 `cleanSession = false` 依赖它恢复会话：

```
clientId = "dt-" + deviceIdHex        // 例：dt-9f3c1a7b2d4e5f60
```

> 不要在 clientId 中拼接随机串。公共 Broker 上 clientId
> 冲突会导致后连接者把前者踢下线；随机串虽然降低冲突概率，但会让每次重连都新建会话，持久会话与离线补投随即失效。唯一正确的做法是用稳定的
`deviceId` 派生。

---

## 5. 协议设计

### 5.1 载荷分帧

MQTT payload 是二进制，不分帧会导致控制消息与图片分片无法区分。统一定义两种帧，首字节区分：

| 首字节    | 类型  | 结构                                                           |
|--------|-----|--------------------------------------------------------------|
| `0x01` | 控制帧 | `0x01` + UTF-8 JSON（整帧作为 AEAD 明文）                            |
| `0x02` | 数据帧 | `0x02` + `msgId`(16B) + `seq`(2B BE) + `total`(2B BE) + 分片字节 |

数据帧同样整体加密，`seq` / `total` 放在加密后的明文头部并纳入 AAD，避免被篡改后错序重组。

### 5.2 指令信封（加密前的明文）

```json
{
  "v": 1,
  "from": "ctl-9f3c…",
  "to": "exe-2b71…",
  "cmdId": "01J8Z3K4Q9",
  "cmd": "CLOCK_IN",
  "args": {},
  "ts": 1733900000000,
  "n": 41
}
```

| 字段            | 说明                                                              |
|---------------|-----------------------------------------------------------------|
| `v`           | 协议版本；受控端只处理已知版本，其余回 `UNSUPPORTED`                               |
| `from` / `to` | 发送方与目标设备标识；`to` 不匹配本机即丢弃                                        |
| `cmdId`       | ULID，用于去重、回执关联、命令历史主键                                           |
| `cmd`         | 命令枚举，见 5.3；**不允许自由文本**                                          |
| `args`        | 命令参数，缺省时使用本地配置（如 `WAIT_TIME_KEY`、`REMOTE_CLOCK_IN_CAPTURE_KEY`） |
| `ts`          | 发送时刻，用于时间窗校验与 UI 展示                                             |
| `n`           | 单调计数器，参与 nonce 构造并做重放窗口判定                                       |

### 5.3 命令白名单

| cmd              | 作用              | 幂等    | 业务层自动重试 | 终态超时 | 对应旧实现   |
|------------------|-----------------|-------|---------|------|---------|
| `CLOCK_IN`       | 触发一次打卡（含可选截图回传） | **否** | **不允许** | 180s | `DT#打卡` |
| `START_TASK`     | 启动任务            | 是     | 最多 2 次  | 60s  | `执行任务`  |
| `STOP_TASK`      | 终止任务并记录今日停止标记   | 是     | 最多 2 次  | 60s  | `终止任务`  |
| `RECYCLE_ON`     | 开启循环任务          | 是     | 最多 2 次  | 60s  | `开启循环`  |
| `RECYCLE_OFF`    | 关闭循环任务          | 是     | 最多 2 次  | 60s  | `关闭循环`  |
| `SCREEN_OFF`     | 息屏遮罩            | 是     | 最多 2 次  | 60s  | `息屏`    |
| `SCREEN_ON`      | 关闭遮罩            | 是     | 最多 2 次  | 60s  | `亮屏`    |
| `ATTENDANCE_LOG` | 返回当天考勤记录文本      | 是     | 最多 3 次  | 60s  | `考勤记录`  |
| `STATUS`         | 返回当前状态快照        | 是     | 最多 3 次  | 60s  | `状态查询`  |
| `SCREENSHOT`     | 打开目标应用并截屏回传     | 是     | 最多 2 次  | 120s | `截屏`    |

规则：

- **未知 `cmd` 一律回 `UNSUPPORTED`，绝不执行、绝不 `eval`。**
- `CLOCK_IN` 产生真实出勤记录，重复执行不可接受：传输层重试由 `cmdId` 去重兜底，业务层不得自动重发。
- 重试次数与幂等属性是白名单表里的字段，不是全局开关；调整策略只改表。

### 5.4 回执

回执同样是控制帧，发布到 `up`：

```json
{
  "v": 1,
  "from": "exe-2b71…",
  "to": "ctl-9f3c…",
  "re": "01J8Z3K4Q9",
  "state": "ACKED",
  "text": "打卡指令已接收",
  "ts": 1733900000120,
  "n": 88
}
```

| state         | 含义             | 发送时机                            |
|---------------|----------------|---------------------------------|
| `ACKED`       | 已接收，等待执行       | 校验、去重通过后立即发送，**不等待执行**          |
| `RUNNING`     | 已获得设备执行权，正在执行  | `AutomationGate.withDevice` 进入后 |
| `SUCCESS`     | 执行成功           | 业务结束；`text` 为可展示文案              |
| `FAILED`      | 执行失败           | 业务失败；`text` 说明原因                |
| `UNSUPPORTED` | 版本或命令不支持       | 白名单校验失败                         |
| `DENIED`      | 本机策略拒绝（如未授权录屏） | 前置条件不满足                         |

`ACKED` 与 `RUNNING` 必须分开：`CLOCK_IN` 要开应用、倒计时、截图，实际耗时 10–30 秒；只有 `ACKED`
无法区分「排队中」与「已在执行」。

### 5.5 结果图片（截图回传）

截图先压缩再分片：

1. 长边限制 1280px，WebP q70，典型体积 60–150KB；
2. 超过 128KB 时按 128KB 切分（远小于 EMQX 默认 1MB 报文上限，也避免长时间占用连接阻塞 keepalive）；
3. 每个分片一条 `0x02` 数据帧，带同一 `msgId`；
4. 指令端按 `msgId` 聚合，60 秒未收齐则丢弃并提示；
5. 图片元信息（宽高、总字节、分片数）随首个分片发送，便于 UI 显示进度。

### 5.6 指令状态机（指令端视角）

```
PENDING ──(ACKED)──> ACKED ──(RUNNING)──> RUNNING ──> SUCCESS / FAILED
   │                   │                     │
   │ 60s 无 ACK        │ 180s 无终态          │ 180s 无终态
   ▼                   ▼                     ▼
 TIMEOUT(未送达)    TIMEOUT(未执行)        TIMEOUT(执行超时)
```

- `TIMEOUT` 不是错误弹窗，而是明确告知用户「指令没送到」还是「送到了没执行」，由人决定是否重发。
- 终态（`SUCCESS` / `FAILED`）到达后关闭本地计时器，写入命令历史。

### 5.7 去重与幂等

受控端持久化命令表，跨进程重启有效：

```sql
CREATE TABLE remote_command_log (
  cmdId      TEXT PRIMARY KEY,
  cmd        TEXT NOT NULL,
  argsJson   TEXT,
  state      TEXT NOT NULL,
  receivedAt INTEGER NOT NULL,
  finishedAt INTEGER
);
```

处理规则：

1. 收到指令先查 `cmdId`；已存在且 `state` 为终态 → 只重发该终态，不重复执行；
2. 已存在但仍在执行 → 只重发当前 `state`，不重复执行；
3. 不存在 → 插入 `ACKED` 后进入执行队列；
4. `CLOCK_IN` 额外护栏：同一设备 60 秒内只接受一次；`AutomationGate` 的排队语义保持不变（先到先执行，后到排队）。

> QoS 1 是「至少一次」，重连补投与 ACK 丢失都会造成重复投递。去重是**唯一**可靠的防线，不能依赖 Broker。

---

## 6. 加密与安全

### 6.1 密钥派生

```
kDown = HKDF-SHA256(psk, salt = roomId, info = "dt/v1/down")
kUp   = HKDF-SHA256(psk, salt = roomId, info = "dt/v1/up")
```

方向分离的密钥让「在 `down` 主题上伪装受控端」与「在 `up` 主题上伪装指令端」都无法成立。

### 6.2 Nonce 与计数器

- nonce = `counter`（64-bit，大端）补零至 96-bit；密钥已按方向分离，无需再拼方向前缀。
- `counter` 必须持久化（DataStore / 原子写 `commit()`），**发送前先递增并落盘，再加密发送**。
- 计数器丢失或回退等于 nonce 复用，AES-GCM 会丧失安全性：一旦检测到持久化值异常，应要求重新配对（轮换
  `psk`），而不是继续使用。
- 接收端维护 `lastN`，拒绝 `n <= lastN - 64` 的消息（允许小幅乱序），并记录已见 `n` 防重放。

### 6.3 AAD

```
AAD = v ‖ from ‖ to ‖ cmdId ‖ n ‖ ts
```

任一字段被篡改都会导致解密失败：更换 `to` 无法把指令改投他人，更换 `cmdId` 无法绕过去重，更换 `ts`
无法延长时间窗。

### 6.4 安全措施清单

| 措施        | 说明                             |
|-----------|--------------------------------|
| 随机 roomId | 16 字节随机 → 32 字符 hex，防主题枚举      |
| 随机 psk    | 32 字节（256-bit），配对方能获得          |
| 端到端加密     | AES-GCM，Broker 与 TLS 中间人都不可读   |
| 方向密钥      | HKDF 按 `down` / `up` 分离，防止角色伪造 |
| 重放防护      | 计数器 + 时间窗（±5 分钟）+ `cmdId` 持久去重 |
| 目标绑定      | `to` 进 AAD，指令不能被转发给其他设备        |
| 命令白名单     | 枚举匹配，未知命令只回 `UNSUPPORTED`      |
| 前向保密      | 不提供；`psk` 泄露后历史流量是否可解取决于是否轮换   |

> 禁止：把明文 JSON 直接发布到 Broker；以「TLS 已加密」为由跳过应用层 AEAD；为绕过企业网证书问题关闭 TLS
> 校验。

---

## 7. 连接与重连

### 7.1 端点候选

| 顺位 | 端点                                       | 适用场景                      |
|----|------------------------------------------|---------------------------|
| 1  | `ssl://broker.emqx.io:8883`              | 默认，全球公共实例                 |
| 2  | `wss://broker.emqx.io:8084/mqtt`         | 8883 被拦时（WSS）             |
| 3  | `wss://mqtt.eclipseprojects.io:443/mqtt` | 仅放行 80/443 的企业网；境外节点，只作兜底 |
| 4  | 邮件（IMAPS/SMTP）                           | 前三者全不可用时人工兜底，**v1 不实现**   |

> 公共实例仅适用于原型与小规模验证；规模上千后的 Broker 选型与自建演进路径见 1.3 节，
> 迁移只改二维码 `broker` 字段，客户端代码零改动。

切换规则：单端点连接超时 10 秒或握手失败 → 顺位下移；成功后记住该端点并优先使用；连续 3
次失败重新从头轮询。每次切换都记日志，便于定位公司网策略。

### 7.2 连接参数

| 参数                  | 值         | 原因                                                 |
|---------------------|-----------|----------------------------------------------------|
| `cleanSession`      | `false`   | 断线期间由 Broker 保留 QoS 1 待投消息                         |
| `keepAliveInterval` | 60s       | 运营商 NAT 空闲超时普遍 5–30 分钟，60s 足够且比 30s 省电（每次心跳都会唤醒射频） |
| `connectionTimeout` | 20s       | 与端点切换的 10s 阈值配合                                    |
| `maxInflight`       | 10        | 默认值过低会让 4 片截图串行排队，造成假死                             |
| 自动重连                | **关闭库自带** | 需要切换到不同 URI，必须自己管理                                 |

### 7.3 重连策略

- `ConnectivityManager` 网络变化回调 → **立即重连**，不进入退避；
- 其余失败按 1s、2s、4s、8s、16s、30s 退避，叠加 ±20% 抖动，避免两端同频重连；
- 3 秒防抖窗口，抑制 Wi-Fi/蜂窝切换时的连续回调；
- 4/5G 切网时 TCP 往往不会立即报错，依赖 keepalive 60s 内的失败检测；必要时主动 `disconnect()` 后重建。

### 7.4 状态快照

受控端向 `state` 发布 retained 快照：

```json
{
  "online": true,
  "execId": "exe-2b71…",
  "proto": 1,
  "taskRunning": false,
  "notifListener": true,
  "projection": true,
  "battery": 76,
  "endpoint": "8883",
  "ts": 1733900000000
}
```

发布时机：连接成功、任一状态变化、每 5 分钟一次。异常掉线由 LWT 覆盖：

```kotlin
options.setWill("dt/$roomId/state", offlineFrame(), 1, true)
```

指令端订阅即拿到最新快照，**「状态查询」不再需要轮询，也不再需要发指令**（`STATUS` 命令保留，仅用于强制刷新）。

---

## 8. 受控端实现要点（DailyTask）

### 8.1 接入位置

- 常驻连接放在现有 `ForegroundRunningService` 生命周期内，与其同生共死，避免额外的服务与权限。
- 绑定页负责生成并展示二维码（zxing core 编码即可，**不需要相机权限**）；`roomId` / `psk` 持久化后重装前不变。
- 指令处理从 `NotificationMonitorService.handleRemoteCommand` 迁移到独立的 `RemoteCommandDispatcher`
  ，业务分支（打卡、任务、截屏、查询）整体复用。
- 删除对通知文本的 `contains("执行任务")` 式匹配；`NotificationMonitorService` 只保留「钉钉打卡结果判定」与通知落库职责。

### 8.2 处理流程

```
收到控制帧
  → 解密（AAD 校验：from / to / cmdId / n / ts）
  → 计数窗口与时间窗校验
  → 白名单校验（未知则回 UNSUPPORTED）
  → cmdId 去重（Room）
  → 回 ACKED
  → AutomationGate.withDevice 排队 → 回 RUNNING
  → 执行 → 回 SUCCESS / FAILED（+ 截图分片）
```

### 8.3 保活与耗电

- 前台服务通知常驻（已有能力）；
- 引导用户加入电池优化白名单与「流量节省程序」白名单；
- 4/5G 常驻时 60s 心跳的月流量不足 1MB，可忽略；
- 不要为了省电把 keepalive 调到 5 分钟以上，会与运营商 NAT 超时冲突。

---

## 9. 指令端实现要点（TaskController，独立工程）

- **独立轻量 App**：只含 MQTT 链路、配对扫码、指令面板与命令历史；权限仅 `INTERNET` +
  `CAMERA`（扫码）。
- 扫码用 `journeyapps:zxing-android-embedded`（自带扫描界面，不依赖 GMS）；受控端展示的二维码即配对凭证。
- 进入应用即连接、订阅 `up` 与 `state`；退出到后台可保持连接，也可断开（重开时靠 QoS 1 补投）。
- 发送流程：写本地 `PENDING` → 发布 → 等 `ACKED`；发布本身用 `MqttDefaultFilePersistence`
  ，保证进程被杀后重启仍能补发。
- UI 必须有四态展示与两个超时阈值（60s / 180s），否则用户无法判断该不该重发。
- 命令历史页：`cmdId`、命令、时间、终态、耗时；脱离微信后这是唯一的追溯依据。
- `state.online == false` 时禁用发送并提示「受控端未连接」，而不是让用户点了没反应。

---

## 10. 代码骨架

### 10.1 依赖

```gradle
implementation 'org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5'
```

### 10.2 连接

```kotlin
private val endpoints = listOf(
    "ssl://broker.emqx.io:8883",
    "wss://broker.emqx.io:8084/mqtt",
    "wss://mqtt.eclipseprojects.io:443/mqtt"
)

val options = MqttConnectOptions().apply {
    isCleanSession = false            // 依赖稳定 clientId 恢复会话
    keepAliveInterval = 60            // 4/5G 下兼顾省电与 NAT 超时
    connectionTimeout = 20
    maxInflight = 10                  // 否则多分片截图会串行卡住
    isAutomaticReconnect = false      // 需要切换端点，自己管重连
    setWill("dt/$roomId/state", offlineStateFrame(), 1, true)
}

val client = MqttAsyncClient(
    endpoints[index],
    "dt-$deviceId",
    MqttDefaultFilePersistence(context.filesDir.absolutePath)
)
```

### 10.3 订阅与分发

```kotlin
override fun connectComplete(reconnect: Boolean, serverURI: String?) {
    // 每次连接成功都重新订阅，幂等
    client.subscribe(arrayOf("dt/$roomId/up", "dt/$roomId/state"), intArrayOf(1, 1))
    publishState(online = true)
}

override fun messageArrived(topic: String, message: MqttMessage) {
    val plain = codec.open(message.payload) ?: return   // 解密 + AAD 校验，失败直接丢弃
    when (plain[0].toInt()) {
        FRAME_CONTROL -> onControlFrame(decodeJson(plain))
        FRAME_DATA -> reassembler.accept(plain)
    }
}
```

### 10.4 指令分发

```kotlin
when (frame.cmd) {
    "CLOCK_IN" -> handleClockIn(frame)        // 不自动重试
    "START_TASK" -> handleStartTask(frame)
    "STOP_TASK" -> handleStopTask(frame)
    "RECYCLE_ON" -> handleRecycle(frame, true)
    "RECYCLE_OFF" -> handleRecycle(frame, false)
    "SCREEN_OFF" -> handleMask(frame, true)
    "SCREEN_ON" -> handleMask(frame, false)
    "ATTENDANCE_LOG" -> handleAttendanceLog(frame)
    "STATUS" -> handleStatus(frame)
    "SCREENSHOT" -> handleScreenshot(frame)
    else -> reply(frame.cmdId, "UNSUPPORTED")
}
```

### 10.5 截图回传

```kotlin
val small = decodeSampled(path, maxEdge = 1280)
val bytes = compressWebp(small, quality = 70)        // 典型 60–150KB
val msgId = randomBytes(16)
val total = ceil(bytes.size / CHUNK).toInt()         // CHUNK = 128 * 1024
bytes.chunked(CHUNK).forEachIndexed { seq, part ->
    client.publish("dt/$roomId/up", codec.seal(dataFrame(msgId, seq, total, part)), 1, false)
}
```

---

## 11. 迁移清单

| 现有实现                                             | 处理                                      |
|--------------------------------------------------|-----------------------------------------|
| `NotificationMonitorService.handleRemoteCommand` | 删除文本解析；业务分支迁入 `RemoteCommandDispatcher` |
| `Constant.COMMAND_PREFIX`（`DT#`）                 | 不再参与通信；如保留仅用于文档说明                       |
| `sendCommandReceipt`（企业微信 webhook）               | 改为发布 `up` 回执；企业微信保留为截图的**副本**通道         |
| `captureAndSendResult`                           | 先发 MQTT，再可选发企业微信副本                      |
| `MessageDispatcher`                              | 保留（告警、副本），不再是指令主通道                      |
| `CommandDisplayActivity`                         | 由「命令清单（复制到微信）」改为「指令面板 + 发送状态」           |
| `NotificationMonitorService` 通知落库 / 钉钉判定         | 保留不动                                    |

---

## 12. 验收测试

1. **同网收发**：两台设备各自连 Broker，`STATUS` 一个来回，UI 四态正确。
2. **跨网**：受控端走 4/5G、指令端走家宽，连续 10 次 `STATUS` 无丢失。
3. **断网补投**：断开受控端网络 2 分钟，期间发 `CLOCK_IN`，恢复后指令到达且**只执行一次**。
4. **重复投递**：人为重复发布同一 `cmdId`，受控端不重复执行，只重发终态。
5. **重放与伪造**：用旧 `n` 或篡改 `to` 的报文，受控端拒绝且不产生任何副作用。
6. **大图分片**：300KB 截图切成 3 片，指令端重组成功且校验一致。
7. **端点降级**：屏蔽 8883 后自动切换 8084；再屏蔽后切 443。
8. **会话保持**：受控端进程被杀后重启，`cleanSession=false` 生效，积压指令只补投一次。
9. **Broker 切换**：公共实例 → Serverless 只改配置，不改业务代码。
10. **长稳**：受控端前台常驻 24 小时，观察内存、连接抖动与耗电。

---

## 13. 权限清单

受控端（DailyTask）：

```xml

<uses-permission android:name="android.permission.INTERNET" /><uses-permission
android:name="android.permission.ACCESS_NETWORK_STATE" />
```

不需要为 MQTT 新增任何权限。

指令端（TaskController）：

```xml

<uses-permission android:name="android.permission.INTERNET" /><uses-permission
android:name="android.permission.CAMERA" />
```

`CAMERA` 仅供配对扫码使用。
