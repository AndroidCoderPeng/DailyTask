package com.pengxh.daily.app.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.github.gzuliyujiang.wheelpicker.widget.TimeWheelLayout
import com.google.android.material.button.MaterialButton
import com.pengxh.daily.app.R
import com.pengxh.daily.app.adapter.DailyTaskAdapter
import com.pengxh.daily.app.base.KotlinBaseActivity
import com.pengxh.daily.app.databinding.ActivityMainBinding
import com.pengxh.daily.app.events.MainEvent
import com.pengxh.daily.app.events.MonitorEvent
import com.pengxh.daily.app.events.TipsEvent
import com.pengxh.daily.app.extensions.isApplicationExist
import com.pengxh.daily.app.extensions.navigatePageTo
import com.pengxh.daily.app.extensions.show
import com.pengxh.daily.app.extensions.showActionSheet
import com.pengxh.daily.app.extensions.showCustomDialog
import com.pengxh.daily.app.extensions.toTimeEntity
import com.pengxh.daily.app.service.FloatingWindowService
import com.pengxh.daily.app.service.ForegroundRunningService
import com.pengxh.daily.app.service.NotificationMonitorService
import com.pengxh.daily.app.utils.AdbExecutor
import com.pengxh.daily.app.utils.AppConfig
import com.pengxh.daily.app.utils.ChinaHolidayManager
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.CustomWorkdayManager
import com.pengxh.daily.app.utils.DailyTask
import com.pengxh.daily.app.utils.Key
import com.pengxh.daily.app.utils.LogFileManager
import com.pengxh.daily.app.utils.MessageDispatcher
import com.pengxh.daily.app.utils.ResultSourceGuard
import com.pengxh.daily.app.utils.TaskListState
import com.pengxh.daily.app.utils.TaskScheduler
import com.pengxh.daily.app.utils.WatermarkDrawable
import com.pengxh.daily.app.vm.MainViewModel
import com.pengxh.daily.app.widget.ChainLineDecoration
import com.pengxh.daily.app.widget.DeletableEditText
import com.pengxh.daily.app.widget.SettingItemView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

class MainActivity : KotlinBaseActivity<ActivityMainBinding>() {

    private val permissionContract = ActivityResultContracts.StartActivityForResult()
    private val mainViewModel: MainViewModel by viewModels()
    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }

    private val dailyTaskAdapter by lazy {
        DailyTaskAdapter().apply {
            setOnItemClickListener(object : DailyTaskAdapter.OnItemClickListener {
                override fun onItemClick(position: Int) {
                    itemClick(position)
                }

                override fun onItemLongClick(position: Int) {
                    itemLongClick(position)
                }
            })
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(permissionContract) {
        startFloatingWindowService()
    }

    override fun initViewBinding(): ActivityMainBinding {
        return ActivityMainBinding.inflate(layoutInflater)
    }

    override fun setupTopBarLayout() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT

        ViewCompat.setOnApplyWindowInsetsListener(binding.toolbar) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, systemBars.top, view.paddingRight, 0)
            insets
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.recyclerView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(view.paddingLeft, 0, view.paddingRight, systemBars.bottom)
            insets
        }

        WindowInsetsControllerCompat(window, binding.rootView).isAppearanceLightStatusBars = true

        updateToolbarTitle()
    }

    private fun updateToolbarTitle() {
        val today = LocalDate.now(ZoneId.of(Constant.CHINA_ZONE_ID))
        binding.toolbar.title = String.format(
            Locale.CHINA,
            "%02d月%02d日 %s（%s）",
            today.monthValue,
            today.dayOfMonth,
            CustomWorkdayManager.getDayLabel(today.dayOfWeek),
            TaskScheduler.getDayFlag()
        )
    }

    @SuppressLint("BatteryLife")
    override fun initOnCreate(savedInstanceState: Bundle?) {
        AdbExecutor.ensureKeyPair()
        lifecycleScope.launch(Dispatchers.IO) {
            AdbExecutor.isAvailable()
        }

        val powerManager = getSystemService(PowerManager::class.java)
        if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                intent.data = "package:$packageName".toUri()
                startActivity(intent)
            }
        }

        binding.contentView.background = WatermarkDrawable(this, DailyTask.getWatermarkText())
        binding.recyclerView.adapter = dailyTaskAdapter
        binding.recyclerView.addItemDecoration(ChainLineDecoration(this))

        startCoreServices()

        updateResetTimeText()

        // 兜底检查是否有错过的每日重置
        checkMissedReset()
    }

    override fun observeRequestState() {
        observeChinaHoliday()
        observeTaskListState()
        observeMainEvents()
        observeResetCountdown()
        observeMonitorEvents()
        observeSchedulerState()
        observeReturnToApp()
        observeTipsEvents()
    }

    override fun initEvent() {
        binding.toolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.menu_add_task -> {
                    if (TaskScheduler.isRunning()) {
                        showTaskRunningToast("添加")
                        return@setOnMenuItemClickListener true
                    }

                    showActionSheet(R.layout.sheet_add_task) { view, dialog ->
                        val timePicker = view.findViewById<TimeWheelLayout>(R.id.timePicker)
                        view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                            val time = String.format(
                                Locale.CHINA, "%02d:%02d:%02d",
                                timePicker.selectedHour,
                                timePicker.selectedMinute,
                                timePicker.selectedSecond
                            )
                            mainViewModel.addTask(time)
                            dialog.dismiss()
                        }
                    }
                }

                R.id.menu_settings -> {
                    showCustomDialog(R.layout.dialog_usage_notice, false) { view, dialog ->
                        view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                            dialog.dismiss()
                            navigatePageTo<SettingsActivity>()
                        }
                    }
                }
            }
            true
        }

        binding.executeTaskButton.setOnClickListener {
            if (TaskScheduler.isRunning()) {
                doStopTask()
            } else {
                lifecycleScope.launch {
                    if (!mainViewModel.hasTasks()) {
                        "循环任务启动失败，请先添加任务时间点".show(this@MainActivity)
                        return@launch
                    }
                    TaskScheduler.startTask()
                }
            }
        }

        binding.importTaskView.setOnClickListener {
            showCustomDialog(R.layout.dialog_import_input) { view, dialog ->
                val inputView = view.findViewById<DeletableEditText>(R.id.inputView)
                view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                    val json = inputView.text.toString()
                    mainViewModel.importTasks(json)
                    dialog.dismiss()
                }
                view.findViewById<MaterialButton>(R.id.cancelButton).setOnClickListener {
                    dialog.dismiss()
                }
            }
        }

        binding.exportTaskView.setOnClickListener {
            lifecycleScope.launch {
                mainViewModel.exportTasks()
            }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    override fun onResume() {
        super.onResume()
        LogFileManager.writeLog("onResume: $packageName 回到前台")
        if (!Settings.canDrawOverlays(this)) {
            "悬浮窗权限未开启，部分功能可能无法正常使用".show(this)
        }
        updateToolbarTitle()

        // 配置页可能修改了随机时间开关/范围，回来时重绑定列表刷新 randomTimeView
        dailyTaskAdapter.notifyDataSetChanged()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        LogFileManager.writeLog("onNewIntent: $packageName 回到前台")

        if (AppConfig.loadInt(Constant.RESULT_SOURCE_KEY, Constant.DEFAULT_INDEX) == 1
            && !AdbExecutor.availableCached()
        ) {
            LogFileManager.writeLog("ADB 调试不可用")
            "ADB 调试不可用，请检查设备无线调试设置".show(this)
            ResultSourceGuard.reconcile()
        }
    }

    /**
     * 启动核心服务：悬浮窗 + 前台服务
     *
     * 前台服务负责保活、托管 TaskScheduler 协程作用域以及每日重置
     * */
    private fun startCoreServices() {
        // 显示悬浮窗
        if (Settings.canDrawOverlays(this)) {
            startFloatingWindowService()
        } else {
            // 悬浮窗权限并显示悬浮窗
            overlayPermissionLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }

        Intent(this, ForegroundRunningService::class.java).apply {
            startForegroundService(this)
        }
    }

    private fun observeChinaHoliday() {
        lifecycleScope.launch {
            ChinaHolidayManager.dataState.collect {
                updateToolbarTitle()
            }
        }
    }

    /**
     * 订阅任务列表状态 → 渲染列表与空态
     * */
    private fun observeTaskListState() {
        lifecycleScope.launch {
            mainViewModel.taskListState.collect { state ->
                when (state) {
                    // 还没加载完，保持布局默认状态，避免空态闪一下
                    is TaskListState.Initial -> Unit

                    is TaskListState.Loaded -> {
                        dailyTaskAdapter.refresh(state.tasks)
                        binding.taskCountView.text = state.tasks.size.toString()
                        updateEmptyState(state.tasks.isEmpty())
                    }
                }
            }
        }
    }

    private fun observeMainEvents() {
        lifecycleScope.launch {
            mainViewModel.events.collect { event ->
                when (event) {
                    MainEvent.TaskTimeExists -> "任务时间点已存在".show(this@MainActivity)

                    MainEvent.TaskAdded -> checkMissedReset()

                    is MainEvent.ImportSuccess -> handleImportSuccess(event)

                    is MainEvent.ImportError -> event.message.show(this@MainActivity)

                    is MainEvent.ExportSuccess -> {
                        showActionSheet(R.layout.sheet_export_result) { view, dialog ->
                            val content = event.json
                            view.findViewById<SettingItemView>(R.id.qqItemView)
                                .setOnClickListener {
                                    shareTextTo(Constant.QQ, "QQ", content)
                                    dialog.dismiss()
                                }
                            view.findViewById<SettingItemView>(R.id.wxItemView)
                                .setOnClickListener {
                                    shareTextTo(Constant.WECHAT, "微信", content)
                                    dialog.dismiss()
                                }
                            view.findViewById<SettingItemView>(R.id.timItemView)
                                .setOnClickListener {
                                    shareTextTo(Constant.TIM, "TIM", content)
                                    dialog.dismiss()
                                }
                            view.findViewById<SettingItemView>(R.id.alipayItemView)
                                .setOnClickListener {
                                    shareTextTo(Constant.ZFB, "支付宝", content)
                                    dialog.dismiss()
                                }
                            view.findViewById<SettingItemView>(R.id.clipboardItemView)
                                .setOnClickListener {
                                    val cipData = ClipData.newPlainText("TaskConfig", content)
                                    clipboard.setPrimaryClip(cipData)
                                    "已复制到剪贴板".show(this@MainActivity)
                                    dialog.dismiss()
                                }
                            view.findViewById<MaterialButton>(R.id.cancelButton)
                                .setOnClickListener {
                                    dialog.dismiss()
                                }
                        }
                    }
                }
            }
        }
    }

    private fun shareTextTo(packageName: String, appName: String, text: String) {
        if (!isApplicationExist(packageName)) {
            "请先安装${appName}".show(this)
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage(packageName)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            e.printStackTrace()
            "分享失败".show(this)
        }
    }

    private fun observeResetCountdown() {
        lifecycleScope.launch {
            ForegroundRunningService.resetTickTime.collect { text ->
                binding.repeatTimeView.text = text
                updateToolbarTitle()
            }
        }
    }

    private fun updateResetTimeText() {
        binding.resetTimeView.text = String.format(
            Locale.CHINA, "每天 %02d:00 重置", Constant.DEFAULT_RESET_HOUR
        )
    }

    private fun updateStatePill(running: Boolean) {
        binding.stateTextView.text = if (running) "运行中" else "未运行"
        val colorRes = if (running) R.color.success_color else R.color.text_secondary_color
        binding.stateTextView.setTextColor(getColor(colorRes))
        binding.stateCardView.setCardBackgroundColor(
            if (running) {
                // 成功色 12% 透明度软背景
                ColorUtils.setAlphaComponent(getColor(R.color.success_color), 0x1F)
            } else {
                getColor(R.color.back_ground_color)
            }
        )
    }

    private fun observeMonitorEvents() {
        lifecycleScope.launch {
            NotificationMonitorService.events.collect { event -> handleMonitorEvent(event) }
        }
    }

    private fun observeSchedulerState() {
        lifecycleScope.launch {
            TaskScheduler.isRunning.collectLatest { running ->
                updateStatePill(running)
                binding.executeTaskButton.setIconTintResource(R.color.white)
                if (running) {
                    binding.executeTaskButton.apply {
                        setIconResource(R.mipmap.ic_stop)
                        backgroundTintList = getColorStateList(R.color.red)
                        text = "停止今日任务"
                    }
                } else {
                    dailyTaskAdapter.updateCurrentTaskState(-1)
                    binding.tipsView.text = ""
                    binding.executeTaskButton.apply {
                        setIconResource(R.mipmap.ic_start)
                        backgroundTintList = getColorStateList(R.color.theme_color)
                        text = "启动今日任务"
                    }
                }
            }
        }
    }

    /**
     * 订阅超时回主页信号
     * */
    private fun observeReturnToApp() {
        lifecycleScope.launch {
            TaskScheduler.returnToApp.collectLatest {
                backToMainActivity()
            }
        }
    }

    /**
     * 订阅 TipsEvent → tipsView + adapter 高亮
     * */
    private fun observeTipsEvents() {
        lifecycleScope.launch {
            TaskScheduler.tipsEvent.collectLatest { event -> handleTipsEvent(event) }
        }
    }

    /**
     * NotificationMonitorService 状态观察 → UI 更新
     * */
    private fun handleMonitorEvent(event: MonitorEvent) {
        when (event) {
            is MonitorEvent.ClockInSuccess -> backToMainActivity()
            is MonitorEvent.ReturnToApp -> backToMainActivity()
        }
    }

    /**
     * TaskScheduler 任务事件 → UI 更新
     * */
    private fun handleTipsEvent(event: TipsEvent) {
        when (event) {
            is TipsEvent.DaySkipped -> {
                val reason = "今日为${event.dayFlag.label}"
                binding.tipsView.text = "$reason，跳过任务"
                MessageDispatcher.sendMessage(
                    "任务跳过通知",
                    "$reason，任务已自动跳过，请注意下次打卡时间"
                )
            }

            is TipsEvent.TaskSkipped -> {
                dailyTaskAdapter.markSkipped(event.index - 1)
                LogFileManager.writeLog("第 ${event.index} 个任务跳过：${event.reason}（计划 ${event.plannedTime}）")
            }

            is TipsEvent.Executing -> {
                binding.tipsView.text = "准备执行第 ${event.index} 个任务"
                dailyTaskAdapter.updateCurrentTaskState(event.index - 1, event.actualTime)

                val content = buildString {
                    appendLine("准备执行第 ${event.index} 个任务")
                    appendLine("计划时间：${event.plannedTime}")
                    append("实际时间：${event.actualTime}")
                }
                MessageDispatcher.sendMessage("任务执行通知", content)
            }

            is TipsEvent.Completed -> {
                dailyTaskAdapter.updateCurrentTaskState(-1)
                val message = event.message ?: "今日任务已全部执行完毕"
                binding.tipsView.text = "$message，等待下次任务"
                LogFileManager.writeLog(message)
                MessageDispatcher.sendMessage("任务状态通知", message)
            }
        }
    }

    private fun updateEmptyState(isEmpty: Boolean) {
        binding.recyclerView.visibility = if (isEmpty) View.GONE else View.VISIBLE
        binding.emptyView.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    /**
     * 列表项单击：修改任务时间
     * */
    private fun itemClick(position: Int) {
        if (TaskScheduler.isRunning()) {
            showTaskRunningToast("修改")
            return
        }
        val item = dailyTaskAdapter.itemAt(position) ?: return
        showActionSheet(R.layout.sheet_edit_task) { view, dialog ->
            val timePicker = view.findViewById<TimeWheelLayout>(R.id.timePicker)
            timePicker.setDefaultValue(item.time.toTimeEntity())
            view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                val time = String.format(
                    Locale.CHINA, "%02d:%02d:%02d",
                    timePicker.selectedHour,
                    timePicker.selectedMinute,
                    timePicker.selectedSecond
                )
                mainViewModel.updateTaskTime(item, time)
                dialog.dismiss()
            }
        }
    }

    /**
     * 列表项长按：删除任务
     * */
    private fun itemLongClick(position: Int) {
        if (TaskScheduler.isRunning()) {
            showTaskRunningToast("删除")
            return
        }
        val item = dailyTaskAdapter.itemAt(position) ?: return
        showCustomDialog(R.layout.dialog_delete_task) { view, dialog ->
            view.findViewById<TextView>(R.id.textView).text = "确定要删除 ${item.time} 的任务吗？"
            view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                mainViewModel.deleteTask(item)
                dialog.dismiss()
            }
            view.findViewById<MaterialButton>(R.id.cancelButton).setOnClickListener {
                dialog.dismiss()
            }
        }
    }

    private fun handleImportSuccess(event: MainEvent.ImportSuccess) {
        if (event.count > 0) {
            checkMissedReset()
        }
        if (event.warnings.isEmpty()) {
            "任务导入成功".show(this@MainActivity)
        } else {
            showCustomDialog(R.layout.dialog_import_result) { view, dialog ->
                view.findViewById<TextView>(R.id.textView).text = event.warnings.joinToString("\n")
                view.findViewById<MaterialButton>(R.id.confirmButton).setOnClickListener {
                    dialog.dismiss()
                }
            }
        }
    }

    private fun doStopTask() {
        if (!TaskScheduler.isRunning()) return
        TaskScheduler.stopTask()
        MessageDispatcher.sendMessage("停止任务通知", "任务已终止，今日不再自动执行，下次重置后恢复")
    }

    private fun backToMainActivity() {
        lifecycleScope.launch {
            val backToHome = AppConfig.loadBoolean(Constant.BACK_TO_HOME_KEY, true)
            val adbReturned = withContext(Dispatchers.IO) {
                runCatching {
                    val homeOk = if (backToHome) AdbExecutor.backHome() else true
                    delay(1000)
                    homeOk && AdbExecutor.launchSelf()
                }.getOrDefault(false)
            }
            if (adbReturned) return@launch

            // adb 不可用时走旧 Intent 逻辑兜底
            if (backToHome) {
                startActivity(Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                })
                delay(1000)
            }
            navigatePageTo<MainActivity>()
        }
    }

    /**
     * 兜底检查：覆盖 Alarm 未触发的场景
     * */
    private fun checkMissedReset() {
        // 今日已手动停止（本地 / 远程），不再自动拉起
        if (TaskScheduler.isManuallyStopped()) {
            return
        }

        val lastResetDate = AppConfig.loadString(Constant.LAST_RESET_DATE_KEY, "")
        val today = Key.todayDateKey()

        // 今天已重置，跳过（防止重复执行）
        if (lastResetDate == today) {
            return
        }

        // 今天还未重置，执行重置（覆盖 Alarm 未触发的场景）
        LogFileManager.writeLog("检测到今日尚未重置，执行重置操作")
        if (AppConfig.loadBoolean(Constant.TASK_AUTO_RECYCLE_KEY, true)) {
            TaskScheduler.startTask()
        }
    }

    /**
     * 启动悬浮窗服务（无悬浮窗权限时直接跳过）
     * */
    private fun startFloatingWindowService() {
        if (!Settings.canDrawOverlays(this)) return
        Intent(this, FloatingWindowService::class.java).apply {
            startService(this)
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = AdbExecutor.isAvailable()
            LogFileManager.writeLog(
                if (ok) "连接成功，adb 远程调试已开启"
                else "连接失败，adb 远程调试未开启或端口不正确"
            )
        }
    }

    /**
     * 任务执行中禁止增删改时的统一提示
     * */
    private fun showTaskRunningToast(action: String) {
        "任务进行中，无法$action".show(this@MainActivity)
    }
}
