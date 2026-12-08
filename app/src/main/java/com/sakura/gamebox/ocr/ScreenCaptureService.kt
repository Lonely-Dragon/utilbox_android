package com.sakura.gamebox.ocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.Image
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.sakura.gamebox.GameboxTaskState
import com.sakura.gamebox.MainActivity
import com.sakura.gamebox.R
import com.sakura.gamebox.net.RemoteLog
import com.sakura.gamebox.team.TeamSettingsStore
import com.sakura.gamebox.net.ScriptConfigStore
import com.sakura.gamebox.service.GameboxAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * OCR 截屏识别前台服务：
 *  - 启动授权一次后长期持有 MediaProjection，前台通知常驻（Android 强制要求）。
 *  - 点 OCR 走 ACTION_CAPTURE，复用投影截一帧、识别、弹框展示结果。
 *  - 点悬浮菜单「开始」走 ACTION_RUN_SCRIPT：按设置中确定的脚本规则持续截屏识别，
 *    命中规则就派发脚本动作（点击/滑动/等待），点「停止」结束。
 *  - 投影失效 / 方向尺寸变化 / 停帧时需重新授权。
 */
class ScreenCaptureService : android.app.Service() {

    private var capture: ScreenCaptureManager? = null
    private var ocrEngine: OcrEngine? = null
    private val busy = AtomicBoolean(false)

    /** 动作队列执行中：暂停下一轮 OCR，等队列（含 wait）全部结束再继续。 */
    @Volatile
    private var isDispatchingActions = false
    private var screenWidth = 0
    private var screenHeight = 0
    private var densityDpi = 0
    private var rotation = 0

    /** 脚本循环轮次，仅用于日志定位。 */
    private var scriptRound = 0L

    /** 连续「一帧都没取到」的次数：达到阈值说明虚拟屏已经不出画面，只能重新授权。 */
    @Volatile
    private var frameTimeoutCount = 0

    /** 脚本运行调度（主线程派发手势，工作线程外只做 post）。 */
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scriptRunnable = Runnable { runScriptFrame() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OcrState.init(this)
        IconTemplateStore.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startAsForeground()
                // Activity.RESULT_OK 的值就是 -1，不能用 -1 作为「未提供」哨兵值。
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (code == Int.MIN_VALUE || data == null) {
                    Log.w(TAG, "missing projection permission result: code=$code, data=$data")
                    stopSelf()
                    return START_NOT_STICKY
                }
                prepareCapture(code, data)
                if (intent.getBooleanExtra(EXTRA_CAPTURE_NOW, false)) {
                    requestCaptureFrame()
                }
                if (intent.getBooleanExtra(EXTRA_RUN_SCRIPT, false)) {
                    startScriptLoop()
                }
            }
            ACTION_CAPTURE -> {
                if (isRunning && capture?.isPrepared == true && !needsReauthorization()) {
                    requestCaptureFrame()
                } else {
                    Log.w(TAG, "ACTION_CAPTURE but projection not ready; requesting re-authorization")
                    capture?.release()
                    capture = null
                    isRunning = false
                    captureReady = false
                    OcrState.setCapturing(false)
                    CapturePermissionActivity.launch(this, captureNow = true)
                }
            }
            ACTION_RUN_SCRIPT -> {
                startAsForeground()
                if (isRunning && capture?.isPrepared == true && !needsReauthorization()) {
                    startScriptLoop()
                } else {
                    Log.w(TAG, "ACTION_RUN_SCRIPT but projection not ready; requesting re-authorization")
                    capture?.release()
                    capture = null
                    isRunning = false
                    captureReady = false
                    OcrState.setCapturing(false)
                    CapturePermissionActivity.launch(this, captureNow = false, runScript = true)
                }
            }
            ACTION_STOP_SCRIPT -> stopScriptLoop()
            ACTION_STOP -> {
                stopScriptLoop()
                stopSelf()
            }
        }
        return START_STICKY
    }

    private fun prepareCapture(resultCode: Int, data: Intent) {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = pm.getMediaProjection(resultCode, data)

        @Suppress("DEPRECATION")
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        display.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        densityDpi = metrics.densityDpi
        rotation = display.rotation

        if (ocrEngine == null) ocrEngine = OcrEngine(this)
        capture = ScreenCaptureManager(this).also {
            it.prepare(projection, screenWidth, screenHeight, densityDpi) {
                Log.w(TAG, "projection lost, stopping service")
                captureReady = false
                stopScriptLoop()
                stopSelf()
            }
        }
        OcrState.setCapturing(true)
        isRunning = true
        captureReady = true
        Log.d(TAG, "projection prepared (resident): ${screenWidth}x${screenHeight}, rotation=$rotation")
    }

    /**
     * 投影是否还能复用：方向/分辨率变化就地 resize（令牌不换），
     * 只有 resize 失败或长时间无帧才需要重新授权。
     */
    private fun needsReauthorization(): Boolean {
        if (!syncDisplayGeometry()) return true
        if (capture?.isFrameStale(FRAME_STALE_MS) == true) {
            Log.w(TAG, "needsReauthorization: virtual display frame stale > ${FRAME_STALE_MS}ms")
            return true
        }
        return false
    }

    /**
     * 把常驻虚拟屏对齐到当前真实屏幕：方向/分辨率变了只 resize，不再弹授权框。
     *
     * @return false 表示投影已不可用（resize 抛错），调用方应走重新授权。
     */
    private fun syncDisplayGeometry(): Boolean {
        val manager = capture ?: return false
        @Suppress("DEPRECATION")
        val display = (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi
        val currentRotation = display.rotation
        if (width == screenWidth && height == screenHeight && currentRotation == rotation) return true
        Log.d(
            TAG,
            "display changed: ${screenWidth}x$screenHeight rot=$rotation -> ${width}x$height rot=$currentRotation, resizing"
        )
        if (!manager.resize(width, height, density)) {
            Log.w(TAG, "syncDisplayGeometry: resize failed, projection needs re-authorization")
            return false
        }
        screenWidth = width
        screenHeight = height
        densityDpi = density
        rotation = currentRotation
        return true
    }

    /** 单次 OCR：截一帧 → 识别 → 弹框展示结果。 */
    private fun requestCaptureFrame() {
        val manager = capture
        if (manager == null || !manager.isPrepared) {
            Log.w(TAG, "requestCaptureFrame: no projection")
            return
        }
        manager.captureOneFrame(
            onFrame = { image -> handleFrame(image) },
            onDelivered = { finishSingleShot() }
        )
    }

    private fun finishSingleShot() {
        val texts = OcrState.lastResults.map { it.text }
        val matchName = OcrState.lastMatch?.rule?.name
        Log.d(TAG, "single frame delivered: ${texts.size} texts, match=$matchName")
        OcrResultActivity.launch(this, texts, matchName)
    }

    /** 单次 OCR 的帧处理：识别 + 规则匹配（不派发动作）。 */
    private fun handleFrame(image: Image) {
        if (!busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        val engine = ocrEngine
        if (engine == null) {
            image.close()
            busy.set(false)
            return
        }
        try {
            val results = engine.recognize(image)
            val match = OcrRuleEngine(OcrState.rules).match(results).firstOrNull()
            OcrState.publish(results, match)
        } catch (e: Exception) {
            Log.w(TAG, "OCR frame failed: ${e.message}")
        } finally {
            image.close()
            busy.set(false)
        }
    }

    // ---------------- 脚本运行 ----------------

    private fun startScriptLoop() {
        if (isScriptRunning) return
        // 以「设置里已确定脚本」为准，而不是规则条数：测试脚本可能暂无规则，
        // 但既然已确定就允许运行（空规则=只持续识别、不派发动作）。
        if (!ScriptConfigStore.scriptApplied) {
            Log.w(TAG, "script loop ignored: no script bound")
            GameboxTaskState.setStatus("请先在设置中确定脚本")
            return
        }
        // 进程重启后规则从 SharedPreferences 恢复，不经过绑定脚本流程，
        // 模板可能一张都没加载；先补齐再起循环，否则图标规则会一直静默跳过。
        val pendingIcons = IconTemplateStore.refsOf(OcrState.rules)
            .count { IconTemplateStore.get(it) == null }
        if (pendingIcons > 0) {
            GameboxTaskState.setStatus("正在加载 $pendingIcons 个图标模板...")
            Log.d(TAG, "script loop: loading $pendingIcons icon templates before start")
            Thread({
                val loaded = runCatching {
                    IconTemplateStore.ensureLoadedForRules(OcrState.rules)
                }.getOrDefault(0)
                Log.d(TAG, "script loop: icon templates ready = $loaded")
                mainHandler.post { beginScriptLoop() }
            }, "gamebox-icon-preload").start()
            return
        }
        beginScriptLoop()
    }

    /** 图标模板就绪后真正起循环（与 [startScriptLoop] 共用同一套状态设置）。 */
    private fun beginScriptLoop() {
        if (isScriptRunning) return
        val ruleCount = OcrState.rules.size
        isScriptRunning = true
        scriptRound = 0L
        frameTimeoutCount = 0
        isDispatchingActions = false
        OcrState.setEnabled(true)
        GameboxTaskState.setStatus("脚本开始运行")
        val teamSummary = TeamSettingsStore.summary()
        Log.d(TAG, "script loop started: $ruleCount rules, $teamSummary")
        RemoteLog.setActivationCode(ScriptConfigStore.activationCode)
        RemoteLog.log(
            RemoteLog.ACTION_SCRIPT,
            "脚本开始：$ruleCount 条规则，轮间隔 ${ScriptConfigStore.loopDelayMs}ms，$teamSummary"
        )
        mainHandler.removeCallbacks(scriptRunnable)
        scriptRunnable.run()
    }

    private fun stopScriptLoop() {
        if (!isScriptRunning) return
        isScriptRunning = false
        isDispatchingActions = false
        frameTimeoutCount = 0
        OcrState.setEnabled(false)
        mainHandler.removeCallbacks(scriptRunnable)
        mainHandler.removeCallbacksAndMessages(ACTION_TOKEN)
        GameboxTaskState.setStatus("空闲")
        Log.d(TAG, "script loop stopped")
        RemoteLog.log(RemoteLog.ACTION_SCRIPT, "脚本停止：共 $scriptRound 轮")
    }

    /** 脚本模式下一帧：请求截帧 → 识别 → 命中则派发动作 → 延时下一帧。 */
    private fun runScriptFrame() {
        if (!isScriptRunning) return
        val manager = capture
        if (manager == null || !manager.isPrepared) {
            // 静默退出是排查时最容易漏掉的路径，必须留日志。
            Log.w(TAG, "script loop aborted: projection unavailable (manager=$manager)")
            GameboxTaskState.setStatus("截屏投影不可用，请重新授权")
            isScriptRunning = false
            return
        }
        // 游戏过程中转屏/改分辨率：resize 复用同一令牌，不打断脚本。
        if (!syncDisplayGeometry()) {
            Log.w(TAG, "script loop aborted: projection cannot be resized")
            GameboxTaskState.setStatus("截屏投影失效，请重新开始脚本")
            capture?.release()
            capture = null
            isRunning = false
            captureReady = false
            isScriptRunning = false
            return
        }
        manager.captureOneFrame(
            onFrame = { image ->
                frameTimeoutCount = 0
                handleScriptFrame(image)
            },
            onDelivered = { scheduleNextScriptRound(ScriptConfigStore.loopDelayMs) },
            onTimeout = { onScriptFrameTimeout() }
        )
    }

    /** 排下一轮；轮间隔取远程脚本配置的 loop_delay，避免写死在客户端。 */
    private fun scheduleNextScriptRound(delayMs: Long) {
        if (isScriptRunning && !isDispatchingActions) {
            mainHandler.postDelayed(scriptRunnable, delayMs.coerceAtLeast(100L))
        }
    }

    /**
     * 一次取帧彻底失败（3 秒超时且连缓冲帧都没有）。
     * 以前这条路径既不回调 onFrame 也不回调 onDelivered，下一轮永远不会被排上，
     * isScriptRunning 却还是 true —— 表现就是「跑到某一轮突然不动了」。
     * 现在：先短延时重试一次；连续 [MAX_FRAME_TIMEOUTS] 次取不到帧就认定虚拟屏已停止出画，
     * 释放投影并重新请求授权，脚本会自动接着跑。
     */
    private fun onScriptFrameTimeout() {
        if (!isScriptRunning) return
        frameTimeoutCount++
        Log.w(TAG, "script frame timeout #$frameTimeoutCount: no frame from projection")
        if (frameTimeoutCount < MAX_FRAME_TIMEOUTS) {
            GameboxTaskState.setStatus("第${scriptRound}轮：取帧超时，重试中")
            scheduleNextScriptRound(FRAME_RETRY_DELAY_MS)
            return
        }
        frameTimeoutCount = 0
        GameboxTaskState.setStatus("截屏无画面，正在重新授权…")
        mainHandler.post {
            if (!isScriptRunning) return@post
            Log.w(TAG, "projection stopped producing frames; releasing and re-authorizing")
            isScriptRunning = false
            isDispatchingActions = false
            OcrState.setEnabled(false)
            OcrState.setCapturing(false)
            mainHandler.removeCallbacks(scriptRunnable)
            capture?.release()
            capture = null
            isRunning = false
            captureReady = false
            CapturePermissionActivity.launch(this, captureNow = false, runScript = true)
        }
    }

    private fun handleScriptFrame(image: Image) {
        if (!busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        val engine = ocrEngine
        if (engine == null) {
            image.close()
            busy.set(false)
            return
        }
        try {
            val rules = OcrState.rules
            val hasIconRules = rules.any { it.triggerType == TriggerType.ICON }
            // 图标规则需要整帧灰度图，OCR 需要同一个 Bitmap：
            // 只解码一次，两边共用，避免重复 copy Image 的像素缓冲。
            val bitmap = engine.toBitmap(image)
            if (bitmap == null) {
                Log.w(TAG, "script frame: decode bitmap failed")
                return
            }
            var ocrBitmap = bitmap
            try {
                // ocr_region：后端下发归一化 0~1 矩形，按实际帧宽高换算成像素后裁剪，
                // OCR 只识别配置区域（减少干扰与耗时）；识别结果坐标加回裁剪原点，
                // 点击派发即还原为全屏坐标。区域无效时回退整屏；图标规则仍用整帧。
                val region = ScriptConfigStore.appliedOcrRegion
                var cropLeft = 0
                var cropTop = 0
                if (region != null && !region.isFull()) {
                    val l = (region.left.coerceIn(0f, 1f) * bitmap.width).roundToInt()
                    val t = (region.top.coerceIn(0f, 1f) * bitmap.height).roundToInt()
                    val r = (region.right.coerceIn(0f, 1f) * bitmap.width).roundToInt()
                    val b = (region.bottom.coerceIn(0f, 1f) * bitmap.height).roundToInt()
                    if (r - l >= 1 && b - t >= 1) {
                        ocrBitmap = android.graphics.Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
                        cropLeft = l
                        cropTop = t
                    }
                }
                val ocrStart = SystemClock.uptimeMillis()
                val results = engine.recognize(ocrBitmap).map { hit ->
                    if (ocrBitmap === bitmap) hit else hit.copy(
                        left = hit.left + cropLeft,
                        top = hit.top + cropTop,
                        right = hit.right + cropLeft,
                        bottom = hit.bottom + cropTop
                    )
                }
                val ocrMs = SystemClock.uptimeMillis() - ocrStart
                val iconStart = SystemClock.uptimeMillis()
                val textMatches = OcrRuleEngine(rules).matchAll(results)
                val iconMatches = if (hasIconRules) matchIconRules(rules, bitmap) else emptyList()
                val iconMs = SystemClock.uptimeMillis() - iconStart
                val matches = textMatches + iconMatches
                scriptRound++
                OcrState.publish(results, matches.firstOrNull())
                if (matches.isNotEmpty()) {
                    val names = matches.joinToString("") { "「${it.rule.name}」" }
                    GameboxTaskState.setStatus("第${scriptRound}轮：命中$names")
                    // 多条规则的动作拼成一条串行队列：
                    // 补兵 click → wait 2000 → 前往 click → wait 5000
                    val steps = matches.flatMap { m ->
                        m.actions.map { ActionStep(it, m) }
                    }
                    Log.d(
                        TAG,
                        "round $scriptRound matched=$names ocr=${ocrMs}ms icon=${iconMs}ms " +
                            "texts=${results.size} steps=${steps.size}"
                    )
                    RemoteLog.logScriptRound(scriptRound, names, ocrMs, iconMs, results.size)
                    if (steps.isNotEmpty()) {
                        isDispatchingActions = true
                        dispatchSteps(steps, 0)
                    }
                } else {
                    GameboxTaskState.setStatus("第${scriptRound}轮：未命中")
                    // 未命中时把识别到的文字打出来，否则无法判断是「画面上没有目标」
                    // 还是「识别到了但关键词/规则没对上」。
                    Log.d(
                        TAG,
                        "round $scriptRound missed ocr=${ocrMs}ms icon=${iconMs}ms " +
                            "texts=${results.size} sample=${results.take(20).joinToString("|") { it.text }}"
                    )
                    RemoteLog.logScriptRound(scriptRound, "", ocrMs, iconMs, results.size)
                }
            } finally {
                if (ocrBitmap !== bitmap) ocrBitmap.recycle()
                bitmap.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "script OCR frame failed: ${e.message}")
        } finally {
            image.close()
            busy.set(false)
        }
    }

    /**
     * 图标规则匹配：Bitmap → 灰度 Mat → 逐条规则模板匹配。
     * 模板由 IconTemplateStore 缓存，未加载成功的规则自动跳过。
     */
    private fun matchIconRules(rules: List<OcrRule>, bitmap: android.graphics.Bitmap): List<RuleMatch> {
        val gray = IconMatcher.toGrayMat(bitmap) ?: return emptyList()
        return try {
            IconRuleEngine(rules).matchAll(gray)
        } finally {
            runCatching { gray.release() }
        }
    }

    /** 一条待执行动作及其命中记录（点击时用于取文字/图标中心）。 */
    private data class ActionStep(
        val action: OcrAction,
        val match: RuleMatch
    )

    /** 串行执行动作队列；全部完成后才允许进入下一轮 OCR。 */
    private fun dispatchSteps(steps: List<ActionStep>, index: Int) {
        if (!isScriptRunning || index >= steps.size) {
            finishActionSequence()
            return
        }
        mainHandler.postAtTime({
            if (!isScriptRunning) return@postAtTime
            val step = steps[index]
            when (val action = step.action) {
                is OcrAction.Click -> {
                    val x = if (action.x > 0f) action.x else step.match.hitX
                    val y = if (action.y > 0f) action.y else step.match.hitY
                    if (x > 0f && y > 0f) {
                        val ok = GameboxAccessibilityService.requestClick(x, y)
                        Log.d(
                            TAG,
                            "action click($x, $y) rule=${step.match.rule.name} dispatched=$ok"
                        )
                    } else {
                        // 命中中心为 0 通常是 OCR 文本框宽高异常，必须留痕，否则表现为「命中但不点」。
                        Log.w(
                            TAG,
                            "action click skipped: invalid point ($x, $y) " +
                                "rule=${step.match.rule.name} text=${step.match.matchedText?.text}"
                        )
                    }
                    scheduleNextStep(steps, index, ACTION_GAP_MS)
                }
                is OcrAction.Swipe -> {
                    val ok = GameboxAccessibilityService.requestSwipe(
                        action.x1, action.y1, action.x2, action.y2, action.durationMs
                    )
                    Log.d(
                        TAG,
                        "action swipe(${action.x1}, ${action.y1} -> ${action.x2}, ${action.y2}, " +
                            "${action.durationMs}ms) rule=${step.match.rule.name} dispatched=$ok"
                    )
                    scheduleNextStep(steps, index, ACTION_GAP_MS)
                }
                is OcrAction.Sleep -> {
                    Log.d(TAG, "action sleep(${action.ms}ms) rule=${step.match.rule.name}")
                    scheduleNextStep(steps, index, action.ms)
                }
                is OcrAction.Input -> {
                    Log.w(TAG, "input action not supported via gesture: ${action.text}")
                    scheduleNextStep(steps, index, ACTION_GAP_MS)
                }
                OcrAction.Stop -> stopScriptLoop()
            }
        }, ACTION_TOKEN, SystemClock.uptimeMillis())
    }

    private fun scheduleNextStep(steps: List<ActionStep>, index: Int, delayMs: Long) {
        mainHandler.postAtTime({
            dispatchSteps(steps, index + 1)
        }, ACTION_TOKEN, SystemClock.uptimeMillis() + delayMs.coerceAtLeast(0L))
    }

    /** 整个动作队列（含 wait）结束后，才调度下一轮 OCR。 */
    private fun finishActionSequence() {
        isDispatchingActions = false
        if (isScriptRunning) {
            mainHandler.postDelayed(
                scriptRunnable,
                ScriptConfigStore.loopDelayMs.coerceAtLeast(100L)
            )
        }
    }

    override fun onDestroy() {
        stopScriptLoop()
        capture?.release()
        capture = null
        ocrEngine?.close()
        ocrEngine = null
        OcrState.setCapturing(false)
        isRunning = false
        captureReady = false
        isScriptRunning = false
        super.onDestroy()
    }

    private fun startAsForeground() {
        val channelId = ensureChannel()
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, channelId)
            .setContentTitle("Gamebox OCR 待命")
            .setContentText("截屏权限已就绪，点击 OCR 即可识别")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel(): String {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Gamebox OCR 截屏", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return CHANNEL_ID
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "gamebox_ocr_capture"
        private const val NOTIFICATION_ID = 1002
        private const val ACTION_TOKEN = "script_action"
        private const val ACTION_GAP_MS = 150L

        /**
         * 判定虚拟屏彻底停帧的阈值。静止画面（无内容更新）本来就不产帧，
         * 阈值太小会把「画面没变」误判成「投影已死」而白白弹一次授权框。
         */
        private const val FRAME_STALE_MS = 30_000L

        /** 连续取帧失败多少次后判定投影失效、需要重新授权。 */
        private const val MAX_FRAME_TIMEOUTS = 2

        /** 取帧失败后的重试间隔（比 loop_delay 短，尽快确认是不是真的没画面）。 */
        private const val FRAME_RETRY_DELAY_MS = 500L
        const val ACTION_START = "com.sakura.gamebox.ocr.START"
        const val ACTION_CAPTURE = "com.sakura.gamebox.ocr.CAPTURE"
        const val ACTION_STOP = "com.sakura.gamebox.ocr.STOP"
        const val ACTION_RUN_SCRIPT = "com.sakura.gamebox.ocr.RUN_SCRIPT"
        const val ACTION_STOP_SCRIPT = "com.sakura.gamebox.ocr.STOP_SCRIPT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_CAPTURE_NOW = "capture_now"
        const val EXTRA_RUN_SCRIPT = "run_script"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var isScriptRunning: Boolean = false
            private set

        /** 投影是否已就绪（悬浮窗据此决定复用还是重新授权）。 */
        @Volatile
        var captureReady: Boolean = false
            private set

        fun startScript(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_RUN_SCRIPT
            }
            context.startForegroundService(intent)
        }

        fun stopScript(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP_SCRIPT
            }
            context.startForegroundService(intent)
        }
    }
}
