package com.sakura.ubox.ocr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.Image
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import com.sakura.ubox.MainActivity
import com.sakura.ubox.R
import com.sakura.ubox.service.UBoxAccessibilityService
import com.sakura.ubox.util.StateLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OCR 截屏识别前台服务（常驻模式）：
 *  - 启动授权一次后长期持有 MediaProjection，前台通知常驻（Android 强制要求）。
 *  - 之后每次点 OCR 走 ACTION_CAPTURE，复用已持有的投影截一帧、识别、弹框展示结果，
 *    不再请求授权；截帧资源用完即释放，不占 CPU。
 *  - 进程被杀 / 手机重启 / 用户停止投放后投影失效，需重新走 ACTION_START 授权。
 */
class ScreenCaptureService : Service() {

    private var capture: ScreenCaptureManager? = null
    private var ocrEngine: OcrEngine? = null

    /**
     * 专用 OCR 线程（UBoxOcr）：帧线程把图像移交过来持续识别直播间口令 / 短剧，
     * 帧线程本身不再同步做 OCR。在 [prepareCapture] 创建、[onDestroy] 关停。
     */
    private var ocrWorker: OcrWorker? = null
    private val busy = AtomicBoolean(false)
    private var screenWidth = 0
    private var screenHeight = 0
    private var densityDpi = 0
    private var rotation = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val videoEndDetector = VideoEndDetector()
    /**
     * 快手重播「完播判定 → 清空指纹窗口 → 上滑」流水线：
     * 帧线程（UBoxImageReader）负责指纹截取/存窗/清理；判定线程（UBoxReplayDetect）只做完了判定，
     * 命中后信号回帧线程清窗口；帧线程清完窗口再信号动作线程（UBoxReplayAction）立即上滑。
     */
    private val replayPipeline = ReplayPipeline(
        context = this,
        detector = videoEndDetector,
        onDetectionFinished = { result -> onVideoFinished(describeFinishResult(result)) },
        onSwipeUp = { performReplaySwipe() },
    )

    /** 完播判定原因文案：区分循环点/连续静止，并附本条已播时长与循环周期，便于诊断"哪类视频被切晚"。 */
    private fun describeFinishResult(result: VideoEndDetector.DetectResult): String {
        val elapsedText = playbackElapsedSeconds()?.let { "，已播 ${it}s" } ?: ""
        return when (result) {
            VideoEndDetector.DetectResult.LOOP -> {
                val periodS = videoEndDetector.lastLoopPeriodMs / 1000
                val periodText = if (periodS > 0) "，循环周期约 ${periodS}s" else ""
                "检测到视频重播（本条已播完$elapsedText$periodText）"
            }
            VideoEndDetector.DetectResult.STATIC_TIMEOUT ->
                "画面连续静止，按完播处理$elapsedText"
            VideoEndDetector.DetectResult.NONE -> "完播判定（未知类型）$elapsedText"
        }
    }

    /** 当前视频首帧至今的秒数；窗口刚清空、尚无帧记录时返回 null。 */
    private fun playbackElapsedSeconds(): Long? {
        val start = videoEndDetector.videoStartMs
        if (start <= 0L) return null
        return (System.currentTimeMillis() - start) / 1000
    }
    /** 37 帧兜底计数：仅帧线程访问——handleFrame 每处理一帧加一，清窗时清零。 */
    private var replayFrameCount = 0
    /** 「识别到口令/短剧后立即上滑」的冷却时间（毫秒），防止同一画面未消失时反复上滑。OCR 线程访问，故 @Volatile。 */
    @Volatile
    private var instantSwipeCooldownMs = 0L

    /**
     * 「进入直播间」延迟上滑的具名任务 + 门闩：同一时刻只允许一个待执行的延迟上滑。
     * 弹窗持续存在时 OCR 每秒都会重复识别到，若每次都重排 12 秒延迟任务，队列会堆积成
     * 「每 5 秒滑一次」（冷却 5s < 延迟 12s）。门闩保证首次排定后不再重排，到点执行一次。
     * 门闩由 OCR 线程置位、主线程回调清除，故用 AtomicBoolean。
     */
    private val liveRoomSwipePending = AtomicBoolean(false)
    private val pendingLiveRoomSwipe = Runnable {
        liveRoomSwipePending.set(false)
        // 当前视频已被判定完播（完播上滑正在执行）：本任务针对的是旧画面，
        // 直接丢弃，避免与完播管线抢跑造成 1.5 秒内连滑两次。
        if (OcrState.isVideoFinished) {
            StateLog.log(this@ScreenCaptureService, "视频已完播，跳过直播间上滑")
            return@Runnable
        }
        if (UBoxAccessibilityService.requestSwipeUpBottomUp()) {
            // 上滑成功后设冷却，防止滑走后残留画面在短期内重复触发新一轮延迟上滑。
            instantSwipeCooldownMs = System.currentTimeMillis() + LIVE_ROOM_SWIPE_COOLDOWN_MS
            UBoxTaskStateBridge.setStatus("识别到「进入直播间」，已上滑")
            StateLog.log(this@ScreenCaptureService, "识别到「进入直播间」，已上滑")
            resetReplayFrameBudget()
        } else {
            UBoxTaskStateBridge.setStatus("识别到「进入直播间」，但无障碍服务未就绪")
        }
    }

    private fun cancelPendingLiveRoomSwipe() {
        liveRoomSwipePending.set(false)
        mainHandler.removeCallbacks(pendingLiveRoomSwipe)
    }
    /** 识别到「进直播间」弹窗后上滑跳过（BOTTOM_UP 模式），延迟 12 秒后执行。 */
    private fun swipeUpForLiveRoom() {
        // 冷却检查：上一次上滑后短期内不再触发。
        if (System.currentTimeMillis() < instantSwipeCooldownMs) return
        // 已有待执行的延迟上滑则不再重排：保持首次排定的 12 秒时刻，杜绝堆积。
        if (!liveRoomSwipePending.compareAndSet(false, true)) return
        StateLog.log(this, "识别到「进入直播间」，${OCR_PROMPT_SWIPE_DELAY_MS / 1000} 秒后上滑")
        mainHandler.postDelayed(pendingLiveRoomSwipe, OCR_PROMPT_SWIPE_DELAY_MS)
    }

    /** 识别到「短剧」后立即上滑（BOTTOM_UP 模式）。 */
    private fun swipeUpForShortDrama() {
        if (System.currentTimeMillis() < instantSwipeCooldownMs) return
        instantSwipeCooldownMs = System.currentTimeMillis() + LIVE_ROOM_SWIPE_COOLDOWN_MS
        if (UBoxAccessibilityService.requestSwipeUpBottomUp()) {
            UBoxTaskStateBridge.setStatus("识别到「短剧」，已上滑")
            StateLog.log(this, "识别到「短剧」，已上滑")
            // 已切到下一条：丢弃仍排给旧画面的直播间延迟上滑。
            cancelPendingLiveRoomSwipe()
            resetReplayFrameBudget()
        } else {
            UBoxTaskStateBridge.setStatus("识别到「短剧」，但无障碍服务未就绪")
        }
    }

    /** 识别到特定文字（直播间口令/短剧）后上滑，共用冷却防止同一画面反复触发。 */
    private fun swipeUpImmediately(reason: String, delayMs: Long = 0) {
        if (System.currentTimeMillis() < instantSwipeCooldownMs) return
        instantSwipeCooldownMs = System.currentTimeMillis() + LIVE_ROOM_SWIPE_COOLDOWN_MS
        if (delayMs > 0) {
            mainHandler.postDelayed({ swipeUpNow(reason) }, delayMs)
        } else {
            swipeUpNow(reason)
        }
    }

    private fun swipeUpNow(reason: String) {
        if (UBoxAccessibilityService.requestSwipeUp()) {
            UBoxTaskStateBridge.setStatus("$reason，已上滑")
            StateLog.log(this, "$reason，已上滑")
            // 已切到下一条：丢弃仍排给旧画面的直播间延迟上滑，避免连滑两次。
            cancelPendingLiveRoomSwipe()
            // 上滑跳过也是一次切视频，下一条视频重新计 37 帧兜底。
            resetReplayFrameBudget()
        } else {
            UBoxTaskStateBridge.setStatus("$reason，但无障碍服务未就绪")
        }
    }
    /** 动作线程：执行上滑；上滑后丢弃判定线程旧状态，回主线程恢复定时识别。 */
    private fun performReplaySwipe() {
        if (!OcrState.isPeriodicEnabled) return
        if (UBoxAccessibilityService.requestSwipeUp()) {
            UBoxTaskStateBridge.setStatus("视频播完，已上滑，切换到下一条")
            StateLog.log(this, "视频播完，已上滑，切换到下一条")
        } else {
            UBoxTaskStateBridge.setStatus("视频播完，但无障碍服务未就绪，无法上滑")
        }
        // 切换视频后丢弃判定线程旧状态；指纹窗口与 37 帧计数已在完播流程中由帧线程清零。
        replayPipeline.resetJudgeState()
        mainHandler.post {
            if (!OcrState.isPeriodicEnabled) return@post
            OcrState.setVideoFinished(false)
            mainHandler.postDelayed(periodicRunnable, KUAISHOU_REPLAY_INTERVAL_MS)
        }
    }

    /** 清零 37 帧兜底计数：口令上滑切到下一条后，为新视频重新计数。 */
    private fun resetReplayFrameBudget() {
        if (OcrState.actionMode != OcrState.MODE_KUAISHOU_REPLAY) return
        if (capture?.postToFrameThread({ replayFrameCount = 0 }) != true) {
            replayFrameCount = 0
        }
    }

    /** 帧线程：清空指纹窗口并把 37 帧兜底计数清零（新一轮检测开始）。 */
    private fun resetReplayFrameState() {
        videoEndDetector.clearWindow()
        replayFrameCount = 0
    }
    private val periodicRunnable = object : Runnable {
        override fun run() {
            if (!OcrState.isPeriodicEnabled || !isRunning) return
            // 视频结束检测：一旦判定播完就停止轮询，保留「视频已播完」状态。
            if (OcrState.actionMode == OcrState.MODE_DETECT_VIDEO_END && OcrState.isVideoFinished) {
                setPeriodicEnabled(false)
                UBoxTaskStateBridge.setStatus("视频已播完，定时识别已停止（再次点「识别」可重新开始）")
                return
            }
            // 悬浮窗展开/拖动动画期间暂停取帧，避免全屏截图抢占资源导致动画卡顿；
            // 短暂轮询等待，恢复后立刻取帧，不打断定时识别本身。
            if (OcrState.captureSuspended) {
                mainHandler.postDelayed(this, CAPTURE_SUSPEND_RECHECK_MS)
                return
            }
            val interval = if (OcrState.actionMode == OcrState.MODE_KUAISHOU_REPLAY) {
                KUAISHOU_REPLAY_INTERVAL_MS
            } else {
                OcrState.periodicIntervalMs
            }
            requestCaptureFrame(periodic = true)
            mainHandler.postDelayed(this, interval)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        OcrState.init(this)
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
                // 授权时若要求立刻截一帧（App 首次启动场景），复用新投影马上识别。
                if (intent.getBooleanExtra(EXTRA_CAPTURE_NOW, false)) {
                    requestCaptureFrame()
                }
                // 悬浮窗点「识别」时未授权，授权成功后自动开启定时识别。
                if (OcrState.requestPeriodicAfterAuth) {
                    OcrState.requestPeriodicAfterAuth = false
                    setPeriodicEnabled(true)
                }
            }
            ACTION_CAPTURE -> {
                if (isRunning && capture?.isPrepared == true) {
                    requestCaptureFrame()
                } else {
                    Log.w(TAG, "ACTION_CAPTURE but projection not ready; need re-authorization")
                    stopSelf()
                }
            }
            ACTION_STOP -> stopSelf()
            ACTION_SET_PERIODIC -> {
                // startForegroundService 必须在 5 秒内调用 startForeground，否则系统抛异常。
                startAsForeground()
                if (isRunning && capture?.isPrepared == true) {
                    setPeriodicEnabled(intent.getBooleanExtra(EXTRA_ENABLED, false))
                } else if (intent.getBooleanExtra(EXTRA_ENABLED, false)) {
                    // 投影未就绪但要开启：先请求授权，授权后自动开启。
                    OcrState.requestPeriodicAfterAuth = true
                    OcrState.setPeriodicEnabled(true)
                    CapturePermissionActivity.launch(this, captureNow = false)
                }
            }
        }
        return START_STICKY
    }

    /** 开启/关闭定时识别。开启时立即识别一次，之后按间隔轮询。 */
    private fun setPeriodicEnabled(enabled: Boolean) {
        mainHandler.removeCallbacks(periodicRunnable)
        replayPipeline.cancelPendingSwipeUp()
        if (enabled) {
            // 流水线复位：丢弃判定线程旧状态，并由帧线程清空指纹窗口、清零 37 帧计数。
            replayPipeline.resetJudgeState()
            if (capture?.postToFrameThread({ resetReplayFrameState() }) != true) {
                resetReplayFrameState()
            }
            OcrState.setVideoFinished(false)
        }
        OcrState.setPeriodicEnabled(enabled)
        if (enabled && isRunning && capture?.isPrepared == true) {
            val mode = when (OcrState.actionMode) {
                OcrState.MODE_DETECT_VIDEO_END -> "视频结束检测"
                OcrState.MODE_KUAISHOU_REPLAY -> "快手重播检测"
                else -> "游戏辅助"
            }
            val interval = if (OcrState.actionMode == OcrState.MODE_KUAISHOU_REPLAY) {
                KUAISHOU_REPLAY_INTERVAL_MS
            } else {
                OcrState.periodicIntervalMs
            }
            UBoxTaskStateBridge.setStatus("定时识别[$mode]已开启，每 ${interval / 1000} 秒一次")
            StateLog.log(this, "定时识别[$mode]已开启，每 ${interval / 1000} 秒一次")
            periodicRunnable.run()
        } else if (!enabled) {
            // 立即取消在途取帧、待执行的延迟上滑并清掉识别中状态，不等旧帧回调。
            capture?.cancelPendingRequest()
            cancelPendingLiveRoomSwipe()
            ocrWorker?.cancelPending()
            OcrState.setRecognizing(false)
            UBoxTaskStateBridge.setStatus("定时识别已关闭")
            StateLog.log(this, "定时识别已关闭")
        }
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
        // 专用 OCR 线程：帧线程移交图像过来持续识别直播间口令 / 短剧。
        if (ocrWorker == null) {
            ocrWorker = OcrWorker(ocrEngine!!, LIVE_ROOM_OCR_SCALE) { texts -> handleLiveRoomOcr(texts) }
        }
        // Android 14+ 只允许对同一个 MediaProjection 调用一次 createVirtualDisplay，
        // 所以 VirtualDisplay + ImageReader 在这里一次性建好并全程复用，取帧时不再重建。
        capture = ScreenCaptureManager(this).also {
            it.prepare(projection, screenWidth, screenHeight, densityDpi) {
                // 投影被系统/用户停止：整个服务失效，清理并退出，下次需重新授权。
                Log.w(TAG, "projection lost, stopping service")
                StateLog.log(this, "截屏投影丢失（系统/用户停止投放），服务即将停止")
                stopSelf()
            }
        }
        OcrState.setCapturing(true)
        isRunning = true
        Log.d(TAG, "projection prepared (resident): ${screenWidth}x${screenHeight}, rotation=$rotation")
        StateLog.log(this, "截屏投影就绪（常驻）${screenWidth}x${screenHeight}")
    }

    /** 复用已持有的投影截一帧 → 识别；手动点按才弹结果框，定时轮询只更新状态条。 */
    private fun requestCaptureFrame(periodic: Boolean = false) {
        val manager = capture
        if (manager == null || !manager.isPrepared) {
            Log.w(TAG, "requestCaptureFrame: no projection")
            return
        }
        // 停止定时识别后，丢弃仍在途中的旧帧请求，避免授权/超时回调又把识别结果弹出来。
        if (!OcrState.isPeriodicEnabled) manager.cancelPendingRequest()
        manager.captureOneFrame(
            onFrame = { image ->
                // 停止后到达的旧帧直接丢弃，避免继续 OCR / 触发上滑。
                if (!OcrState.isPeriodicEnabled) {
                    image.close()
                    return@captureOneFrame
                }
                handleFrame(image)
            },
            onDelivered = { if (!periodic && OcrState.isPeriodicEnabled) finishSingleShot() }
        )
    }

    /** 一帧识别完成后弹框展示结果；服务不停止，投影继续保活。 */
    private fun finishSingleShot() {
        val texts = OcrState.lastResults.map { it.text }
        val matchName = OcrState.lastMatch?.rule?.name
        Log.d(TAG, "single frame delivered: ${texts.size} texts, match=$matchName")
        OcrResultActivity.launch(this, texts, matchName)
    }

    /** 截屏回调在 ImageReader 后台线程；忙时丢弃新帧。 */
    private fun handleFrame(image: Image) {
        if (!busy.compareAndSet(false, true)) {
            image.close()
            return
        }
        // 悬浮窗动画期间直接丢弃已经取到的帧，尽快把 CPU/图形带宽让给动画。
        if (OcrState.captureSuspended) {
            image.close()
            busy.set(false)
            OcrState.setRecognizing(false)
            return
        }
        // 正在处理一帧：通知悬浮窗切换为「识别中」状态（轻量回调，不刷新设置页）。
        OcrState.setRecognizing(true)
        // 快手重播检测：帧线程生成指纹、写入 64 秒窗口并清理过期帧，随后把帧指纹发给
        // 判定线程做完了判定（循环点 / 连续静止）；「点击进入直播间」/「短剧」口令 OCR 不在
        // 帧线程同步做，而是把图像转成 Bitmap 后移交专用 OCR 线程（UBoxOcr）持续识别，
        // 帧线程只负责取帧 + 指纹 + 转码 + 投递，避免 ~700ms 全屏 OCR 阻塞取帧、饿死静止检测。
        if (OcrState.actionMode == OcrState.MODE_KUAISHOU_REPLAY) {
            try {
                // 37 帧兜底：取满帧数仍未收到完播判定信号，直接在帧线程按完播处理
                //（清空指纹窗口并信号动作线程立即上滑）。
                replayFrameCount++
                if (replayFrameCount >= REPLAY_FRAME_LIMIT && !OcrState.isVideoFinished) {
                    val elapsedText = playbackElapsedSeconds()?.let { "（已播 ${it}s）" } ?: ""
                    onVideoFinished("已取满 $REPLAY_FRAME_LIMIT 帧仍未检测到完播，按完播处理$elapsedText")
                }
                val nowMs = System.currentTimeMillis()
                val hash = videoEndDetector.fingerprint(image)
                if (hash != null) {
                    videoEndDetector.record(hash, nowMs)
                    // 消极触发：第 6 帧起每多一帧才投递一次完播判定信号；
                    // 判定线程忙（上一次判定未完成）时由 ReplayPipeline 直接丢弃该信号。
                    if (replayFrameCount >= FINISH_CHECK_START_FRAME) {
                        replayPipeline.requestFinishCheck(hash, nowMs)
                    }
                }
                // 帧线程把 Image 转成降采样 Bitmap 后立即释放原图（ImageReader 缓冲不能长期
                // 占用，否则生产者无缓冲可写、帧流饿死）；只把 Bitmap 交给 OCR 线程。
                val worker = ocrWorker
                if (worker != null) {
                    val bitmap = ocrEngine?.prepareBitmap(image, LIVE_ROOM_OCR_SCALE)
                    if (bitmap != null) worker.submit(bitmap)
                }
            } catch (e: Exception) {
                Log.w(TAG, "replay frame failed: ${e.message}")
            } finally {
                // 无论是否移交，Image 一律在帧线程立即 close，绝不跨线程长期持有。
                image.close()
                busy.set(false)
                OcrState.setRecognizing(false)
            }
            return
        }
        val engine = ocrEngine
        if (engine == null) {
            image.close()
            busy.set(false)
            OcrState.setRecognizing(false)
            return
        }
        try {
            val results = engine.recognize(image)
            val match = OcrRuleEngine(OcrState.rules).match(results).firstOrNull()
            OcrState.publish(results, match)
            handleOcrResult(match, results)
            if (isLiveRoomPrompt(results)) swipeUpForLiveRoom()
            else if (isShortDramaPrompt(results)) swipeUpForShortDrama()
        } catch (e: Exception) {
            Log.w(TAG, "OCR frame failed: ${e.message}")
        } finally {
            image.close()
            busy.set(false)
            OcrState.setRecognizing(false)
        }
    }

    /** OCR 线程：处理直播间口令 / 短剧识别结果（由 [OcrWorker] 持续识别后回调）。 */
    private fun handleLiveRoomOcr(texts: List<RecognizedText>) {
        // 服务已停、定时识别已关或视频已完播（完播流程自行上滑）时不再触发口令上滑。
        if (!isRunning || !OcrState.isPeriodicEnabled || OcrState.isVideoFinished) return
        when {
            isLiveRoomPrompt(texts) -> swipeUpForLiveRoom()
            isShortDramaPrompt(texts) -> swipeUpForShortDrama()
        }
    }

    /** 画面出现「点击进入直播间」/「进入直播间」口令弹窗。 */
    private fun isLiveRoomPrompt(texts: List<RecognizedText>): Boolean =
        texts.any { it.text.contains("进入直播间") }

    /** OCR 识别到「短剧」字样且位于下半屏（标题/标签/入口），直接上滑跳过。 */
    private fun isShortDramaPrompt(texts: List<RecognizedText>): Boolean {
        val midY = screenHeight / 2f
        return texts.any { it.text.contains("短剧") && (it.top + it.bottom) / 2f >= midY }
    }

    /**
     * 完播确认（判定线程命中循环/静止，或帧线程取满 37 帧兜底）：停止本轮轮询，
     * 信号帧线程清空指纹窗口，帧线程清完窗口后信号动作线程立即上滑切下一条。
     */
    private fun onVideoFinished(reason: String) {
        if (OcrState.isVideoFinished) return
        OcrState.setVideoFinished(true)
        UBoxTaskStateBridge.setStatus("$reason，即将上滑")
        StateLog.log(this, "完播处理：$reason")
        // 视频即将被切走：取消仍排给本视频的直播间延迟上滑，避免与完播上滑抢跑连滑两次。
        cancelPendingLiveRoomSwipe()
        if (OcrState.actionMode == OcrState.MODE_KUAISHOU_REPLAY) {
            mainHandler.removeCallbacks(periodicRunnable)
            // 信号帧线程：清空指纹窗口并清零帧计数，随后由帧线程信号动作线程上滑。
            val posted = capture?.postToFrameThread {
                resetReplayFrameState()
                replayPipeline.releaseJudgeBusy()
                replayPipeline.signalSwipeUp()
            } == true
            if (!posted) {
                // 帧线程已不在（投影释放中）：当前线程直接清窗并通知动作线程。
                resetReplayFrameState()
                replayPipeline.releaseJudgeBusy()
                replayPipeline.signalSwipeUp()
            }
        }
    }

    /** OCR 完成后的回调：按当前动作模式决定是点击、滑动还是停止识别。 */
    private fun handleOcrResult(match: RuleMatch?, texts: List<RecognizedText>) {
        when (OcrState.actionMode) {
            OcrState.MODE_DETECT_VIDEO_END -> {
                val finished = isVideoEndDetected(match, texts)
                OcrState.setVideoFinished(finished)
                val keyword = texts.firstOrNull { t ->
                    listOf("视频已结束", "播放完毕", "已播完", "观看完成", "播放结束", "剧终", "任务完成")
                        .any { w -> t.text.contains(w) }
                }?.text ?: "片尾"
                UBoxTaskStateBridge.setStatus(
                    if (finished) "视频已播完（检测到「$keyword」）"
                    else "视频进行中（定时识别中）"
                )
            }
            else -> {
                if (match != null && OcrState.isEnabled) executeAction(match.action, match.matchedText)
            }
        }
    }

    /** 判断本帧是否出现「视频结束」标志：优先命中规则，否则文本关键词兜底。 */
    private fun isVideoEndDetected(match: RuleMatch?, texts: List<RecognizedText>): Boolean {
        val endWords = listOf("视频已结束", "播放完毕", "已播完", "观看完成", "播放结束", "剧终", "任务完成")
        // 视频结束检测模式下忽略游戏辅助规则，只看结束关键词本身。
        return texts.any { t -> endWords.any { w -> t.text.contains(w) } }
    }

    private fun executeAction(action: OcrAction, matched: RecognizedText) {
        when (action) {
            is OcrAction.Click -> {
                val x = if (action.x > 0f) action.x else (matched.left + matched.right) / 2f
                val y = if (action.y > 0f) action.y else (matched.top + matched.bottom) / 2f
                UBoxAccessibilityService.requestClick(x, y)
                UBoxTaskStateBridge.setStatus("命中「${matched.text}」→ 点击 (${x.toInt()}, ${y.toInt()})")
            }
            OcrAction.Swipe -> {
                UBoxAccessibilityService.requestSwipeUp()
                UBoxTaskStateBridge.setStatus("命中「${matched.text}」→ 滑动")
            }
            OcrAction.Stop -> {
                UBoxAccessibilityService.stopOcrDrivenTask()
                UBoxTaskStateBridge.setStatus("命中「${matched.text}」→ 停止任务")
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(periodicRunnable)
        replayPipeline.cancelPendingSwipeUp()
        cancelPendingLiveRoomSwipe()
        OcrState.setPeriodicEnabled(false)
        busy.set(false)
        capture?.release()
        capture = null
        ocrWorker?.shutdown()
        ocrWorker = null
        ocrEngine?.close()
        ocrEngine = null
        replayPipeline.shutdown()
        OcrState.setCapturing(false)
        isRunning = false
        StateLog.log(this, "截屏服务销毁（投影释放）")
        super.onDestroy()
    }

    private fun startAsForeground() {
        val channelId = ensureChannel()
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, channelId)
            .setContentTitle("UBox OCR 待命")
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
                NotificationChannel(CHANNEL_ID, "UBox OCR 截屏", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return CHANNEL_ID
    }

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "ubox_ocr_capture"
        private const val NOTIFICATION_ID = 1002
        /** 快手重播检测轮询间隔：短视频循环周期短，1 秒一次。 */
        private const val KUAISHOU_REPLAY_INTERVAL_MS = 1_000L
        /** 识别到口令/短剧弹窗后的上滑延迟（12 秒），给用户留时间点击「跳过」或「看完」。 */
        private const val OCR_PROMPT_SWIPE_DELAY_MS = 12_000L
        /** 37 帧兜底：帧线程取满该帧数（约 37 秒）仍未收到完播判定信号则按完播处理。 */
        private const val REPLAY_FRAME_LIMIT = 37
        /** 消极触发完播判定：取满该帧数后每多一帧才投递一次判定信号。 */
        private const val FINISH_CHECK_START_FRAME = 6
        /** 取帧被暂停时的复查间隔（越短越能快速恢复，但不能太密）。 */
        private const val CAPTURE_SUSPEND_RECHECK_MS = 100L
        /** 直播间口令 OCR 前把画面缩到的比例，降低识别开销。 */
        private const val LIVE_ROOM_OCR_SCALE = 0.4f
        /** 命中直播间弹窗后再次允许上滑的最小间隔。 */
        private const val LIVE_ROOM_SWIPE_COOLDOWN_MS = 5_000L
        const val ACTION_START = "com.sakura.ubox.ocr.START"
        const val ACTION_CAPTURE = "com.sakura.ubox.ocr.CAPTURE"
        const val ACTION_STOP = "com.sakura.ubox.ocr.STOP"
        const val ACTION_SET_PERIODIC = "com.sakura.ubox.ocr.SET_PERIODIC"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SINGLE_SHOT = "single_shot"
        const val EXTRA_CAPTURE_NOW = "capture_now"

        @Volatile
        var isRunning: Boolean = false
            private set

        /** 从外部开启/关闭定时识别。 */
        fun setPeriodicEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_SET_PERIODIC
                putExtra(EXTRA_ENABLED, enabled)
            }
            context.startForegroundService(intent)
        }
    }
}
