package com.pengxh.daily.app.utils

import android.content.ComponentName
import androidx.annotation.WorkerThread
import com.pengxh.daily.app.DailyTaskApplication
import com.pengxh.daily.app.extensions.createImageFileDir
import com.pengxh.daily.app.extensions.resolveLauncherComponent
import dadb.AdbException
import dadb.AdbKeyPair
import dadb.Dadb
import dadb.SyncResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * adb 执行器：每次操作短连接（create → use → close）。
 */
object AdbExecutor {

    private const val HOST = "127.0.0.1"
    private const val DEFAULT_PORT = 5555
    private const val OP_TIMEOUT_MS = 10_000L
    private const val PROBE_TTL_MS = 60_000L // 探活缓存

    @Volatile
    private var lastProbeAt = 0L

    @Volatile
    private var lastProbeOk = false

    private val lock = Any()
    private val privateKeyFile by lazy { File(DailyTaskApplication.get().filesDir, "adbkey") }
    private val publicKeyFile by lazy { File(DailyTaskApplication.get().filesDir, "adbkey.pub") }

    @WorkerThread
    fun ensureKeyPair() {
        synchronized(lock) {
            val bothExist = privateKeyFile.length() > 0 && publicKeyFile.length() > 0
            if (bothExist) {
                runCatching {
                    AdbKeyPair.read(privateKeyFile, publicKeyFile)
                }.getOrElse {
                    rebuild()
                }
            } else {
                rebuild()
            }
        }
    }

    private fun rebuild() {
        privateKeyFile.delete()
        publicKeyFile.delete()
        AdbKeyPair.generate(privateKeyFile, publicKeyFile)
    }

    private suspend fun <T> withAdb(
        cmd: String,
        timeoutMs: Long = OP_TIMEOUT_MS,
        block: (Dadb) -> T
    ): T? {
        ensureKeyPair()
        val startTime = System.currentTimeMillis()
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) {
                    val keyPair = AdbKeyPair.read(privateKeyFile, publicKeyFile)
                    Dadb.create(
                        HOST, AppConfig.loadInt(Constant.ADB_PORT_KEY, DEFAULT_PORT), keyPair
                    ).use { dadb ->
                        val ret = block(dadb)
                        // 任意成功的 ADB 交互都证明通道存活，刷新探活缓存，避免 availableCached() 在两次显式探活之间因 TTL 过期误报不可用
                        lastProbeOk = true
                        lastProbeAt = System.currentTimeMillis()
                        ret
                    }
                }
            }
            if (result == null) {
                LogFileManager.writeLog("adb 超时: $cmd（>${timeoutMs}ms）")
            } else {
                LogFileManager.writeLog("adb 完成: $cmd（耗时 ${System.currentTimeMillis() - startTime}ms）")
            }
            result
        } catch (e: AdbException) {
            // 传输层失败：立即标记不可用，让 reconcile/onNewIntent 第一时间感知
            lastProbeOk = false
            lastProbeAt = System.currentTimeMillis()
            LogFileManager.writeLog("adb 连接失败: $cmd - ${e.message}")
            null
        } catch (e: Exception) {
            LogFileManager.writeLog("adb 异常: $cmd - ${e.message}")
            null
        }
    }

    suspend fun isAvailable(): Boolean {
        val ok = withAdb("探活 echo ok") {
            it.shell("echo ok")
        }?.let {
            it.exitCode == 0 && it.output.trim() == "ok"
        } == true
        lastProbeOk = ok
        lastProbeAt = System.currentTimeMillis()
        LogFileManager.writeLog("adb 探活: ${if (ok) "可用" else "不可用"}")
        return ok
    }

    fun availableCached(): Boolean {
        return lastProbeOk && System.currentTimeMillis() - lastProbeAt < PROBE_TTL_MS
    }

    suspend fun openApp(componentName: ComponentName): Boolean {
        // ComponentName.toString() 返回 "ComponentInfo{pkg/cls}"，不能直接用于 am start，必须用 flattenToString()
        val flat = componentName.flattenToString()
        val cmd = "am start -W -n $flat"
        val resp = withAdb(cmd) {
            it.shell(cmd)
        } ?: run {
            LogFileManager.writeLog("adb 启动目标 app 失败（连接失败，走 Intent 兜底）")
            return false
        }
        val ok = resp.output.contains("Status: ok")
        if (ok) {
            LogFileManager.writeLog("adb 启动目标 app 成功: $flat")
        } else {
            // 连接正常但启动失败（包名/入口错误、系统拦截等），记录原始输出便于排查
            LogFileManager.writeLog("adb 启动目标 app 失败: ${resp.output.trim()}")
        }
        return ok
    }

    suspend fun forceStop(packageName: String): Boolean {
        val cmd = "am force-stop $packageName"
        val resp = withAdb(cmd) {
            it.shell(cmd)
        } ?: return false
        val ok = resp.exitCode == 0
        if (!ok) {
            LogFileManager.writeLog("adb force-stop 失败: ${resp.output.trim()}")
        }
        return ok
    }

    suspend fun backHome(): Boolean {
        val resp = withAdb("input keyevent 3（HOME）") {
            it.shell("input keyevent 3")
        } ?: return false
        return resp.exitCode == 0
    }

    suspend fun wakeUp(): Boolean {
        val resp = withAdb("input keyevent 224（亮屏）") {
            it.shell("input keyevent 224")
        } ?: return false
        return resp.exitCode == 0
    }

    suspend fun dismissKeyguard(): Boolean {
        val resp = withAdb("wm dismiss-keyguard（解锁，含 keyevent 82 兜底）") {
            val result = it.shell("wm dismiss-keyguard")
            if (result.exitCode != 0) {
                it.shell("input keyevent 82")
            } else {
                result
            }
        } ?: return false
        return resp.exitCode == 0
    }

    suspend fun screenOff(): Boolean {
        val resp = withAdb("input keyevent 223（息屏）") {
            it.shell("input keyevent 223")
        } ?: return false
        return resp.exitCode == 0
    }

    suspend fun captureScreen(): String? {
        val remote = "/data/local/tmp/daily_task_screencap.png"
        val fileName = "IMG_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(Date())}.png"
        val local = File(DailyTaskApplication.get().createImageFileDir(), fileName)
        val ok = withAdb("screencap -p $remote + pull") { dadb ->
            val cap = dadb.shell("screencap -p $remote")
            if (cap.exitCode != 0) {
                LogFileManager.writeLog("adb screencap 失败: ${cap.output}")
                return@withAdb false
            }
            when (val sync = dadb.pull(local, remote)) {
                is SyncResult.Success -> true
                is SyncResult.Failure -> {
                    LogFileManager.writeLog("adb pull 失败: ${sync.reason}")
                    false
                }
            }
        } ?: return null

        // 远端临时文件清理，失败不影响结果
        withAdb("rm -f $remote") {
            it.shell("rm -f $remote")
        }

        return if (ok && local.exists() && local.length() > 0) {
            LogFileManager.writeLog("adb 截屏成功: ${local.absolutePath}（${local.length() / 1024}KB）")
            local.absolutePath
        } else {
            LogFileManager.writeLog("adb 截屏失败: 本地文件不存在或为空")
            null
        }
    }

    /**
     * 拉起 DailyTask 自己
     * */
    suspend fun launchSelf(): Boolean {
        val context = DailyTaskApplication.get()
        val comp = context.resolveLauncherComponent(context.packageName) ?: return false
        val cmd = "am start -W -n ${comp.flattenToString()}"
        val resp = withAdb(cmd) {
            it.shell(cmd)
        } ?: return false
        val ok = resp.output.contains("Status: ok")
        if (ok) {
            LogFileManager.writeLog("adb 拉起 DailyTask 成功")
        } else {
            LogFileManager.writeLog("adb 拉起 DailyTask 失败: ${resp.output.trim()}")
        }
        return ok
    }
}