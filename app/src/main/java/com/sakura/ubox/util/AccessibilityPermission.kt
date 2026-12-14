package com.sakura.ubox.util

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.sakura.ubox.service.UBoxAccessibilityService

object AccessibilityPermission {

    private const val TAG = "AccessibilityPermission"
    private const val PREFS_NAME = "ubox_a11y_state"
    private const val KEY_ONCE_ENABLED = "once_enabled"

    fun isEnabled(context: Context): Boolean {
        val component = ComponentName(context, UBoxAccessibilityService::class.java)
        val expectedLong = component.flattenToString()
        // MIUI/HyperOS 的系统设置界面写入的是短格式（flattenToShortString），只比长格式会误判为未授权。
        val expectedShort = component.flattenToShortString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { entry ->
            val value = entry.trim()
            value.equals(expectedLong, ignoreCase = true) || value.equals(expectedShort, ignoreCase = true)
        }
    }

    /**
     * 权限真正到手的瞬间落盘「曾启用」（服务 onServiceConnected / 检测到已启用时调用）。
     * 只靠 MainActivity.onCreate 采样会漏掉「进程活着时授予、之后被系统摘除」的场景。
     */
    fun markEnabled(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ONCE_ENABLED, false)) {
            prefs.edit().putBoolean(KEY_ONCE_ENABLED, true).apply()
        }
    }

    /** 当前启用，或历史上曾启用过——静默恢复的门槛。 */
    fun hasBeenEnabled(context: Context): Boolean {
        if (isEnabled(context)) return true
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ONCE_ENABLED, false)
    }

    /**
     * 曾授予但当前丢失时静默写回系统设置（需 WRITE_SECURE_SETTINGS，通常调试机已 adb 授予）。
     * 未曾授予过则不做任何改动；成功会同步刷新 once_enabled。
     */
    fun tryRestoreSilently(context: Context): Boolean {
        if (isEnabled(context)) {
            markEnabled(context)
            return true
        }
        if (!hasBeenEnabled(context)) return false
        val restored = trySilentRestore(context)
        if (restored) markEnabled(context)
        return restored
    }

    fun ensureEnabledOnStart(context: Context, onLostAfterGrant: () -> Unit) {
        if (tryRestoreSilently(context)) {
            Log.d(TAG, "无障碍权限已启用（或已静默恢复）")
            return
        }
        if (hasBeenEnabled(context)) {
            Log.d(TAG, "无障碍权限曾开启但当前已丢失，通知 UI 引导")
            onLostAfterGrant()
        }
    }

    /** 借助 adb 授予的 WRITE_SECURE_SETTINGS 直接写回无障碍开关；未授权时会抛异常。 */
    private fun trySilentRestore(context: Context): Boolean {
        return try {
            val component = ComponentName(context, UBoxAccessibilityService::class.java)
            val expected = component.flattenToString()
            val expectedShort = component.flattenToShortString()
            val current = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val components = current.split(':').filter { it.isNotBlank() }.toMutableList()
            val alreadyListed = components.any {
                it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true)
            }
            if (!alreadyListed) {
                components.add(expected)
            }
            Settings.Secure.putString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                components.joinToString(":")
            )
            Settings.Secure.putInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            isEnabled(context)
        } catch (t: Throwable) {
            Log.d(TAG, "静默恢复失败（缺少 WRITE_SECURE_SETTINGS 或 ROM 限制）：${t.message}")
            false
        }
    }

    /**
     * 优先一步直达「UBox 无障碍服务」详情页（开关所在页）；
     * 失败再退到「已下载的应用」列表 / 服务详情 / 无障碍主页 / 应用详情，
     * 全部失败才 Toast 提示，绝不把异常抛给调用方。
     */
    fun openSettings(context: Context) {
        val serviceComponent = ComponentName(context, UBoxAccessibilityService::class.java)
        val componentString = serviceComponent.flattenToString()

        // 候选 1：一步直达 UBox 无障碍服务的详情页（就是那个开关页面）。
        // 真机（MIUI/HyperOS）已验证：SubSettings + show_fragment 指定
        // AccessibilityDetailsSettingsFragment，并把组件名作为顶层 String extra 传入，
        // 可直接落到「使用 UBox 无障碍服务」开关页，无需用户再点列表。
        // 注意：EXTRA_COMPONENT_NAME 必须是 String —— 传 ComponentName 对象会让
        // 设置页 getStringExtra 时抛 ClassCastException 而崩溃（历史 bug）。
        val serviceDetails = Intent().apply {
            component = ComponentName(
                "com.android.settings",
                "com.android.settings.SubSettings"
            )
            putExtra(
                ":settings:show_fragment",
                "com.android.settings.accessibility.AccessibilityDetailsSettingsFragment"
            )
            putExtra(Intent.EXTRA_COMPONENT_NAME, componentString)
            putExtra(":settings:show_fragment_title", "UBox 无障碍服务")
        }
        // 候选 2：直达「已下载的应用」列表（AOSP 标准 Fragment，MIUI 沿用，真机已验证）
        val downloadedList = Intent().apply {
            component = ComponentName(
                "com.android.settings",
                "com.android.settings.SubSettings"
            )
            putExtra(
                ":settings:show_fragment",
                "com.android.settings.accessibility.AccessibilitySettings\$DownloadedServicesFragment"
            )
            putExtra(":android:show_fragment_title", "已下载的应用")
        }
        // 候选 3：标准详情页 Action（部分 ROM 可用）
        val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS").apply {
            putExtra(Intent.EXTRA_COMPONENT_NAME, componentString)
        }
        // 候选 4：无障碍设置主页
        val main = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        // 候选 5：应用详情页兜底
        val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

        for (intent in listOf(serviceDetails, downloadedList, details, main, appDetails)) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                if (intent.resolveActivity(context.packageManager) == null) continue
                context.startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                // 该机型没有对应页面，尝试下一个候选
            } catch (_: Exception) {
                // 部分 ROM 会抛 SecurityException / BadParcelException 等，继续兜底
            }
        }

        Toast.makeText(
            context,
            "无法直接打开无障碍设置，请到系统设置中手动开启「UBox 无障碍服务」",
            Toast.LENGTH_LONG
        ).show()
    }
}
