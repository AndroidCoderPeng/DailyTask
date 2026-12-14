package com.pengxh.daily.app.utils

import android.os.SystemClock
import android.util.Log
import com.pengxh.daily.app.DailyTaskApplication
import com.pengxh.daily.app.events.TipsEvent
import com.pengxh.daily.app.extensions.formatTime
import com.pengxh.daily.app.extensions.notificationEnable
import com.pengxh.daily.app.extensions.openApplication
import com.pengxh.daily.app.extensions.resolveExecutionTime
import com.pengxh.daily.app.service.ForegroundRunningService
import com.pengxh.daily.app.sqlite.DatabaseWrapper
import com.pengxh.daily.app.sqlite.bean.DailyTaskBean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar

/**
 * 任务调度器
 */
object TaskScheduler {
    // 单个任务的执行结果
    private enum class TaskOutcome { SUCCESS, TIMEOUT, STOPPED }

    private val _isRunning = MutableStateFlow(false)
    val isRunning = _isRunning.asStateFlow()

    /**
     * UI 文本事件（tipsView / adapter 高亮），不参与按钮逻辑
     * */
    private val _tipsEvent = MutableSharedFlow<TipsEvent>(extraBufferCapacity = 64)
    val tipsEvent = _tipsEvent.asSharedFlow()

    /**
     * 超时后回到主页信号（TaskScheduler → MainActivity）
     * */
    private val _returnToApp = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)
    val returnToApp = _returnToApp.asSharedFlow()

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    /**
     * 打卡信号：外部 notifyClockIn() 触发，解除 select{} 阻塞
     * */
    @Volatile
    private var clockInDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var clockInWaitStartedAtMillis: Long? = null

    @Volatile
    private var clockInWaitDeadlineMillis: Long? = null

    @Volatile
    private var clockInNotice: String? = null
    private var lastProcessedDate: LocalDate? = null
    private val resetWaitWakeupChannel = Channel<Unit>(Channel.CONFLATED)

    private val chinaZone = ZoneId.of(Constant.CHINA_ZONE_ID)

    /**
     * 当日判定记录：
     * - lastDecisionWasSkip  今天是否按"跳过"处理（重评估只针对该状态，执行中/已执行不回滚）
     * - reevaluatingToday    本次循环是否为重评估（重评估后仍为跳过时不重复推送通知）
     * - reevaluateRequested  数据/配置变化后的重评估请求，由 waitUntilNextReset 消费
     * - degradedNotifiedDate 降级告警去重（每天最多推一次）
     */
    @Volatile
    private var lastDecisionWasSkip = false

    @Volatile
    private var reevaluatingToday = false

    @Volatile
    private var reevaluateRequested = false

    @Volatile
    private var degradedNotifiedDate: LocalDate? = null

    @Volatile
    private var degradedStartDate: LocalDate? = null

    // 单次异常后最大自动重试次数，超过则彻底停止并告警，避免永久性错误疯狂重试
    private const val MAX_AUTO_RECOVERY_COUNT = 3

    // 异常重试退避时长，给外部条件（网络/数据库/投影服务）恢复的时间
    private const val AUTO_RECOVERY_DELAY_MILLIS = 30_000L

    fun notifyResetWaiters() {
        resetWaitWakeupChannel.trySend(Unit)
    }

    /**
     * 由 ForegroundRunningService 调用，注入协程作用域
     */
    fun attach(serviceScope: CoroutineScope, resumeTask: Boolean) {
        scope?.cancel()
        scope = serviceScope
        // 节假日数据状态变化（就绪/每次成功同步）时，重新评估"今天是否应按跳过处理"
        serviceScope.launch {
            ChinaHolidayManager.dataState.collect { state ->
                if (state is DataState.Ready) {
                    // 今天若是在数据不可用时按工作日调度的，提示可人工纠正
                    val today = LocalDate.now(chinaZone)
                    if (degradedStartDate == today) {
                        degradedStartDate = null
                        try {
                            MessageDispatcher.sendMessage(
                                "节假日数据恢复提醒",
                                "今日任务是在节假日，数据不可用时按工作日调度；如今日实为节假日或休息日，请停止任务后重新启动以纠正"
                            )
                        } catch (e: Exception) {
                            Log.e("TaskScheduler", "发送数据恢复提醒失败", e)
                        }
                    }
                    requestTodayReevaluation("节假日数据更新")
                }
            }
        }

        if (resumeTask) {
            _isRunning.value = false
            startTask()
        }
    }

    fun isRunning(): Boolean {
        return _isRunning.value
    }

    /**
     * 启动每日任务调度
     * 时序：防重复 → 检查协程作用域 → 判断周末/节假日 → 构建排程 → 启动核心循环
     */
    fun startTask(onStarted: ((Boolean) -> Unit)? = null): Boolean {
        if (_isRunning.value) {
            LogFileManager.writeLog("任务已在执行中，忽略重复启动")
            onStarted?.invoke(true)
            return true
        }

        val currentScope = scope
        if (currentScope == null) {
            LogFileManager.writeLog("TaskScheduler scope 未初始化")
            onStarted?.invoke(false)
            return false
        }

        // 用户显式启动：清除"今日已停止"标记
        AppConfig.saveLong(Constant.MANUAL_STOP_UNTIL_KEY, 0L)
        _isRunning.value = true
        AppConfig.saveBoolean(Constant.TASK_SCHEDULER_RUNNING_KEY, true)

        var startReported = false
        fun reportStart(success: Boolean) {
            if (!startReported) {
                startReported = true
                onStarted?.invoke(success)
            }
        }

        // 最后一道防线：任何逃离主循环 try/catch 的异常都在此收口，
        // 保证"调度器挂了"这件事一定被用户感知，而不是静默消失
        val crashHandler = CoroutineExceptionHandler { _, throwable ->
            notifySchedulerError(
                "任务调度器发生未捕获异常并已停止，今日打卡可能无法完成：$throwable", true
            )
        }

        val tempJob = currentScope.launch(crashHandler) {
            var recoveryCount = 0
            while (isActive) {
                try {
                    // 每日自动循环开关：远程"关闭循环"后，调度器不再跨天自动续跑。
                    if (!AppConfig.loadBoolean(Constant.TASK_AUTO_RECYCLE_KEY, true)) {
                        LogFileManager.writeLog("每日自动循环已关闭，任务调度退出")
                        MessageDispatcher.sendMessage(
                            "循环任务状态通知",
                            "每日自动循环已关闭，任务调度已停止，不再自动执行每日任务，如需恢复请发送 DT#开启循环"
                        )
                        ForegroundRunningService.emitNotificationText("每日自动循环已关闭，任务调度已停止")
                        return@launch
                    }

                    // 周期日（本地时钟）：与重置时刻/系统闹钟同口径，只用于"这个周期处理过没有"的去重；
                    // 日历日（中国时区）：节假日/调休数据按中国日期组织，只用于当日分类。
                    val cycleToday = LocalDate.now()
                    val calendarToday = LocalDate.now(chinaZone)

                    // 今天已经处理过了，不再重复
                    if (lastProcessedDate == cycleToday) {
                        reportStart(true)
                        LogFileManager.writeLog("本周期已处理，等待下一次重置")
                        if (isActive) waitUntilNextReset()
                        continue
                    }

                    // 跨年/缓存陈旧兜底：必要时自动补拉一次（内部有每日一次+指数退避保险丝）
                    ChinaHolidayManager.ensureFreshFor(calendarToday)

                    // 局部快照并立即复位，避免"任务列表为空"等提前退出路径把标记泄漏到下一轮
                    val wasReevaluation = reevaluatingToday
                    reevaluatingToday = false

                    var completion: TaskCompletion?
                    var emitCompletionEvent = true
                    val skipReason = getTodaySkipReason(calendarToday)
                    if (skipReason != null) {
                        reportStart(true)
                        lastDecisionWasSkip = true
                        // 重评估后仍为跳过时不再重复推送消息，只刷新通知栏文案
                        if (!wasReevaluation) {
                            _tipsEvent.tryEmit(TipsEvent.DaySkipped(skipReason))
                        }
                        completion = TaskCompletion("今日为${skipReason.label}，任务已跳过")
                        ForegroundRunningService.emitNotificationText(completion.message)
                        emitCompletionEvent = false
                    } else {
                        lastDecisionWasSkip = false
                        val schedule = buildTodaySchedule()
                        if (schedule.isEmpty()) {
                            LogFileManager.writeLog("任务列表为空，停止调度")
                            return@launch
                        }

                        reportStart(true)
                        LogFileManager.writeLog("开始执行每日任务，共 ${schedule.size} 个")
                        completion = executeSchedule(schedule) ?: return@launch
                    }

                    lastProcessedDate = cycleToday
                    AppConfig.saveString(Constant.LAST_RESET_DATE_KEY, Key.todayDateKey())

                    // 今天结束，睡到明天
                    if (isActive) waitUntilNextReset(completion, emitCompletionEvent)

                    // 完整跑完一轮，说明已恢复正常，清零自愈计数
                    recoveryCount = 0
                } catch (ce: CancellationException) {
                    // 主动取消（停止按钮 / 服务销毁）不是故障，必须原样抛出
                    throw ce
                } catch (throwable: Throwable) {
                    LogFileManager.writeLog("任务调度异常：$throwable")
                    if (recoveryCount >= MAX_AUTO_RECOVERY_COUNT) {
                        notifySchedulerError(
                            "任务调度连续异常，自动恢复 $MAX_AUTO_RECOVERY_COUNT 次仍未成功，今日任务已停止，需人工检查。最后一次错误：$throwable",
                            true
                        )
                        return@launch
                    }

                    recoveryCount++
                    notifySchedulerError(
                        "任务调度发生异常，将在 ${AUTO_RECOVERY_DELAY_MILLIS / 1000}s 后自动重试（第 $recoveryCount/$MAX_AUTO_RECOVERY_COUNT 次）。错误：$throwable",
                        false
                    )
                    delay(AUTO_RECOVERY_DELAY_MILLIS)
                }
            }
        }
        job = tempJob
        tempJob.invokeOnCompletion {
            if (job === tempJob) {
                job = null
                _isRunning.value = false
                AppConfig.saveBoolean(Constant.TASK_SCHEDULER_RUNNING_KEY, false)
            }
            reportStart(false)
        }
        return true
    }

    /**
     * 获取当日 flag
     * */
    fun getDayFlag(): String {
        return classifyDay(LocalDate.now(chinaZone)).label
    }

    /**
     * 一轮任务的执行结果
     *
     * 把"是否失败"作为结构化字段传出去，UI 层不再依赖文案关键字判断状态
     * */
    private data class TaskCompletion(
        val message: String, val hasFailure: Boolean = false
    )

    /**
     * 链式任务主循环
     * for 循环保证顺序执行，每个任务经历三个阶段：
     *   阶段1 - delay(到任务时间) + 通知栏秒级倒计时
     *   阶段2 - openApplication() + select{超时|打卡} 竞态等待
     *   阶段3 - 推进到下一个任务（或全部完成 emit Completed）
     */
    private suspend fun CoroutineScope.executeSchedule(schedule: List<ScheduledTask>): TaskCompletion? {
        var successCount = 0
        var failureCount = 0
        var skippedCount = 0
        var screenshotAuthInvalid = false

        // 权限失效会让所有任务白等超时，提前告警暴露根因
        if (!DailyTaskApplication.get().notificationEnable()) {
            MessageDispatcher.sendNotificationDownAlert()
        }

        // Dadb 探活：无投影兜底后这是唯一防线，失败提前告警
        if (!AdbExecutor.isAvailable()) {
            MessageDispatcher.sendMessage(
                "ADB 调试探活告警",
                "adb 不可用（127.0.0.1:${AppConfig.loadInt(Constant.ADB_PORT_KEY, 5555)}），" +
                        "本次任务将降级为 Intent 模式且无法截屏，请检查设备无线调试设置"
            )
        }

        for (task in schedule) {
            val now = System.currentTimeMillis()

            // 任务时间已过，跳过
            if (task.actualTimeMillis <= now) {
                skippedCount++
                LogFileManager.writeLog(
                    "第 ${task.displayIndex} 个任务已过期（计划=${task.plannedTime}，" + "实际=${task.actualTime}），跳过"
                )
                _tipsEvent.tryEmit(
                    TipsEvent.TaskSkipped(
                        task.displayIndex, task.plannedTime, "任务时间已过"
                    )
                )
                continue
            }

            // 非钉钉目标仅支持截屏来源，投影失效则剩余任务均无法获取打卡结果，跳过并说明根因
            val resultSource = ResultSourceGuard.reconcile()
            val targetApp = Constant.getTargetApp()
            if (targetApp != Constant.DING_DING && resultSource == Constant.DEFAULT_INDEX) {
                val remainingCount = schedule.size - task.displayIndex + 1
                skippedCount += remainingCount
                screenshotAuthInvalid = true
                LogFileManager.writeLog(
                    "非钉钉目标仅支持截屏来源，ADB 调试不可用，跳过剩余 $remainingCount 个任务"
                )
                MessageDispatcher.sendMessage(
                    "任务跳过通知",
                    "ADB 调试不可用，剩余 $remainingCount 个任务已跳过，请检查设备无线调试设置"
                )
                for (remaining in schedule) {
                    if (remaining.displayIndex < task.displayIndex) continue
                    _tipsEvent.tryEmit(
                        TipsEvent.TaskSkipped(
                            remaining.displayIndex, remaining.plannedTime, "ADB 调试不可用"
                        )
                    )
                }
                break
            }

            // ====== 阶段 1：倒计时等待 ======
            val delayMs = task.actualTimeMillis - now
            _tipsEvent.tryEmit(
                TipsEvent.Executing(
                    task.displayIndex, schedule.size, task.actualTime, task.plannedTime
                )
            )

            LogFileManager.writeLog(
                "调度第 ${task.displayIndex} 个任务，" + "计划时间=${task.plannedTime}，" + "实际时间=${task.actualTime}，" + "延迟=${delayMs / 1000}s"
            )

            // 精确唤醒闹钟兜底：息屏/省电策略冻结协程时，由系统闹钟把 CPU 唤醒
            TaskAlarmScheduler.schedule(DailyTaskApplication.get(), task.actualTimeMillis)
            updateCountdownWithNotification(
                delayMs, tickIntervalMillis = { remaining ->
                    if (remaining < 60_000L) 1_000L else 10_000L
                }) { remaining ->
                val seconds = (remaining / 1000).toInt()
                ForegroundRunningService.emitNotificationText(
                    "${seconds.formatTime()}后执行第${task.displayIndex}个任务"
                )
            }

            // ====== 阶段 2：打开目标 App，等待打卡或超时 ======
            val waitTimeSeconds = AppConfig.loadInt(
                Constant.WAIT_TIME_KEY, Constant.DEFAULT_WAIT_TIME
            )
            val killAfterTask = AppConfig.loadBoolean(Constant.KILL_TARGET_APP_KEY, false)
            val backToHome = AppConfig.loadBoolean(Constant.BACK_TO_HOME_KEY, true)
            var capturedImagePath: String? = null

            val clockInSignal = CompletableDeferred<Unit>()
            var timeoutJob: Job? = null
            val schedulerScope = this

            // 设备执行权：同一时刻只允许一条流程驱动目标 App/悬浮窗/截屏。
            // 谁先到谁先执行，后到的排队等待（互斥，不抢占）。
            val outcome = AutomationGate.withDevice(AutomationGate.Owner.SCHEDULED) {
                clockInWaitStartedAtMillis = System.currentTimeMillis()
                clockInWaitDeadlineMillis = null
                clockInDeferred = clockInSignal
                var result: TaskOutcome
                try {
                    // 前置节点：亮屏 → 解锁 → 前置 kill（均幂等）
                    AdbExecutor.wakeUp()
                    AdbExecutor.dismissKeyguard()
                    if (killAfterTask) {
                        AdbExecutor.forceStop(targetApp)
                    }

                    // 打开目标 App：openApplication 内部 ADB 优先，Intent 兜底
                    val opened = DailyTaskApplication.get().openApplication()
                    if (!opened) {
                        requestStopDueToError("无法打开目标应用，任务已停止")
                        result = TaskOutcome.STOPPED
                    } else {
                        clockInWaitDeadlineMillis =
                            System.currentTimeMillis() + waitTimeSeconds * 1000L

                        val activeTimeoutJob = schedulerScope.launch {
                            updateCountdownWithNotification(waitTimeSeconds * 1000L) { remaining ->
                                FloatingWindowController.updateTime((remaining / 1000).toInt())
                            }
                        }
                        timeoutJob = activeTimeoutJob

                        result = select {
                            // 分支 A：超时
                            activeTimeoutJob.onJoin { TaskOutcome.TIMEOUT }

                            // 分支 B：打卡成功
                            clockInSignal.onAwait { TaskOutcome.SUCCESS }
                        }
                    }
                } finally {
                    timeoutJob?.cancel()
                    if (clockInDeferred === clockInSignal) {
                        clockInDeferred = null
                        clockInWaitStartedAtMillis = null
                        clockInWaitDeadlineMillis = null
                    }
                }

                when (result) {
                    TaskOutcome.TIMEOUT -> {
                        // a. 截屏落盘（红线：先截屏后 kill）；null（失败）归一为 ""
                        capturedImagePath = AdbExecutor.captureScreen()

                        // b. 善后 kill
                        if (killAfterTask) {
                            AdbExecutor.forceStop(targetApp)
                        }

                        // c. 回家
                        if (backToHome) {
                            _returnToApp.tryEmit(Unit)
                        }

                        // d. 发结果
                        val imagePath = capturedImagePath
                        if (imagePath == null) {
                            MessageDispatcher.sendMessage(
                                "任务执行结果通知", "Adb 截屏失败，无法获取图像"
                            )
                        } else {
                            MessageDispatcher.sendAttachmentMessage(
                                "任务执行结果通知",
                                "任务已执行完成，打卡结果请查看截图自行确认",
                                imagePath
                            )
                        }
                    }

                    TaskOutcome.SUCCESS -> {
                        // b. 善后 kill（打卡成功通知已被监听收到，杀进程不影响结果）
                        if (killAfterTask) {
                            AdbExecutor.forceStop(targetApp)
                        }

                        // c. 回家
                        if (backToHome) {
                            _returnToApp.tryEmit(Unit)
                        }

                        // d. 发结果（打卡成功通知原文，由 notifyClockIn 携带）
                        clockInNotice?.let {
                            MessageDispatcher.sendMessage("", it)
                        }
                        clockInNotice = null
                    }

                    TaskOutcome.STOPPED -> Unit
                }

                // 息屏：统一收尾最后一步，延迟覆盖 UI 层"回家"动作（backHome + 拉起自己含 1s 间隔）
                if (result != TaskOutcome.STOPPED) {
                    delay(3_000L)
                    AdbExecutor.screenOff()
                }

                result
            }

            if (outcome == TaskOutcome.STOPPED) {
                return null
            }

            // ====== 阶段 3：回到主界面，处理结果 ======
            val taskSuccess = outcome == TaskOutcome.SUCCESS
                    || (outcome == TaskOutcome.TIMEOUT && resultSource == 1 && capturedImagePath != null)
            if (taskSuccess) {
                successCount++
            } else {
                failureCount++
            }
        }

        // ====== 全部完成 ======
        TaskAlarmScheduler.cancel(DailyTaskApplication.get())
        val message = when {
            successCount + failureCount == 0 && skippedCount == 0 -> "无任务可供执行"
            successCount + failureCount == 0 && screenshotAuthInvalid -> "ADB 调试不可用，剩余 $skippedCount 个任务已跳过，请检查设备无线调试设置"
            successCount + failureCount == 0 -> "今日所有任务均已过期，跳过（$skippedCount 个），无需执行"

            skippedCount > 0 -> "今日任务处理完毕（成功 $successCount 个，失败 $failureCount 个，跳过 $skippedCount 个）"

            else -> "今日任务处理完毕（成功 $successCount 个，失败 $failureCount 个）"
        }
        LogFileManager.writeLog(message)
        ForegroundRunningService.emitNotificationText(message)
        return TaskCompletion(message, hasFailure = failureCount > 0 || screenshotAuthInvalid)
    }

    /**
     * 调试用：非 null 时跳过真实计算，直接使用指定秒数
     * 生产环境保持 null
     */
    @Volatile
    var debugWaitSeconds: Long? = null

    /**
     * 等待到下一个每日重置时间
     */
    private suspend fun waitUntilNextReset(
        completion: TaskCompletion? = null, emitCompletionEvent: Boolean = true
    ) {
        debugWaitSeconds?.let {
            delay(it * 1000)
            return
        }

        val targetMillis = nextResetTimeMillis()
        val initialWaitSeconds =
            ((targetMillis - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
        LogFileManager.writeLog("等待 ${initialWaitSeconds}s 后进入下一个任务周期")

        // 只发一次静态通知，不每秒刷新
        if (emitCompletionEvent) {
            _tipsEvent.tryEmit(
                TipsEvent.Completed(completion?.message, completion?.hasFailure == true)
            )
        }
        ForegroundRunningService.emitNotificationText(
            "${completion?.message ?: "今日任务已全部执行完毕"}，等待下次任务"
        )

        DailyResetAlarmScheduler.schedule(DailyTaskApplication.get())
        while (true) {
            // 判定条件变化（数据/配置更新）：立即返回主循环重新分类今日，不等下一个重置点
            if (reevaluateRequested) {
                reevaluateRequested = false
                LogFileManager.writeLog("收到重评估请求，返回主循环重新判定今日任务")
                return
            }

            val remainingMillis = (targetMillis - System.currentTimeMillis()).coerceAtLeast(1)
            withTimeoutOrNull(remainingMillis) {
                resetWaitWakeupChannel.receive()
            }

            if (System.currentTimeMillis() >= targetMillis) {
                return
            }
        }
    }

    /**
     * 打卡成功通知
     * 仅接受当前任务等待窗口内的通知，避免迟到通知完成后续任务。
     *
     * @return true 表示通知已被调度器消费（回家/发结果由调度器收尾统一处理）；
     *         false 表示当前无调度等待窗口（手动打卡场景），调用方保持旧行为
     */
    fun notifyClockIn(postedAtMillis: Long, notice: String? = null): Boolean {
        val signal = clockInDeferred ?: return false
        val windowStartMillis = clockInWaitStartedAtMillis ?: return false
        val windowDeadlineMillis = clockInWaitDeadlineMillis
        if (postedAtMillis < windowStartMillis || (windowDeadlineMillis != null && postedAtMillis > windowDeadlineMillis)) {
            LogFileManager.writeLog("忽略等待窗口外的打卡成功通知：$postedAtMillis")
            return false
        }
        // 远程打卡指令已代打卡：其"成功"通知不计入定时任务
        if (AutomationGate.belongsToRemoteDrive(postedAtMillis)) {
            LogFileManager.writeLog("忽略远程打卡指令产生的成功通知：$postedAtMillis")
            return false
        }
        clockInNotice = notice
        return signal.complete(Unit)
    }

    fun stopTask() {
        TaskAlarmScheduler.cancel(DailyTaskApplication.get())
        val wasRunning = _isRunning.value
        if (wasRunning) {
            LogFileManager.writeLog("停止执行每日任务")
        } else {
            LogFileManager.writeLog("任务未运行，仅记录今日停止标记")
        }

        job?.cancel()
        job = null
        _isRunning.value = false
        // 手动停止后"今日已处理"作废：
        // 否则停止 → 新增任务 → 再点启动时，主循环会走"今日已处理，等待下一次重置"的
        lastProcessedDate = null
        AppConfig.saveBoolean(Constant.TASK_SCHEDULER_RUNNING_KEY, false)
        // 记录截止时刻：下一个重置点之前，兜底检查不再自动拉起任务
        AppConfig.saveLong(
            Constant.MANUAL_STOP_UNTIL_KEY,
            nextResetTimeMillis()
        )
        ForegroundRunningService.emitNotificationText("为保证程序正常运行，请勿移除此通知")
    }

    /**
     * 发送调度异常告警，并确保"告警动作本身"不会二次崩溃。
     *
     * 无人值守的关键：调度挂了必须让用户知道。因此日志、通知栏、消息渠道三条路都尝试，
     * 且每一路各自 try/catch 互不牵连——即使渠道或文件 IO 故障，也不会因此把主循环再炸一次。
     *
     * @param fatal true 表示调度已彻底停止（不再自愈）
     */
    private fun notifySchedulerError(message: String, fatal: Boolean) {
        try {
            LogFileManager.writeLog(message)
        } catch (e: Exception) {
            Log.e("TaskScheduler", "写入调度日志失败", e)
        }
        try {
            ForegroundRunningService.emitNotificationText(
                if (fatal) "任务调度已异常停止，请检查" else "任务调度异常，正在重试"
            )
        } catch (e: Exception) {
            Log.e("TaskScheduler", "更新通知栏失败", e)
        }
        try {
            MessageDispatcher.sendMessage(
                if (fatal) "任务异常告警（已停止）" else "任务异常告警", message
            )
        } catch (e: Exception) {
            Log.e("TaskScheduler", "发送异常告警失败", e)
        }
    }

    /**
     * 因外部错误请求停止（目标 App 未安装、启动失败等）
     *
     * 与 stopTask() 的区别：
     *   stopTask()     — 用户主动点击"停止"，发消息通知
     *   requestStopDueToError() — 系统错误停止，不发消息通知，只重置调度器
     */
    fun requestStopDueToError(reason: String) {
        LogFileManager.writeLog("因错误请求停止：$reason")
        TaskAlarmScheduler.cancel(DailyTaskApplication.get())
        val shouldNotify = _isRunning.value
        job?.cancel()
        job = null
        _isRunning.value = false
        // 与 stopTask() 同理：异常停止后"今日已处理"作废，手动重启时重新评估当天剩余任务
        lastProcessedDate = null
        AppConfig.saveBoolean(Constant.TASK_SCHEDULER_RUNNING_KEY, false)
        // 错误停止同样记录截止时刻，避免兜底检查每分钟重启导致反复报错
        AppConfig.saveLong(
            Constant.MANUAL_STOP_UNTIL_KEY,
            nextResetTimeMillis()
        )
        if (shouldNotify) {
            ForegroundRunningService.emitNotificationText(reason)
            MessageDispatcher.sendMessage("任务停止通知", reason)
        }
    }

    /**
     * 自校准倒计时 tick，支持 UI 回调。
     * 使用 elapsedRealtime 确保休眠唤醒后剩余时间准确。
     */
    private suspend fun CoroutineScope.updateCountdownWithNotification(
        totalMs: Long,
        tickIntervalMillis: (remainingMs: Long) -> Long = { 1_000L },
        onTick: (remainingMs: Long) -> Unit
    ) {
        val target = SystemClock.elapsedRealtime() + totalMs
        while (isActive) {
            val remaining = target - SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            onTick(remaining)
            val step = minOf(tickIntervalMillis(remaining), remaining).coerceAtLeast(1)
            delay(step)
        }
    }

    private suspend fun getTodaySkipReason(today: LocalDate): DayFlag? {
        val skipHoliday = AppConfig.loadBoolean(Constant.SKIP_HOLIDAY_KEY, true)
        val skipRestDay = AppConfig.loadBoolean(Constant.SKIP_REST_DAY_KEY, true)
        if (!skipHoliday && !skipRestDay) return null

        // 数据未就绪时等待（读本地缓存通常 <1s）
        if (!ChinaHolidayManager.awaitDataReady() || !ChinaHolidayManager.isCurrentYearCovered()) {
            LogFileManager.writeLog("节假日数据不可用，今日按工作日降级执行")
            degradedStartDate = today   // 记录降级起点，数据恢复时触发人工纠正提醒
            notifyDegradedOnce(today)
            return null
        }

        val dayFlag = classifyDay(today)
        when (dayFlag) {
            DayFlag.SubstituteWorkday -> {
                LogFileManager.writeLog("今日为调休补班日，正常执行任务")
            }

            DayFlag.Holiday -> {
                LogFileManager.writeLog("今日为法定节假日，跳过任务")
            }

            DayFlag.RestDay -> {
                LogFileManager.writeLog("今日为休息日，跳过任务")
            }

            DayFlag.Workday -> Unit
        }
        val shouldSkip = when (dayFlag) {
            DayFlag.Holiday -> skipHoliday
            DayFlag.RestDay -> skipRestDay
            else -> dayFlag.shouldSkip
        }
        return dayFlag.takeIf { shouldSkip }
    }

    /**
     * 降级告警去重：每天最多推送一次
     * */
    private fun notifyDegradedOnce(today: LocalDate) {
        if (degradedNotifiedDate == today) return
        degradedNotifiedDate = today
        try {
            MessageDispatcher.sendMessage(
                "节假日数据告警",
                "今日节假日数据不可用，任务将按工作日降级执行；如今日实际为节假日或休息日，请手动处理"
            )
        } catch (e: Exception) {
            Log.e("TaskScheduler", "发送节假日数据告警失败", e)
        }
    }

    private fun classifyDay(date: LocalDate): DayFlag {
        return when {
            ChinaHolidayManager.isWorkday(date) -> DayFlag.SubstituteWorkday
            ChinaHolidayManager.isHoliday(date) -> DayFlag.Holiday
            CustomWorkdayManager.isWeekdayRestDay(date) -> DayFlag.RestDay
            else -> DayFlag.Workday
        }
    }

    /**
     * 当日判定条件变化（节假日数据更新 / 跳过配置变更）后请求重新评估。
     *
     * 仅当"今天已按跳过处理且正在等待下一个周期"时生效：
     * - 不会打断正在执行的任务（lastDecisionWasSkip=false 时直接忽略）
     * - 重判后若变为执行，executeSchedule 会自动跳过已过期任务，不会重复打卡
     * - 重判后若仍为跳过，不会重复推送跳过消息
     */
    fun requestTodayReevaluation(reason: String) {
        val today = LocalDate.now()
        if (!_isRunning.value || lastProcessedDate != today || !lastDecisionWasSkip) return
        LogFileManager.writeLog("今日判定条件变化（$reason），作废跳过判定并重新评估")
        lastDecisionWasSkip = false
        lastProcessedDate = null
        reevaluatingToday = true
        reevaluateRequested = true
        notifyResetWaiters()
    }

    /**
     * 从数据库加载所有任务，计算出当日实际执行时间，按时间排序
     * */
    private suspend fun buildTodaySchedule(): List<ScheduledTask> {
        val allTasks = withContext(Dispatchers.IO) {
            DatabaseWrapper.loadAllTask()
        }
        if (allTasks.isEmpty()) return emptyList()

        // 任务触发时刻跟随用户本地时钟（与重置时刻/系统闹钟同一口径）；
        val baseMillis =
            LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

        return allTasks.map { task ->
            val actualTime = task.resolveExecutionTime()
            val timeParts = actualTime.split(":").map { it.toInt() }
            val actualMillis =
                baseMillis + timeParts[0] * 3_600_000L + timeParts[1] * 60_000L + timeParts[2] * 1_000L
            Triple(task, actualTime, actualMillis)
        }.sortedBy { it.third }.mapIndexed { index, (task, actualTime, actualMillis) ->
            ScheduledTask(task, index + 1, task.time, actualTime, actualMillis)
        }
    }

    private fun nextResetTimeMillis(): Long {
        val now = Calendar.getInstance()
        val target = now.clone() as Calendar
        target.set(Calendar.HOUR_OF_DAY, Constant.DEFAULT_RESET_HOUR)
        target.set(Calendar.MINUTE, 0)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)

        if (now.timeInMillis >= target.timeInMillis) {
            target.add(Calendar.DATE, 1)
        }

        return target.timeInMillis
    }

    private data class ScheduledTask(
        val task: DailyTaskBean,
        val displayIndex: Int,
        val plannedTime: String,
        val actualTime: String,
        val actualTimeMillis: Long
    )

    /**
     * 是否处于"今日已手动停止"状态（本地停止 / 远程 DT#终止任务）
     * 截止到下一个重置时刻，用于阻止兜底逻辑把任务重新拉起
     */
    fun isManuallyStopped(): Boolean {
        return System.currentTimeMillis() < AppConfig.loadLong(Constant.MANUAL_STOP_UNTIL_KEY, 0L)
    }
}
