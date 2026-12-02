package com.sakura.gamebox

import android.app.Application
import com.sakura.gamebox.net.RemoteLog
import com.sakura.gamebox.net.ScriptConfigStore
import com.sakura.gamebox.team.TeamSettingsStore

class GameboxApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // 无障碍服务/悬浮窗服务可能在 Activity 之前被系统拉起，设置必须在那之前就可用
        GameboxTaskState.init(this)
        // 进程重启后规则/激活码从 SharedPreferences 恢复，此时也要立刻恢复远程日志通道，
        // 否则脚本在后台跑起来后上报全部静默丢弃。
        ScriptConfigStore.init(this)
        // 队伍设置同样要早于脚本循环可用（脚本每轮都会读，规则占位符解析也依赖它）。
        TeamSettingsStore.init(this)
        RemoteLog.setActivationCode(ScriptConfigStore.activationCode)
    }
}
