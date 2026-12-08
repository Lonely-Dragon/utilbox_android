package com.sakura.gamebox

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.sakura.gamebox.net.ScriptBrief
import com.sakura.gamebox.net.ScriptConfigApi
import com.sakura.gamebox.net.ScriptConfigStore
import com.sakura.gamebox.net.ScriptIcons
import com.sakura.gamebox.net.ScriptRuleParser
import com.sakura.gamebox.ocr.IconTemplateStore
import com.sakura.gamebox.ocr.OcrState
import com.sakura.gamebox.ocr.ScreenCaptureService
import kotlinx.coroutines.launch

/**
 * 悬浮窗「切换」按钮弹出的脚本列表对话框。
 *
 * 以透明 Activity 承载 AlertDialog，直接显示在游戏上层：列出当前激活码可用的脚本，
 * 点选后按与设置页相同的逻辑切换（停旧脚本 → 清空规则 → 拉取新配置并绑定）。
 */
class ScriptSwitchActivity : ComponentActivity() {

    private var listDialog: AlertDialog? = null
    private var progressDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 悬浮窗服务可能先于 MainActivity 拉起，这里确保 Store 已初始化。
        ScriptConfigStore.init(this)
        OcrState.init(this)
        IconTemplateStore.init(this)

        val code = ScriptConfigStore.activationCode.trim()
        if (code.isEmpty()) {
            showMessage("请先输入激活码", openSettings = true)
            return
        }
        loadScripts(code)
    }

    /** 拉取脚本列表；失败时退回本地已缓存的列表，保证无网络也能切换。 */
    private fun loadScripts(code: String) {
        showProgress("正在获取脚本列表...")
        lifecycleScope.launch {
            val result = runCatching { ScriptConfigApi.listScripts(code, "天下归心") }
            progressDialog?.dismiss()
            result
                .onSuccess { list ->
                    ScriptConfigStore.scripts = list
                    val currentId = ScriptConfigStore.selectedScriptId
                    showScriptList(list, code, list.indexOfFirst { it.id == currentId })
                }
                .onFailure { error ->
                    val cached = ScriptConfigStore.scripts
                    if (cached.isEmpty()) {
                        showMessage("获取脚本列表失败：${error.message}")
                    } else {
                        showScriptList(
                            cached,
                            code,
                            cached.indexOfFirst { it.id == ScriptConfigStore.selectedScriptId },
                            note = "网络异常，显示已缓存列表"
                        )
                    }
                }
        }
    }

    private fun showScriptList(
        scripts: List<ScriptBrief>,
        code: String,
        checkedItem: Int,
        note: String? = null
    ) {
        if (scripts.isEmpty()) {
            showMessage("暂无可用脚本")
            return
        }
        val names = scripts.map { it.name }.toTypedArray()
        listDialog = AlertDialog.Builder(this)
            .setTitle(if (note.isNullOrBlank()) "切换脚本" else "切换脚本（$note）")
            .setSingleChoiceItems(names, checkedItem.coerceAtLeast(0)) { dialog, which ->
                dialog.dismiss()
                bindScript(scripts[which], code)
            }
            .setNegativeButton("取消", null)
            .setOnCancelListener { finish() }
            .show()
    }

    /** 与设置页「选中即切换」一致：停旧脚本、清规则、拉新配置并绑定。 */
    private fun bindScript(script: ScriptBrief, code: String) {
        showProgress("正在切换为「${script.name}」...")
        lifecycleScope.launch {
            val result = runCatching {
                if (ScreenCaptureService.isScriptRunning) {
                    ScreenCaptureService.stopScript(this@ScriptSwitchActivity)
                }
                OcrState.setRules(emptyList())
                ScriptConfigStore.scriptApplied = false
                ScriptConfigStore.appliedScriptName = ""
                ScriptConfigStore.appliedOcrRegion = null

                val config = ScriptConfigApi.getConfig(script.id, code)
                // 拉脚本配置的同时把脚本涉及的图标一起拉下来（下载 + 加载成模板），
                // 否则第一个图标规则执行时才去下载，首轮必然跳过。
                val iconIndex = ScriptIcons.index(config)
                val rules = ScriptRuleParser.parse(config.rules, iconIndex)
                val iconReport = ScriptIcons.loadFor(config, rules)
                OcrState.setRules(rules)
                ScriptConfigStore.scriptApplied = true
                ScriptConfigStore.appliedScriptName = config.name
                ScriptConfigStore.appliedOcrRegion = config.ocrRegion
                ScriptConfigStore.selectedScriptId = script.id
                ScriptConfigStore.pollIntervalMs = config.pollInterval.toLong() * 1000L
                ScriptConfigStore.loopDelayMs = config.loopDelay.toLong()
                rules.size to iconReport
            }
            progressDialog?.dismiss()
            result
                .onSuccess { (count, iconReport) ->
                    Toast.makeText(
                        this@ScriptSwitchActivity,
                        "已切换为「${script.name}」：$count 条规则，${iconReport.describe()}",
                        Toast.LENGTH_SHORT
                    ).show()
                    finish()
                }
                .onFailure { error ->
                    Toast.makeText(
                        this@ScriptSwitchActivity,
                        "切换失败：${error.message}",
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
        }
    }

    private fun showProgress(message: String) {
        progressDialog?.dismiss()
        progressDialog = AlertDialog.Builder(this)
            .setMessage(message)
            .setCancelable(false)
            .show()
    }

    private fun showMessage(message: String, openSettings: Boolean = false) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton("知道了") { _, _ ->
                if (openSettings) {
                    val intent = Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(MainActivity.EXTRA_TARGET_PAGE, MainActivity.TARGET_PAGE_SETTINGS)
                    }
                    startActivity(intent)
                }
                finish()
            }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onDestroy() {
        listDialog?.dismiss()
        progressDialog?.dismiss()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finish()
    }
}
