package com.pengxh.daily.app.extensions

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.pengxh.daily.app.model.TargetAppInfo
import com.pengxh.daily.app.utils.AdbExecutor
import com.pengxh.daily.app.utils.Constant
import com.pengxh.daily.app.utils.LogFileManager
import java.io.File
import java.io.IOException

inline fun <reified T> Context.navigatePageTo() {
    startActivity(Intent(this, T::class.java))
}

/**
 * 检测通知监听服务是否被授权
 * */
fun Context.notificationEnable(): Boolean {
    val packages = NotificationManagerCompat.getEnabledListenerPackages(this)
    return packages.contains(packageName)
}

/**
 * 获取本地Asserts文件内容
 */
fun Context.readAssetsFile(fileName: String?): String {
    if (fileName.isNullOrBlank()) return ""
    return try {
        assets.open(fileName).use { inputStream ->
            inputStream.bufferedReader().use { bufferedReader ->
                bufferedReader.useLines { lines -> lines.joinToString(separator = "") }
            }
        }
    } catch (e: IOException) {
        e.printStackTrace()
        ""
    }
}

fun Context.createImageFileDir(): File {
    val imageDir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "")
    if (!imageDir.exists()) {
        imageDir.mkdir()
    }
    return imageDir
}

/**
 * 枚举可启动的第三方应用
 */
fun Context.loadLaunchableThirdPartyApps(): List<TargetAppInfo> {
    val pm = packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolve = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
    } else {
        pm.queryIntentActivities(intent, 0)
    }
    // 过滤系统应用，只留第三方
    return resolve.asSequence()
        .filter { it.activityInfo.packageName != packageName }
        .filter { it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
        .map {
            TargetAppInfo(
                packageName = it.activityInfo.packageName,
                label = it.loadLabel(pm).toString(),
                icon = it.loadIcon(pm)
            )
        }
        .distinctBy { it.packageName }
        .sortedBy { it.label }
        .toList()
}

/**
 * 获取应用名，未安装或解析失败时回退为包名
 */
fun Context.appLabel(packageName: String): String = try {
    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
    } else {
        packageManager.getApplicationInfo(packageName, 0)
    }
    info.loadLabel(packageManager).toString()
} catch (_: Exception) {
    packageName
}

/**
 * 解析指定包名的 launcher 入口组件，未安装或解析失败返回 null
 */
fun Context.resolveLauncherComponent(packageName: String): ComponentName? {
    val intent = Intent(Intent.ACTION_MAIN).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
        setPackage(packageName)
    }
    val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
    } else {
        packageManager.queryIntentActivities(intent, 0)
    }
    return activities.firstOrNull()?.let {
        ComponentName(it.activityInfo.packageName, it.activityInfo.name)
    }
}

/**
 * 判断指定包名的应用是否存在
 */
fun Context.isApplicationExist(packageName: String): Boolean {
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            packageManager.getPackageInfo(packageName, 0)
        }
        true
    } catch (e: PackageManager.NameNotFoundException) {
        e.printStackTrace()
        false
    }
}

/**
 * 打开指定包名的 apk：优先通过 ADB 启动，失败降级 Intent
 *
 * @return 是否成功启动目标 App
 */
suspend fun Context.openApplication(): Boolean {
    val targetApp = Constant.getTargetApp()
    Log.d("Ex-Context", "openApplication: $targetApp")
    if (!isApplicationExist(targetApp)) {
        "未安装指定的目标软件，无法执行任务".show(this)
        return false
    }

    val component = resolveLauncherComponent(targetApp)
        ?: run {
            "未找到目标应用的启动入口，包名：$targetApp".show(this)
            return false
        }

    // ADB 优先启动
    if (AdbExecutor.openApp(component)) {
        LogFileManager.writeLog("通过 ADB 启动目标软件成功")
        return true
    }

    // Intent 兜底：必须带显式组件，隐式解析在部分设备/目标应用上会失败
    val intent = Intent(Intent.ACTION_MAIN, null).apply {
        addCategory(Intent.CATEGORY_LAUNCHER)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        setPackage(targetApp)
        this.component = component
    }
    return try {
        startActivity(intent)
        LogFileManager.writeLog("通过 Intent 启动目标软件成功")
        true
    } catch (e: ActivityNotFoundException) {
        "无法启动指定的目标软件".show(this)
        false
    } catch (e: SecurityException) {
        "启动指定的目标软件失败".show(this)
        false
    }
}
