package com.sakura.gamebox

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.sakura.gamebox.net.RemoteLog
import com.sakura.gamebox.net.ScriptConfigApi
import com.sakura.gamebox.net.ScriptBrief
import com.sakura.gamebox.net.ScriptConfigStore
import com.sakura.gamebox.net.ScriptIcons
import com.sakura.gamebox.net.ScriptRuleParser
import com.sakura.gamebox.ocr.IconTemplateStore
import com.sakura.gamebox.ocr.OcrState
import com.sakura.gamebox.ocr.ScreenCaptureService
import com.sakura.gamebox.service.FloatingWindowService
import com.sakura.gamebox.team.TeamSettingsStore
import com.sakura.gamebox.util.AccessibilityPermission
import com.sakura.gamebox.ui.theme.GameboxTheme

class MainActivity : ComponentActivity() {

    private var overlayGranted = mutableStateOf(false)
    private var accessibilityGranted = mutableStateOf(false)
    private var floatingRunning = mutableStateOf(false)
    private var targetPage = mutableStateOf(AppPage.Permission)
    private var showAccessibilityDialog = mutableStateOf(false)
    /** 悬浮窗「切换」按钮请求刷新脚本列表的触发器。 */
    private var switchScriptRequest = mutableStateOf(0)
    // 本次授权是否为「立刻截一帧」；App 启动时的常驻授权为 false。
    private var captureNowRequested = false
    // 本次进程内是否已发起过常驻授权，避免 onResume 重复弹窗。
    private var residentCaptureRequested = false

    private val capturePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Log.d("MainActivity", "capture result: code=${result.resultCode}, data=${result.data}")
        if (result.resultCode == RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, result.data)
                putExtra(ScreenCaptureService.EXTRA_CAPTURE_NOW, captureNowRequested)
            }
            startForegroundService(intent)
            Toast.makeText(this, "OCR 截屏权限已就绪，点击 OCR 即可识别", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "未授予截屏权限", Toast.LENGTH_SHORT).show()
        }
        captureNowRequested = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        OcrState.init(this)
        ScriptConfigStore.init(this)
        IconTemplateStore.init(this)
        TeamSettingsStore.init(this)
        targetPage.value = pageFromIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_SWITCH_SCRIPT, false) == true) {
            switchScriptRequest.value = 1
        }
        enableEdgeToEdge()
        setContent {
            GameboxTheme {
                ControlPanel(
                    targetPage = targetPage.value,
                    overlayGranted = overlayGranted.value,
                    accessibilityGranted = accessibilityGranted.value,
                    floatingRunning = floatingRunning.value,
                    switchScriptRequest = switchScriptRequest.value,
                    showAccessibilityDialog = showAccessibilityDialog.value,
                    onDismissAccessibilityDialog = { showAccessibilityDialog.value = false },
                    onConfirmAccessibilityDialog = {
                        showAccessibilityDialog.value = false
                        requestAccessibilityPermission()
                    },
                    onRequestOverlay = ::requestOverlayPermission,
                    onRequestAccessibility = ::requestAccessibilityPermission
                )
            }
        }
        // 冷启动时若无障碍权限曾开过却丢失（如强行停止 App），主动弹窗引导恢复；
        // debug 包会先尝试静默恢复，失败才走这里。
        AccessibilityPermission.ensureEnabledOnStart(this) {
            showAccessibilityDialog.value = true
        }
        refreshState()
        startFloatingServiceIfReady()
        guideFirstLaunch()
    }

    override fun onResume() {
        super.onResume()
        val wasGranted = accessibilityGranted.value
        refreshState()
        // 从设置页返回时发现无障碍权限被关闭，立即弹窗提示
        if (wasGranted && !accessibilityGranted.value) {
            showAccessibilityDialog.value = true
        }
        startFloatingServiceIfReady()
        // App 打开后请求一次录屏授权并常驻：令牌在进程存活期内复用，
        // 之后点「开始」跑脚本不再弹窗；只有转屏/改分辨率时用 VirtualDisplay.resize() 就地适配。
        requestResidentCaptureIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        targetPage.value = pageFromIntent(intent)
        if (intent.getBooleanExtra(EXTRA_SWITCH_SCRIPT, false)) {
            switchScriptRequest.value += 1
        }
    }

    private fun refreshState() {
        overlayGranted.value = Settings.canDrawOverlays(this)
        accessibilityGranted.value = AccessibilityPermission.isEnabled(this)
        floatingRunning.value = FloatingWindowService.isRunning
    }

    /** App 打开时请求一次录屏授权并让服务常驻；本次进程内只弹一次，之后点 OCR/开始直接复用。 */
    private fun requestResidentCaptureIfNeeded() {
        if (residentCaptureRequested || ScreenCaptureService.isRunning) return
        residentCaptureRequested = true
        captureNowRequested = false
        Log.d("MainActivity", "requestResidentCaptureIfNeeded: launching one-time authorization")
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermissionLauncher.launch(pm.createScreenCaptureIntent())
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
        Toast.makeText(this, "请开启「允许显示在其他应用上层」", Toast.LENGTH_LONG).show()
    }

    private fun requestAccessibilityPermission() {
        AccessibilityPermission.openSettings(this)
        Toast.makeText(this, "请找到「Gamebox 无障碍服务」并开启", Toast.LENGTH_LONG).show()
    }

    private fun guideFirstLaunch() {
        if (overlayGranted.value && accessibilityGranted.value) return
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(PREFS_GUIDED_ONCE, false)) return
        prefs.edit().putBoolean(PREFS_GUIDED_ONCE, true).apply()
        if (!overlayGranted.value) {
            requestOverlayPermission()
        } else {
            requestAccessibilityPermission()
        }
    }

    private fun startFloatingServiceIfReady() {
        if (!overlayGranted.value || FloatingWindowService.isRunning) return
        startFloatingService()
    }

    private fun startFloatingService() {
        startForegroundService(Intent(this, FloatingWindowService::class.java))
        floatingRunning.value = true
    }

    private fun pageFromIntent(intent: Intent?): AppPage {
        return if (intent?.getStringExtra(EXTRA_TARGET_PAGE) == TARGET_PAGE_SETTINGS) {
            AppPage.Settings
        } else {
            AppPage.Permission
        }
    }

    companion object {
        const val EXTRA_TARGET_PAGE = "target_page"
        const val TARGET_PAGE_SETTINGS = "settings"
        const val EXTRA_SWITCH_SCRIPT = "switch_script"
        private const val PREFS_NAME = "gamebox_first_launch"
        private const val PREFS_GUIDED_ONCE = "guided_once"
    }
}

@Composable
private fun ControlPanel(
    targetPage: AppPage,
    overlayGranted: Boolean,
    accessibilityGranted: Boolean,
    floatingRunning: Boolean,
    switchScriptRequest: Int,
    showAccessibilityDialog: Boolean,
    onDismissAccessibilityDialog: () -> Unit,
    onConfirmAccessibilityDialog: () -> Unit,
    onRequestOverlay: () -> Unit,
    onRequestAccessibility: () -> Unit
) {
    var selectedPage by rememberSaveable { mutableStateOf(targetPage) }

    LaunchedEffect(targetPage) {
        selectedPage = targetPage
    }

    if (showAccessibilityDialog) {
        AlertDialog(
            onDismissRequest = onDismissAccessibilityDialog,
            title = { Text("需要无障碍权限") },
            text = { Text("请前往系统设置开启「Gamebox 无障碍服务」后返回。") },
            confirmButton = { TextButton(onClick = onConfirmAccessibilityDialog) { Text("去开启") } },
            dismissButton = { TextButton(onClick = onDismissAccessibilityDialog) { Text("取消") } }
        )
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar {
                AppPage.entries.forEach { page ->
                    NavigationBarItem(
                        selected = selectedPage == page,
                        onClick = { selectedPage = page },
                        icon = { Text(page.title) },
                        label = { }
                    )
                }
            }
        }
    ) { innerPadding ->
        when (selectedPage) {
            AppPage.Permission -> PermissionPage(
                modifier = Modifier.padding(innerPadding),
                overlayGranted = overlayGranted,
                accessibilityGranted = accessibilityGranted,
                floatingRunning = floatingRunning,
                onRequestOverlay = onRequestOverlay,
                onRequestAccessibility = onRequestAccessibility
            )

            AppPage.Settings -> SettingsPage(
                modifier = Modifier.padding(innerPadding),
                switchRequest = switchScriptRequest
            )

            AppPage.Team -> TeamPage(modifier = Modifier.padding(innerPadding))
        }
    }
}

enum class AppPage(val title: String) {
    Permission("权限"),
    Settings("设置"),
    Team("队伍")
}

@Composable
private fun PermissionPage(
    modifier: Modifier = Modifier,
    overlayGranted: Boolean,
    accessibilityGranted: Boolean,
    floatingRunning: Boolean,
    onRequestOverlay: () -> Unit,
    onRequestAccessibility: () -> Unit
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("权限", style = MaterialTheme.typography.headlineMedium)

        PermissionCard(
            title = "悬浮窗权限",
            granted = overlayGranted,
            buttonText = if (overlayGranted) "已授权" else "去授权",
            onClick = onRequestOverlay,
            enabled = !overlayGranted
        )

        PermissionCard(
            title = "无障碍权限",
            granted = accessibilityGranted,
            buttonText = if (accessibilityGranted) "已开启" else "去开启",
            onClick = onRequestAccessibility,
            enabled = !accessibilityGranted
        )

        Text(
            text = if (floatingRunning) "悬浮窗已运行" else "授权后会自动启动悬浮窗",
            style = MaterialTheme.typography.bodyMedium,
            color = if (floatingRunning)
                MaterialTheme.colorScheme.primary
            else
                MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (!floatingRunning) {
            Text(
                text = "授权后会自动启动悬浮窗",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsPage(
    modifier: Modifier = Modifier,
    switchRequest: Int = 0
) {
    var scripts by remember { mutableStateOf<List<ScriptBrief>>(ScriptConfigStore.scripts) }
    var expanded by remember { mutableStateOf(false) }
    var selected by remember {
        val savedId = ScriptConfigStore.selectedScriptId
        mutableStateOf(ScriptConfigStore.scripts.firstOrNull { it.id == savedId })
    }
    var fetchResult by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var binding by remember { mutableStateOf(false) }
    var appliedName by remember { mutableStateOf(ScriptConfigStore.appliedScriptName) }
    var activationCode by remember { mutableStateOf(ScriptConfigStore.activationCode) }
    var tokenResult by remember { mutableStateOf("") }
    var tokenLoading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    fun refreshScripts() {
        if (loading || binding) return
        val code = activationCode.trim()
        if (code.isEmpty()) {
            fetchResult = "请先输入激活码"
            return
        }
        loading = true
        fetchResult = "获取脚本列表中..."
        scope.launch {
            runCatching { ScriptConfigApi.listScripts(code, "天下归心") }
                .onSuccess { list ->
                    scripts = list
                    ScriptConfigStore.scripts = list
                    val currentId = ScriptConfigStore.selectedScriptId
                    selected = list.firstOrNull { it.id == currentId }
                    ScriptConfigStore.selectedScriptId = selected?.id.orEmpty()
                    fetchResult = if (list.isEmpty()) {
                        "暂无可用脚本"
                    } else {
                        "已获取 ${list.size} 个脚本，请选择要使用的脚本"
                    }
                }
                .onFailure { fetchResult = "获取失败：${it.message}" }
            loading = false
        }
    }

    /** 选中即切换：先清空旧脚本，再获取并绑定新脚本。 */
    fun bindScript(script: ScriptBrief) {
        if (binding) return
        val code = activationCode.trim()
        if (code.isEmpty()) {
            fetchResult = "请先输入激活码"
            return
        }
        binding = true
        if (ScreenCaptureService.isScriptRunning) {
            ScreenCaptureService.stopScript(context)
        }
        OcrState.setRules(emptyList())
        ScriptConfigStore.scriptApplied = false
        ScriptConfigStore.appliedScriptName = ""
        appliedName = ""
        fetchResult = "正在获取「${script.name}」..."
        scope.launch {
            runCatching {
                val config = ScriptConfigApi.getConfig(script.id, code)
                // 拉脚本时把涉及的图标一起拉下来：先按 icons / image_names 建名称索引，
                // 再解析规则（图标规则要按名称找到对应引用），最后一次性下载 + 加载成模板。
                val iconIndex = ScriptIcons.index(config)
                val rules = ScriptRuleParser.parse(config.rules, iconIndex)
                val iconReport = ScriptIcons.loadFor(config, rules)
                Triple(config, rules, iconReport)
            }
                .onSuccess { (config, rules, iconReport) ->
                    OcrState.setRules(rules)
                    ScriptConfigStore.scriptApplied = true
                    ScriptConfigStore.appliedScriptName = config.name
                    ScriptConfigStore.pollIntervalMs = config.pollInterval.toLong() * 1000L
                    ScriptConfigStore.loopDelayMs = config.loopDelay.toLong()
                    appliedName = config.name
                    fetchResult = "已切换为「${config.name}」：${rules.size} 条规则，" +
                        iconReport.describe()
                    // 远程日志通道需要激活码才能上报，绑定成功即生效。
                    RemoteLog.setActivationCode(code)
                    RemoteLog.log(
                        RemoteLog.ACTION_BIND,
                        "绑定脚本「${config.name}」：${rules.size} 条规则，" +
                            "${iconReport.describe()}，轮间隔 ${config.loopDelay}ms"
                    )
                }
                .onFailure {
                    fetchResult = "切换失败：${it.message}"
                    RemoteLog.setActivationCode(code)
                    RemoteLog.log(RemoteLog.ACTION_ERROR, "绑定脚本「${script.name}」失败：${it.message}")
                }
            binding = false
        }
    }

    LaunchedEffect(switchRequest) {
        if (switchRequest > 0) {
            if (activationCode.isNotBlank()) refreshScripts()
            else fetchResult = "请先输入激活码"
        } else {
            fetchResult = "请输入激活码后点击「刷新列表」"
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("设置", style = MaterialTheme.typography.headlineMedium)

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("当前游戏", style = MaterialTheme.typography.titleMedium)
                Text(
                    "天下归心",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("激活码", style = MaterialTheme.typography.titleMedium)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = activationCode,
                        onValueChange = {
                            activationCode = it
                            ScriptConfigStore.activationCode = it
                        },
                        singleLine = true,
                        label = { Text("激活码") },
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            val code = activationCode.trim()
                            if (code.isEmpty()) {
                                tokenResult = "请输入激活码"
                                return@Button
                            }
                            tokenLoading = true
                            tokenResult = "查询中..."
                            scope.launch {
                                runCatching { ScriptConfigApi.getTokenRemaining(code) }
                                    .onSuccess { token ->
                                        tokenResult = if (token.expired) {
                                            "已过期（剩余 ${token.remaining}）"
                                        } else {
                                            "剩余时间：${token.remaining}"
                                        }
                                    }
                                    .onFailure { tokenResult = "查询失败：${it.message}" }
                                tokenLoading = false
                            }
                        },
                        enabled = !tokenLoading
                    ) {
                        Text(if (tokenLoading) "查询中" else "验证")
                    }
                }

                if (tokenResult.isNotBlank()) {
                    Text(
                        tokenResult,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("脚本", style = MaterialTheme.typography.titleMedium)

                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = it }
                ) {
                    OutlinedTextField(
                        value = selected?.name ?: "未选择脚本",
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        label = { Text("脚本") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor()
                    )
                    ExposedDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false }
                    ) {
                        scripts.forEach { script ->
                            DropdownMenuItem(
                                text = { Text(script.name) },
                                onClick = {
                                    selected = script
                                    ScriptConfigStore.selectedScriptId = script.id
                                    expanded = false
                                    bindScript(script)
                                }
                            )
                        }
                    }
                }

                Button(
                    onClick = { refreshScripts() },
                    enabled = activationCode.isNotBlank() && !loading && !binding,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (loading) "获取中..." else "刷新列表")
                }

                Text(
                    text = "当前已选择的脚本：${appliedName.ifBlank { "未选择" }}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (appliedName.isBlank())
                        MaterialTheme.colorScheme.onSurfaceVariant
                    else
                        MaterialTheme.colorScheme.primary
                )

                if (fetchResult.isNotBlank()) {
                    Text(
                        fetchResult,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
/**
 * 「队伍」页：每支队伍一行 —— 队伍名 + 叛军等级输入框 + 参与勾选框。
 *
 * - 「叛军等级」填 0 或留空 = 该队不参与，输入框下方即时显示当前状态；
 * - 勾选框决定该队是否参与脚本，取消勾选的队伍整轮都会被跳过。
 *
 * 所有改动即时写盘（[TeamSettingsStore]），脚本每轮读的是最新值；
 * 规则里的 {teams} / {levelN} 等占位符在解析时按这里的值替换。
 */
@Composable
private fun TeamPage(modifier: Modifier = Modifier) {
    val saved = remember { TeamSettingsStore.settings() }
    // 输入框用字符串保存，允许中途清空（空串按 0 处理），避免输入 9 时被强制回填成 0。
    var levels by remember {
        mutableStateOf(saved.map { if (it.targetLevel > 0) it.targetLevel.toString() else "" })
    }
    var checked by remember { mutableStateOf(saved.map { it.participating }) }

    fun levelOf(index: Int): Int = levels[index].toIntOrNull() ?: 0

    val activeTeams = (1..TeamSettingsStore.TEAM_COUNT).filter { checked[it - 1] && levelOf(it - 1) > 0 }
    val summary = if (activeTeams.isEmpty()) {
        "当前没有队伍参与脚本（请勾选队伍并填写非 0 等级）"
    } else {
        "当前参与脚本：" + activeTeams.joinToString("，") { "队伍$it（${levelOf(it - 1)}级）" }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("队伍", style = MaterialTheme.typography.headlineMedium)

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("队伍与目标等级", style = MaterialTheme.typography.titleMedium)
                Text(
                    "填「叛军等级」并勾选参与脚本的队伍；等级 0 或未勾选 = 该队不参与。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                for (index in 1..TeamSettingsStore.TEAM_COUNT) {
                    val level = levelOf(index - 1)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        // 队伍名与勾选框都用 44dp 高的盒子居中，和输入框同高对齐。
                        Box(
                            modifier = Modifier
                                .width(48.dp)
                                .height(44.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            Text("队伍$index", style = MaterialTheme.typography.bodyLarge)
                        }
                        // 输入框 + 下方状态提示；提示跟着等级走，不再挤在输入框右侧。
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            CompactLevelField(
                                value = levels[index - 1],
                                onValueChange = { input ->
                                    val digits = input.filter { it.isDigit() }.take(3)
                                    levels = levels.toMutableList().also { it[index - 1] = digits }
                                    TeamSettingsStore.setTargetLevel(index, digits.toIntOrNull() ?: 0)
                                },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = if (level > 0) "找 $level 级叛军残党" else "不参与",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (level > 0)
                                    MaterialTheme.colorScheme.primary
                                else
                                    MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        // 点击整块区域都能切换，Checkbox 自身不重复处理点击，避免一次点击翻两次。
                        Box(
                            modifier = Modifier
                                .height(44.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    val value = !checked[index - 1]
                                    checked = checked.toMutableList().also { it[index - 1] = value }
                                    TeamSettingsStore.setParticipating(index, value)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Checkbox(
                                checked = checked[index - 1],
                                onCheckedChange = null
                            )
                        }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("脚本取值", style = MaterialTheme.typography.titleMedium)
                Text(
                    summary,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (activeTeams.isEmpty())
                        MaterialTheme.colorScheme.error
                    else
                        MaterialTheme.colorScheme.primary
                )
                Text(
                    "脚本规则可用占位符：{teams} 勾选队伍、{active_teams} 参与队伍、" +
                        "{levels} 目标等级、{level1}~{level6} 单队等级。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * 紧凑版数字输入框：固定 [height] 高（默认 44dp，比 Material 默认 56dp 矮），
 * 聚焦时描边变主题色，空值显示占位提示，用于队伍等级这类「一行多框」的密集布局。
 */
@Composable
private fun CompactLevelField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val borderColor = if (focused) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline
    }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .height(height)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp),
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        interactionSource = interactionSource,
        decorationBox = { innerTextField ->
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.CenterStart
            ) {
                if (value.isEmpty()) {
                    Text(
                        "叛军等级",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                innerTextField()
            }
        }
    )
}

@Composable
private fun PermissionCard(
    title: String,
    granted: Boolean,
    buttonText: String,
    onClick: () -> Unit,
    enabled: Boolean
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = if (granted) "已就绪" else "未授权",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (granted)
                        MaterialTheme.colorScheme.primary
                    else
                        MaterialTheme.colorScheme.error
                )
            }
            FilledTonalButton(onClick = onClick, enabled = enabled) {
                Text(buttonText)
            }
        }
    }
}

object GameboxTaskState {

    private val statusListeners = java.util.concurrent.CopyOnWriteArraySet<(String) -> Unit>()

    /** 日志只存在于内存，不做持久化。展示达到该次数后自动清空一次。 */
    private const val MAX_STATUS_DISPLAYS = 1000
    private const val MAX_LOG_LINES = 200
    private var statusDisplayCount = 0
    private val statusHistory = ArrayDeque<String>()

    /** 悬浮窗下方展示的当前执行步骤文案。 */
    @Volatile
    var statusText: String = "空闲"
        private set

    /** 最近一条非「空闲」的状态：脚本停止的那一刻仍展示最后一条日志，而不是直接变回「空闲」。 */
    @Volatile
    private var lastActiveText: String = ""

    /**
     * 日志条要展示的文案。
     * 运行中就是当前状态；停止（空闲）后回退到最后一条日志，由浮窗决定展示时长。
     */
    fun displayText(): String =
        if (statusText == "空闲") lastActiveText else statusText

    /** 供日志面板展示的最近若干行（内存，不持久化）。 */
    fun getLogText(limit: Int = 12): String = synchronized(statusHistory) {
        if (statusHistory.isEmpty()) "暂无日志" else statusHistory.takeLast(limit).joinToString("\n")
    }

    fun setStatus(text: String) {
        if (statusText == text) return
        // 每展示 1000 次清空一次日志，避免长时间运行无限累积
        if (statusDisplayCount >= MAX_STATUS_DISPLAYS) {
            resetStatusLocked()
        }
        statusText = text
        if (text.isNotEmpty() && text != "空闲") lastActiveText = text
        statusDisplayCount += 1
        synchronized(statusHistory) {
            statusHistory.addLast(text)
            while (statusHistory.size > MAX_LOG_LINES) statusHistory.removeFirst()
        }
        statusListeners.forEach { it(text) }
    }

    /** 清空展示的日志（仅内存），并重置展示计数；启动时调用。 */
    fun clearStatus() {
        statusDisplayCount = 0
        synchronized(statusHistory) { statusHistory.clear() }
        if (statusText == "空闲") return
        resetStatusLocked()
    }

    private fun resetStatusLocked() {
        statusText = "空闲"
        synchronized(statusHistory) { statusHistory.clear() }
        statusListeners.forEach { it(statusText) }
    }

    fun addStatusListener(listener: (String) -> Unit) {
        statusListeners.add(listener)
        listener(statusText)
    }

    fun removeStatusListener(listener: (String) -> Unit) {
        statusListeners.remove(listener)
    }

    fun init(context: Context) {
        // 日志不持久化，每次启动都清空
        clearStatus()
    }
}