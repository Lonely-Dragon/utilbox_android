package com.sakura.gamebox

import android.app.Application
import com.sakura.gamebox.net.RemoteLog
import com.sakura.gamebox.net.ScriptConfigStore

class GameboxApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // 无障碍服务/悬浮窗服务可能在 Activity 之前被系统拉起，设置必须在那之前就可用
        GameboxTaskState.init(this)
        // 进程重启后规则/激活码从 SharedPreferences 恢复，此时也要立刻恢复远程日志通道，
        // 否则脚本在后台跑起来后上报全部静默丢弃。
        ScriptConfigStore.init(this)
        RemoteLog.setActivationCode(ScriptConfigStore.activationCode)
    }
}
