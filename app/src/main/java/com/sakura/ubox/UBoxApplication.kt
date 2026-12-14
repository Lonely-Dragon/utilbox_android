package com.sakura.ubox

import android.app.Application
import android.util.Log
import com.sakura.ubox.util.AccessibilityPermission

class UBoxApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // 无障碍服务/悬浮窗服务可能在 Activity 之前被系统拉起，设置必须在那之前就可用
        UBoxTaskState.init(this)
        // 进程被强杀（MIUI 上滑清理）后重启：不等 MainActivity 打开就静默恢复无障碍权限，
        // 服务由系统按设置自动重连，用户回到 App 时无需再手动开权限。
        if (AccessibilityPermission.tryRestoreSilently(this)) {
            Log.d("UBoxApplication", "无障碍权限已在 Application 启动时静默恢复")
        }
    }
}
