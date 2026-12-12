# Beta 分支任务链路技术方案

> 分支归属：**仅限 beta 分支**。master 保留 MediaProjection 基线不动；alpha 为 MQTT 探索分支，与本方案完全无关。
> 关联依赖：`dev.mobile:dadb:2.0.0`（已在 `app/build.gradle` 引入，当前仅用于探活）

---

## 一、背景与目标

定时打卡链路现状为应用层实现：Intent 打开目标 app → MediaProjection 截屏 → 邮件/企业微信发结果 →
可选退桌面 → 回 DailyTask。

痛点：MediaProjection 授权是整条链路最脆弱的环节——授权会静默失效、随 app 进程死亡即挂（Android 10+ 授权
token 一次性），现有大量无人值守兜底逻辑（授权失效告警、来源守卫降级、剩余任务跳过）都是围着它造的。

Dadb（ADB over TCP，`127.0.0.1` 自连）的失效面收敛为**设备重启后 adbd 可用性**：密钥持久化在
`filesDir/adbkey`，app 重启、进程被杀、服务重建均不影响。本方案将整条链路切换为 Dadb 实现，彻底移除
MediaProjection。

## 二、新链路设计

### 2.1 单任务执行链路（全部在 `AutomationGate.withDevice(SCHEDULED)` 内）

```
任务时间到
  ├─ 亮屏：input keyevent 224（KEYCODE_WAKEUP）
  ├─ 解锁：wm dismiss-keyguard（设备不设锁屏，无密码场景直接生效）
  ├─ 前置 kill：am force-stop 目标 app（保证冷启动）
  ├─ 打开目标 app：Dadb am start -W（校验响应含 "Status: ok"）
  │     └─ 失败降级：openApplication() Intent 方式
  ├─ select{ 超时 │ 打卡成功通知 }（NotificationListener 机制不动）
  │
  ├─ TIMEOUT 路径：
  │     a. 截屏落盘（Adb screencap + pull，唯一来源，无兜底）
  │     b. 善后 kill：am force-stop 目标 app
  │     c. 回家：_returnToApp 信号（Dadb keyevent 3 + am start 拉起自己，失败降级 Intent）
  │     d. 发结果：截屏附件 / 截屏失败文本
  │
  ├─ SUCCESS 路径：
  │     b. 善后 kill：am force-stop 目标 app
  │     c. 回家：_returnToApp 信号（与 TIMEOUT 同一入口）
  │     d. 发结果：MessageDispatcher.sendMessage 携带打卡成功通知原文
  │
  └─ 单任务收尾（两路径统一）：息屏——input keyevent 223（KEYCODE_SLEEP）；
禁止用 26（POWER，开合切换，状态不可预知）；延迟 2~3 秒执行，覆盖"回家"动作完成时间
```

### 2.2 时序红线

**亮屏 → 解锁 → 前置 kill → 打开 → 截屏落盘（仅 TIMEOUT）→ kill → 回家 → 发结果 → 息屏，两条路径同构，顺序写死在
gate 内，不可颠倒。**

- 亮屏/解锁必须最前：截屏与目标 app 的交互都要求屏幕亮起且无 keyguard
  遮挡；设备处于息屏态时这两步是前置条件，已亮屏时重复执行无副作用（幂等）；
- 截屏必须先于 kill：截屏需要目标 app 画面在前台，杀早了拍到桌面/黑屏；
- kill 必须先于回家：目标 app 被强停后再退桌面，避免闪屏二次跳变；
- 回家先于发结果：发消息是纯 app 侧异步 IO，与设备操作无依赖；
- 息屏必须最后且延迟执行："回家"是 UI 层异步协程（Dadb goHome + 拉起自己，含 1 秒间隔），调度器感知不到其完成时刻，延迟
  2~3 秒再息屏，避免把回 App 动作打断在半路；息屏后设备休眠等待下一任务——前台服务计时与重置闹钟不受休眠影响，下一任务到点重新亮屏。

### 2.3 与旧方案的关键差异

| 项           | 旧方案                                                                 | 新方案                                           |
|-------------|---------------------------------------------------------------------|-----------------------------------------------|
| 打开目标 app    | Intent（`Context.openApplication`）                                   | Dadb `am start -W` 优先，Intent 兜底               |
| 截屏          | MediaProjection（授权会失效）                                              | Adb `screencap` + `pull`，无授权、无兜底              |
| 截屏时机        | 最后 5 秒预请求排队（投影帧机制）                                                  | 超时时刻直接拍（即时命令，无需预请求）                           |
| 回 App 驱动    | SUCCESS 由 `MonitorEvent.ClockInSuccess` 驱动，TIMEOUT 由 `_returnToApp` | 两条路径统一由 `_returnToApp` 驱动，均在 gate 内 kill 之后发出 |
| 成功发结果时机     | 通知一到达即发（`NotificationMonitorService`）                               | 移入 gate 内 SUCCESS 分支，晚于 kill/回家               |
| kill 目标 app | 无                                                                   | 前置（冷启动）+ 后置（善后），双节点、开关控制                      |
| 亮屏/解锁/息屏    | 无（屏幕整夜常亮，或依赖"伪息屏"蒙层伪装）                                              | 任务到点自动亮屏解锁，收尾自动真息屏，设备在任务间隔期休眠省电               |
| 投影授权链路      | 完整保留                                                                | 整体删除                                          |

## 三、已确认的决策

1. **kill 开关**：`KILL_TARGET_APP_KEY`（Boolean）默认 `false`；前置、后置两个节点都受它控制；只用
   `am force-stop`（`am kill` 只杀后台缓存进程，杀不动前台/最近任务态的目标 app）。
2. **远程路径**（`NotificationMonitorService` 远程打卡指令）：截屏同步切 `AdbExecutor`；打开目标 app
   与定时路径同策略（Dadb 优先、Intent 兜底）；`MonitorEvent.ReturnToApp` 逻辑不动。
3. **`RESULT_SOURCE_KEY` 语义**：beta 上精简为 `0=通知（钉钉）、2=Adb截屏`；master 的旧值 1（投影）废弃；*
   *导入旧配置时归一成 2**（意图相同、仅通道换代；Adb 不可用时 reconcile 自动降级为"未选择"并告警，不会误执行）。
4. **端口可配置**：`ADB_PORT_KEY`（Int）默认 5555。Android 11+ 无线调试端口每次开关会变，设备重启后改设置即可恢复。
5. **不做投影兜底**；Intent 打开/回家的兜底保留（纯应用层逻辑，零成本）。
6. **SUCCESS/TIMEOUT 统一收尾**：回 App 不再由 `MonitorEvent.ClockInSuccess` 驱动；`notifyClockIn` 增加
   notice 参数并返回 Boolean，按是否被调度窗口消费分流。

## 四、改造内容

### 4.1 `Constant.kt` 新增配置项

新增 `ADB_PORT_KEY`（Dadb 端口，默认 5555）与 `KILL_TARGET_APP_KEY`（任务结束后强停目标 app 的开关，默认
false）两个配置键；`RESULT_SOURCE_KEY` 语义按第三节第 3 条收敛。

### 4.2 新增 `AdbExecutor`

核心设计原则：

- **短连接**：每次操作 `Dadb.create → use → close`，不持有全局连接，规避 Doze/断连后的僵尸连接；操作整体包超时（10
  秒）。
- **异常收口**：dadb 的传输层错误（连接失败、认证失败、流打开失败等）抛 `AdbException`，操作层结果（pull/push）返回
  `SyncResult` 值不抛异常——执行器内部把两类失败统一收口为 null/false，调用方据此走降级路径，绝不向上抛。
- **探活缓存**：`isAvailable()` 用 `shell echo ok` 探活；结果带 60 秒 TTL 缓存（`availableCached()`），供
  `ResultSourceGuard` 在同步上下文里读取，不能现场探测。
- **密钥**：沿用现有 `filesDir/adbkey`、`adbkey.pub`，生成逻辑收口到 `ensureKeyPair()`。

提供的操作原语及要点：

- `openApp(component)`：`am start -W -n` 启动，**必须校验响应含 "Status: ok"** 才算成功——不用
  monkey，因为 monkey 对不存在的包也可能返回 0。
- `forceStop(pkg)`：`am force-stop`，打卡失败时目标 app 在前台，`am kill` 杀不动，必须 force-stop。
- `goHome()`：`input keyevent 3`。
- `wakeUp()`：`input keyevent 224`（KEYCODE_WAKEUP），只亮屏不解锁；已亮屏时重复执行无副作用。
- `dismissKeyguard()`：`wm dismiss-keyguard`，设备不设锁屏（无密码）场景直接生效，可补
  `input keyevent 82` 兜底。
- `screenOff()`：`input keyevent 223`（KEYCODE_SLEEP）。**禁止用 26（POWER）**——26
  是开合切换：亮屏态按下会息屏、息屏态按下会亮屏，状态不可预知。
- `captureScreen()`：`screencap -p` 写到 `/data/local/tmp` 临时文件 → `pull` 落盘到 app 图片目录 →
  `rm` 清理远端临时文件（清理失败不影响结果）。**注意 dadb 的 pull 参数顺序是"本地在前、远端在后"**
  ，与直觉相反；pull 返回值是 `SyncResult`，要按 Success/Failure 判定。成功返回图片绝对路径，失败返回
  null。
- `launchSelf()`：解析自己的 launcher activity（通过 PackageManager 查询，不写死类名）后 `am start -W`
  拉起，校验方式同 openApp。

### 4.3 `ResultSourceGuard.reconcile` 精简

- 移除 `ProjectionSession.isStateActive()` 依赖，截屏合法性只看 `AdbExecutor.availableCached()`。
- 非钉钉目标：Adb 可用 → 来源 2；不可用 → 未选择（调度器据此跳过剩余任务并告警）。
- 钉钉目标：保留用户有效选择（0=通知 / 2=Adb 截屏），来源失效时按"通知优先、Adb 次之"降级。

### 4.4 `TaskScheduler.executeSchedule` 改造

- **亮屏 + 解锁**：gate 最前、前置 kill 之前。依次执行 `wakeUp()` + `dismissKeyguard()`
  ；两步均幂等，屏幕已亮/keyguard 已收起时重复执行无副作用。亮屏后无需额外等待，后续打开目标 app
  与打卡等待窗口远长于屏幕唤醒耗时。
- **前置 kill**：gate 内、亮屏解锁之后、打开目标 app 之前，按开关执行 `am force-stop`
  ，保证每次任务冷启动；开关状态变量要声明在
  try 外，供收尾阶段复用。
- **打开目标 app**：先解析目标 app 的 launcher 组件，Dadb `am start -W` 失败降级 `openApplication()`
  Intent；两路都失败走现有 `requestStopDueToError`。
- **删除投影预请求机制**：`hasCaptured`、`captureDeferred`、"最后 5 秒 requestCaptureScreen"的 tick
  逻辑整体去掉，倒计时 tick 只剩悬浮窗倒计时更新。
- **TIMEOUT 收尾**（gate 内、按红线顺序）：`AdbExecutor.captureScreen()` 截屏落盘，失败返回值归一为空串（对齐
  MessageDispatcher 的 null/空串/路径三态语义）→ 按开关善后 kill → 发 `_returnToApp` 信号 →
  有图发附件邮件、无图发"截屏失败"文本。
- **SUCCESS 收尾**（gate 内、与 TIMEOUT 同构）：按开关善后 kill → 发 `_returnToApp` 信号 → 用
  `notifyClockIn` 带出来的通知原文发结果消息，发完清空暂存。
- **息屏**（两路径统一的最后一步）：发完 `_returnToApp` 后延迟 2~3 秒执行 `screenOff()`（`keyevent 223`
  ）——延迟用于覆盖 UI 层"回家"动作（goHome + 拉起自己含 1
  秒间隔）的完成时间；息屏后设备休眠，前台服务计时与重置闹钟不受影响，下一任务到点重新走"亮屏 → 解锁"前置。
- **notifyClockIn 签名调整**（`TaskScheduler.kt:575`）：增加 notice 参数（打卡成功通知原文，供 SUCCESS
  收尾发消息用），返回 Boolean 且**调用方必须消费**（原来返回值被忽略）。
- **非钉钉早期跳过判断**（`TaskScheduler.kt:343-367`）：合法性从"来源=1 且投影活跃"改为
  `reconcile() != DEFAULT_INDEX`；跳过告警文案改为"ADB 调试不可用，请检查设备无线调试设置"。
- **调度开始探活告警**（`TaskScheduler.kt:321` 附近）：每轮调度开始做一次 `isAvailable()`
  ，失败推送告警（含端口和检查指引）——无兜底方案下这是唯一防线。

### 4.5 `MainActivity` 改造

- `backToMainActivity`（`MainActivity.kt:680`）：改为 Dadb 优先——按 `BACK_TO_HOME_KEY` 可选先
  `goHome()`，延迟 1 秒后 `launchSelf()`；Dadb 任一步失败时走原 Intent 逻辑（CATEGORY_HOME + 延迟 +
  navigatePageTo）兜底。Dadb 调用放 IO 线程。
- `initOnCreate`（:158）密钥生成改调 `AdbExecutor.ensureKeyPair()`；`overlayPermissionLauncher`
  里的探活代码（:104-121）改调 `AdbExecutor.isAvailable()`，消除重复。
- `MonitorEvent.ClockInSuccess -> backToMainActivity()`（:533）保留不动：分流后该事件只在"
  手动打卡、调度器未等待"时才收到，行为语义与现状一致。

### 4.6 `NotificationMonitorService` 改造

- **打卡成功分支分流**（:108-118）：改为"先调 `notifyClockIn(postTime, notice)` 拿返回值"
  ——被调度窗口消费（true）时本服务不回家、不发消息（交给 gate 内统一时序）；未被消费（false，即手动打卡/无调度等待）时保持旧行为：发
  `ClockInSuccess` 事件 + toast + 立即发消息。现状代码是无条件发事件+发消息的，必须改，否则会与 gate
  内收尾双重触发。
- **远程指令路径截屏切换**（:381）：`CaptureImageService.requestCaptureScreen().await()` 改为
  `AdbExecutor.captureScreen()`，失败归一空串；投影没了，远程路径截屏只剩这一条路，此项为必改。
- **远程指令打开目标 app**：与定时路径同策略（Dadb `am start -W` 优先、Intent 兜底）。远程指令可能
  在设备息屏期到达，打开目标 app 之前同样需要先亮屏 + 解锁（复用 `wakeUp()`/`dismissKeyguard()`
  ）；收尾同定时路径息屏。
- `MonitorEvent.ReturnToApp`（:330/:357）逻辑不动。

### 4.7 `TaskDataManager` 旧值归一

导入路径写回前（:170 附近）：旧值 1（master 投影语义）归一为 2（beta Adb 语义）。放在导出兼容层做，一行转换即可。

## 五、组件清理清单（beta 分支）

| 文件/逻辑                                           | 处理                     |
|-------------------------------------------------|------------------------|
| `CaptureImageService` 整个服务                      | 删除（连同通知通道与投影建立逻辑）      |
| `ProjectionSession`、`ProjectionEvent`           | 删除                     |
| `SettingsActivity` 投影授权流程（:198/:219/:261-270 等） | 授权引导页删除                |
| `MessageDispatcher.sendCaptureDownAlert`（:241）  | 保留但改文案，语义变为"ADB 调试不可用" |
| `MainActivity.kt:289` 的 `RESULT_SOURCE == 1` 判断 | 改为 `== 2` 或删除          |
| `Context.openApplication`                       | 保留（作为 Intent 兜底路径）     |
| `AutomationGate`                                | 不动（互斥机制继续生效）           |
| 邮件/企业微信发送链路（`EmailManager`/`MessageDispatcher`） | 不动                     |

## 六、风险与运维

1. **唯一人工干预点**：设备重启后 adbd 可用性（无线调试开关/端口复位）。app 重启、进程被杀、服务重建均不影响
   Dadb（密钥在 `filesDir`，adbd 独立于本进程）——严格优于现状。
2. **无兜底的代价**：Adb 不可用 = 非钉钉任务必败。防线是"调度开始探活告警 +
   失败跳过剩余任务并说明根因"，故障暴露比授权静默过期更早。
3. **熄屏约束**：链路内"亮屏 → 解锁"先行，正常执行到截屏环节时屏幕必然亮起；仅当亮屏失败（极端场景）才会拍到锁屏/黑屏，日志可据此定位。
4. **息屏与"伪息屏"蒙层的关系**：真息屏（`keyevent 223`）落地后，现有"伪息屏"蒙层（`REMOTE_MASK_MODE`
   ）功能上被覆盖——两者并存会导致下次亮屏时蒙层挡在 DailyTask 之上，干扰后续任务观察。建议 beta
   上启用真息屏后同步关闭伪息屏蒙层，或在设置页做成互斥。
5. **休眠期的时效性**：息屏后设备进入休眠/Doze，TaskScheduler 运行在前台服务内，协程计时与
   `DailyResetAlarmScheduler` 的闹钟不受影响；下一任务到点由 gate 内亮屏节点唤醒设备，无需额外 wake
   lock。
6. **SUCCESS 回家延迟**：比旧方案晚约一个 `force-stop` shell 耗时（几百毫秒），无感。
7. **首次连接确认**：ADB RSA 握手首次会弹"允许调试"确认框，无人值守场景第一次需人工点掉；keyPair
   已持久化，后续免确认。
8. **安全**：开 5555 后任何本机应用可尝试连 adbd；已信任的 key 即可控制设备 shell。私钥存 `filesDir`
   ，设备内风险可接受。
9. **接入新设备/重启后检查项**：开发者选项开启无线调试 → 记下端口 → app 设置页更新端口配置 →
   首次连接确认授权。

## 七、验证清单

- [ ] Dadb 探活：无线调试开启/关闭两种状态下探活结果与告警文案正确
- [ ] 亮屏/解锁：息屏态到点自动亮屏并解锁，已亮屏态重复执行无副作用（幂等）
- [ ] 打开目标 app：`am start -W` 成功路径、目标未安装降级 Intent、Intent 也失败停止任务
- [ ] 前置 kill：开关开启时目标 app 每次冷启动；关闭时不受影响
- [ ] TIMEOUT 路径：截屏落盘 → kill → 回家 → 发结果顺序（日志可验）；截屏失败发文本
- [ ] SUCCESS 路径：kill → 回家 → 发结果顺序；无投影预请求残留
- [ ] 息屏：任务收尾延迟 2~3 秒后自动息屏（`keyevent 223`），下一任务到点能正常亮屏执行
- [ ] 远程指令息屏期到达：亮屏 + 解锁 + 打开目标正常
- [ ] 手动打卡（调度器未运行时钉钉打卡）：MonitorEvent 回家 + 立即发消息旧行为保留
- [ ] 远程打卡指令：截屏走 AdbExecutor、`MonitorEvent.ReturnToApp` 不受影响
- [ ] 非钉钉目标：Adb 不可用时跳过剩余任务并告警，文案为"ADB 调试不可用"
- [ ] 导入兼容：master 导出的含 `RESULT_SOURCE=1` 配置导入 beta 后归一为 2
- [ ] 回家：Dadb 成功路径 / Dadb 失败降级 Intent 路径
- [ ] 清理完成：`CaptureImageService`/`ProjectionSession` 移除后全量编译通过，无残留引用
