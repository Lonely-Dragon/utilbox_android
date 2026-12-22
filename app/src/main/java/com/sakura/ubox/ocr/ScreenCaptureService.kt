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
import com.sakura.ubox.UBoxTaskState
import com.sakura.ubox.service.UBoxAccessibilityService
import com.sakura.ubox.util.StateLog
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 截屏识别前台服务（常驻模式，唯一识别链路 = 快手完播检测）：
 *  - 启动授权一次后长期持有 MediaProjection，前台通知常驻（Android 强制要求）。
 *  - 定时识别按 500ms 间隔轮询取帧（2fps）：画面指纹做完播判定，OCR（每 2 帧一次
 *    ≈1 秒）识别直播间 / 短剧口令，命中或完播后上滑切到下一条。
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

    @Volatile
    private var modelWorker: ModelRecognitionWorker? = null

    /** 模型识别会话号：开启/上滑/关闭时自增，用于丢弃在途的旧帧结果。仅主线程读写。 */
    @Volatile
    private var modelSessionId = 0L
    private var modelFrameIndex = 0
    private var modelConsecutiveNonYoungWoman = 0
    private var lastModelErrorLogMs = 0L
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

    /** 完播判定原因文案：区分循环点/连续静止，并附本条已播时长、循环周期与命中诊断，便于诊断"哪类视频被切晚"。 */
    private fun describeFinishResult(result: VideoEndDetector.DetectResult): String {
        val elapsedText = playbackElapsedSeconds()?.let { "，已播 ${it}s" } ?: ""
        return when (result) {
            VideoEndDetector.DetectResult.LOOP -> {
                val periodS = videoEndDetector.lastLoopPeriodMs / 1000
                val periodText = if (periodS > 0) "，循环周期约 ${periodS}s" else ""
                val diagnosis = videoEndDetector.lastJudgeDiagnosis
                    .takeIf { it.isNotEmpty() }
                    ?.let { "（$it）" } ?: ""
                "检测到视频重播（本条已播完$elapsedText$periodText$diagnosis）"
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
    /** 72 帧兜底计数：仅帧线程访问——handleFrame 每处理一帧加一，清窗时清零。 */
    private var replayFrameCount = 0
    /** 「识别到口令/短剧后立即上滑」的冷却时间（毫秒），防止同一画面未消失时反复上滑。OCR 线程访问，故 @Volatile。 */
    @Volatile
    private var instantSwipeCooldownMs = 0L

    /**
     * 「进入直播间」延迟上滑的具名任务 + 门闩：同一时刻只允许一个待执行的延迟上滑。
     * 弹窗持续存在时 OCR 会周期性重复识别到，若每次都重排 12 秒延迟任务，队列会堆积成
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

    /** 动作线程：执行上滑；上滑后丢弃判定线程旧状态，回主线程恢复定时识别。 */
    private fun performReplaySwipe() {
        if (!OcrState.isPeriodicEnabled) return
        if (UBoxAccessibilityService.requestSwipeUp()) {
            UBoxTaskStateBridge.setStatus("视频播完，已上滑，切换到下一条")
            StateLog.log(this, "视频播完，已上滑，切换到下一条")
        } else {
            UBoxTaskStateBridge.setStatus("视频播完，但无障碍服务未就绪，无法上滑")
        }
        // 切换视频后丢弃判定线程旧状态；指纹窗口与 72 帧计数已在完播流程中由帧线程清零。
        replayPipeline.resetJudgeState()
        mainHandler.post {
            if (!OcrState.isPeriodicEnabled) return@post
            OcrState.setVideoFinished(false)
            mainHandler.postDelayed(periodicRunnable, KUAISHOU_REPLAY_INTERVAL_MS)
        }
    }

    /** 清零 72 帧兜底计数：口令上滑切到下一条后，为新视频重新计数。 */
    private fun resetReplayFrameBudget() {
        if (capture?.postToFrameThread({ replayFrameCount = 0 }) != true) {
            replayFrameCount = 0
        }
    }

    /** 帧线程：清空指纹窗口并把 72 帧兜底计数清零（新一轮检测开始）。 */
    private fun resetReplayFrameState() {
        videoEndDetector.clearWindow()
        replayFrameCount = 0
    }
    private val periodicRunnable = object : Runnable {
        override fun run() {
            if (!OcrState.isPeriodicEnabled || !isRunning) return
            // 悬浮窗展开/拖动动画期间暂停取帧，避免全屏截图抢占资源导致动画卡顿；
            // 短暂轮询等待，恢复后立刻取帧，不打断定时识别本身。
            if (OcrState.captureSuspended) {
                mainHandler.postDelayed(this, CAPTURE_SUSPEND_RECHECK_MS)
                return
            }
            requestCaptureFrame()
            mainHandler.postDelayed(this, KUAISHOU_REPLAY_INTERVAL_MS)
        }
    }

    /** 模型识别节拍：1 秒 1 帧，仅模型模式开启时运行。 */
    private val modelRunnable = object : Runnable {
        override fun run() {
            if (!OcrState.isModelEnabled || !isRunning) return
            if (OcrState.captureSuspended) {
                mainHandler.postDelayed(this, CAPTURE_SUSPEND_RECHECK_MS)
                return
            }
            requestModelFrame()
            mainHandler.postDelayed(this, MODEL_FRAME_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
                // 悬浮窗点「识别」时未授权，授权成功后自动开启定时识别。
                if (OcrState.requestPeriodicAfterAuth) {
                    OcrState.requestPeriodicAfterAuth = false
                    setPeriodicEnabled(true)
                }
                // 悬浮窗点「模型识别」时未授权，授权成功后自动开启模型识别。
                if (OcrState.requestModelAfterAuth) {
                    OcrState.requestModelAfterAuth = false
                    setModelEnabled(true)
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
                    CapturePermissionActivity.launch(this)
                }
            }
            ACTION_SET_MODEL -> {
                startAsForeground()
                val enabled = intent.getBooleanExtra(EXTRA_ENABLED, false)
                if (isRunning && capture?.isPrepared == true) {
                    setModelEnabled(enabled)
                } else if (enabled) {
                    OcrState.requestModelAfterAuth = true
                    OcrState.setModelEnabled(true)
                    CapturePermissionActivity.launch(this)
                }
            }
        }
        return START_STICKY
    }

    /** 开启/关闭定时识别。开启时立即识别一次，之后按间隔轮询。 */
    private fun setPeriodicEnabled(enabled: Boolean) {
        if (enabled && OcrState.isModelEnabled) {
            StateLog.log(this, "开启定时识别：自动关闭模型识别")
            setModelEnabled(false)
        }
        mainHandler.removeCallbacks(periodicRunnable)
        replayPipeline.cancelPendingSwipeUp()
        if (enabled) {
            // 流水线复位：丢弃判定线程旧状态，并由帧线程清空指纹窗口、清零 72 帧计数。
            replayPipeline.resetJudgeState()
            if (capture?.postToFrameThread({ resetReplayFrameState() }) != true) {
                resetReplayFrameState()
            }
            OcrState.setVideoFinished(false)
        }
        OcrState.setPeriodicEnabled(enabled)
        if (enabled && isRunning && capture?.isPrepared == true) {
            UBoxTaskStateBridge.setStatus("识别已开启，每 ${KUAISHOU_REPLAY_INTERVAL_MS}ms 取帧")
            StateLog.log(this, "识别已开启，每 ${KUAISHOU_REPLAY_INTERVAL_MS}ms 取帧，每 2 帧识别一次（约 1 秒）")
            periodicRunnable.run()
        } else if (!enabled) {
            // 立即取消在途取帧、待执行的延迟上滑并清掉识别中状态，不等旧帧回调。
            capture?.cancelPendingRequest()
            cancelPendingLiveRoomSwipe()
            ocrWorker?.cancelPending()
            OcrState.setRecognizing(false)
            UBoxTaskStateBridge.setStatus("识别已关闭")
            StateLog.log(this, "识别已关闭")
        }
    }

    /**
     * 开启/关闭模型识别（MobileCLIP2-S2，PC 侧 PyTorch 服务）。与定时识别互斥，避免两条链路同时上滑。
     * 开启后每秒取一帧；连续 3 帧非年轻女性立即上滑，或 16 帧窗口内未出现连续 3 帧非年轻女性时正常上滑；
     * 上滑后清空累计结果重新计数。
     */
    private fun setModelEnabled(enabled: Boolean) {
        mainHandler.removeCallbacks(modelRunnable)
        modelSessionId++
        resetModelFrameCounters()
        if (enabled && OcrState.isPeriodicEnabled) {
            StateLog.log(this, "开启模型识别：自动关闭定时识别")
            setPeriodicEnabled(false)
        }
        OcrState.setModelEnabled(enabled)
        if (enabled && isRunning && capture?.isPrepared == true) {
            lastModelErrorLogMs = 0L
            UBoxTaskStateBridge.setStatus("模型识别已开启，每 ${MODEL_FRAME_INTERVAL_MS}ms 取 1 帧")
            StateLog.log(
                this,
                "模型识别已开启：每 ${MODEL_FRAME_INTERVAL_MS}ms 取 1 帧，连续 $MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES 帧非年轻女性立即上滑，或 ${MODEL_SWIPE_WINDOW_FRAMES} 帧内无连续 $MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES 帧非年轻女性则正常上滑"
            )
            modelRunnable.run()
        } else if (!enabled) {
            capture?.cancelPendingRequest()
            UBoxTaskStateBridge.setStatus("模型识别已关闭")
            StateLog.log(this, "模型识别已关闭")
        }
    }

    private fun resetModelFrameCounters() {
        modelFrameIndex = 0
        modelConsecutiveNonYoungWoman = 0
    }

    /** 取一帧交给模型链路；停止/切换会话后到达的旧帧直接丢弃。 */
    private fun requestModelFrame() {
        val manager = capture
        if (manager == null || !manager.isPrepared) {
            Log.w(TAG, "requestModelFrame: no projection")
            return
        }
        val session = modelSessionId
        manager.captureOneFrame { image ->
            if (!OcrState.isModelEnabled || session != modelSessionId) {
                image.close()
                return@captureOneFrame
            }
            handleModelFrame(image, session)
        }
    }

    /** 帧线程：RGBA Image 降采样成 Bitmap 后立即释放原图，再移交模型推理线程压 JPEG/发 HTTP。 */
    private fun handleModelFrame(image: Image, session: Long) {
        val bitmap = try {
            if (!OcrState.isModelEnabled || session != modelSessionId) return
            ocrEngine?.prepareBitmap(image, MODEL_IMAGE_SCALE)
        } catch (e: Exception) {
            Log.w(TAG, "model frame convert failed: ${e.message}")
            null
        } finally {
            image.close()
        }
        if (bitmap == null) return
        if (!OcrState.isModelEnabled || session != modelSessionId) {
            bitmap.recycle()
            return
        }
        val worker = modelWorker
        if (worker == null) {
            bitmap.recycle()
            return
        }
        if (!worker.submit(bitmap, session)) {
            Log.d(TAG, "model frame skipped: previous inference still running")
        }
    }

    /** 主线程：记录每帧判定结果、累计连续帧，命中条件则上滑并清空缓存结果。 */
    private fun handleModelResult(session: Long, result: ModelFrameResult) {
        if (!isRunning || !OcrState.isModelEnabled || session != modelSessionId) return
        lastModelErrorLogMs = 0L
        modelFrameIndex++
        if (result.isYoungWoman) {
            modelConsecutiveNonYoungWoman = 0
        } else {
            modelConsecutiveNonYoungWoman++
        }
        val label = if (result.isYoungWoman) "年轻女性" else "非年轻女性"
        val scoreText = if (result.score.isNaN()) "n/a" else String.format(Locale.US, "%.4f", result.score)
        StateLog.log(
            this,
            "模型识别第${modelFrameIndex}帧：$label（score=$scoreText，窗口${modelFrameIndex}/${MODEL_SWIPE_WINDOW_FRAMES}帧，非年轻女性连续${modelConsecutiveNonYoungWoman}/${MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES}帧，服务耗时${result.latencyMs}ms）"
        )
        UBoxTaskStateBridge.setStatus(
            "模型：$label $scoreText（窗口${modelFrameIndex}/${MODEL_SWIPE_WINDOW_FRAMES}，非年轻女性${modelConsecutiveNonYoungWoman}/${MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES}）"
        )
        when {
            !result.isYoungWoman && modelConsecutiveNonYoungWoman >= MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES ->
                triggerModelSwipe("连续${MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES}帧不是年轻女性")
            modelFrameIndex >= MODEL_SWIPE_WINDOW_FRAMES ->
                triggerModelSwipe("${MODEL_SWIPE_WINDOW_FRAMES}帧内无连续${MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES}秒非年轻女性帧")
        }
    }

    private fun triggerModelSwipe(reason: String) {
        val ok = UBoxAccessibilityService.requestSwipeUp()
        if (ok) {
            UBoxTaskStateBridge.setStatus("模型识别：$reason，已上滑")
            StateLog.log(this, "模型识别上滑：原因=$reason，已执行上滑")
        } else {
            UBoxTaskStateBridge.setStatus("模型识别：$reason，但无障碍服务未就绪，上滑失败")
            StateLog.log(this, "模型识别上滑：原因=$reason，上滑失败（无障碍服务未就绪）")
        }
        // 上滑后（含失败）丢弃本轮累计与在途旧帧结果，新一轮从 0 重新计数。
        modelSessionId++
        resetModelFrameCounters()
        StateLog.log(this, "模型识别：已清空缓存的帧判断结果，重新计数（触发原因=$reason）")
    }

    private fun handleModelError(session: Long, message: String) {
        if (!isRunning || !OcrState.isModelEnabled || session != modelSessionId) return
        val now = System.currentTimeMillis()
        if (now - lastModelErrorLogMs < MODEL_ERROR_LOG_INTERVAL_MS) return
        lastModelErrorLogMs = now
        StateLog.log(this, "模型推理失败：$message")
        UBoxTaskStateBridge.setStatus("模型服务异常：$message")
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
        if (modelWorker == null) {
            modelWorker = ModelRecognitionWorker(
                endpointProvider = { UBoxTaskState.modelInferUrl },
                onResult = { session, result -> mainHandler.post { handleModelResult(session, result) } },
                onError = { session, message -> mainHandler.post { handleModelError(session, message) } }
            )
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

    /** 复用已持有的投影截一帧 → 完播指纹 + OCR 识别。 */
    private fun requestCaptureFrame() {
        val manager = capture
        if (manager == null || !manager.isPrepared) {
            Log.w(TAG, "requestCaptureFrame: no projection")
            return
        }
        // 停止识别后，丢弃仍在途中的旧帧请求，避免旧帧继续触发识别/上滑。
        if (!OcrState.isPeriodicEnabled) manager.cancelPendingRequest()
        manager.captureOneFrame { image ->
            // 停止后到达的旧帧直接丢弃，避免继续 OCR / 触发上滑。
            if (!OcrState.isPeriodicEnabled) {
                image.close()
                return@captureOneFrame
            }
            handleFrame(image)
        }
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
        // 快手重播检测（唯一识别链路）：帧线程生成指纹、写入 64 秒窗口并清理过期帧，随后把帧指纹发给
        // 判定线程做完了判定（循环点 / 连续静止）；「点击进入直播间」/「短剧」口令 OCR 不在
        // 帧线程同步做，而是把图像转成 Bitmap 后每 2 帧移交一次专用 OCR 线程（UBoxOcr）识别（约 1 秒），
        // 帧线程只负责取帧 + 指纹 + 转码 + 投递，避免 ~700ms 全屏 OCR 阻塞取帧、饿死静止检测。
        try {
            // 72 帧兜底：取满帧数仍未收到完播判定信号，直接在帧线程按完播处理
            //（清空指纹窗口并信号动作线程立即上滑）。
            replayFrameCount++
            if (replayFrameCount >= REPLAY_FRAME_LIMIT && !OcrState.isVideoFinished) {
                val elapsedText = playbackElapsedSeconds()?.let { "（已播 ${it}s）" } ?: ""
                // 兜底前宽松救援扫描：窗口内找到疑似循环证据就分类标注，
                // 区分「指纹不稳漏判」与「真的没有循环（长视频/内容变化大）」。
                val rescue = videoEndDetector.rescueScan()
                val kindText = if (rescue != null) {
                    "，但窗口内疑似循环（$rescue），按指纹不稳处理"
                } else {
                    "，窗口内无循环证据，按无循环处理"
                }
                onVideoFinished("已取满 $REPLAY_FRAME_LIMIT 帧仍未检测到完播$kindText，按完播处理$elapsedText")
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
            // OCR 每 2 帧一次（2fps 取帧节拍下约 1 秒，与原 1 秒识别频率一致）：全屏 OCR ~500-700ms，
            // 每帧都做会让 OCR 线程满载积压丢帧；弹窗通常持续数秒，1 秒频率足够检出。
            val worker = ocrWorker
            if (worker != null && replayFrameCount % 2 == 0) {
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
     * 完播确认（判定线程命中循环/静止，或帧线程取满 72 帧兜底）：停止本轮轮询，
     * 信号帧线程清空指纹窗口，帧线程清完窗口后信号动作线程立即上滑切下一条。
     */
    private fun onVideoFinished(reason: String) {
        if (OcrState.isVideoFinished) return
        OcrState.setVideoFinished(true)
        UBoxTaskStateBridge.setStatus("$reason，即将上滑")
        StateLog.log(this, "完播处理：$reason")
        // 视频即将被切走：取消仍排给本视频的直播间延迟上滑，避免与完播上滑抢跑连滑两次。
        cancelPendingLiveRoomSwipe()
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

    override fun onDestroy() {
        mainHandler.removeCallbacks(periodicRunnable)
        mainHandler.removeCallbacks(modelRunnable)
        modelSessionId++
        OcrState.setModelEnabled(false)
        OcrState.requestModelAfterAuth = false
        replayPipeline.cancelPendingSwipeUp()
        cancelPendingLiveRoomSwipe()
        OcrState.setPeriodicEnabled(false)
        busy.set(false)
        capture?.release()
        capture = null
        modelWorker?.shutdown()
        modelWorker = null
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
            .setContentTitle("UBox 截屏识别")
            .setContentText("截屏权限已就绪，可通过悬浮窗「识别」开启")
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
        /** 快手重播检测轮询间隔：500ms（2fps）。采样密度翻倍：周期扫描确认提前约 1.5 秒、
         *  候选确认间隔减半；静止检测与兜底帧数已随之重调（见 VideoEndDetector、REPLAY_FRAME_LIMIT）。 */
        private const val KUAISHOU_REPLAY_INTERVAL_MS = 500L
        /** 识别到口令/短剧弹窗后的上滑延迟（12 秒），给用户留时间点击「跳过」或「看完」。 */
        private const val OCR_PROMPT_SWIPE_DELAY_MS = 12_000L
        /** 72 帧兜底：帧线程取满该帧数（500ms 节拍下约 36 秒，与原 37 帧/1 秒语义一致）
         *  仍未收到完播判定信号则按完播处理。 */
        private const val REPLAY_FRAME_LIMIT = 72
        /** 消极触发完播判定：取满该帧数后每多一帧才投递一次判定信号。 */
        private const val FINISH_CHECK_START_FRAME = 6
        /** 取帧被暂停时的复查间隔（越短越能快速恢复，但不能太密）。 */
        private const val CAPTURE_SUSPEND_RECHECK_MS = 100L
        /** 直播间口令 OCR 前把画面缩到的比例，降低识别开销。 */
        private const val LIVE_ROOM_OCR_SCALE = 0.4f
        /** 命中直播间弹窗后再次允许上滑的最小间隔。 */
        private const val LIVE_ROOM_SWIPE_COOLDOWN_MS = 5_000L
        /** 模型识别取帧节拍：1 秒 1 帧。 */
        private const val MODEL_FRAME_INTERVAL_MS = 1_000L
        /** 每轮最多观察这么多帧；期间未出现连续非年轻女性帧则在窗口结束时正常上滑。 */
        private const val MODEL_SWIPE_WINDOW_FRAMES = 16
        /** 连续这么多帧判定为非年轻女性则立即上滑（1 帧/秒，即连续 3 秒；当前内容已不是目标）。 */
        private const val MODEL_SWIPE_NON_YOUNG_WOMAN_FRAMES = 3
        /** 模型输入前的画面缩放比例：MobileCLIP2-S2 最终只取 256x256，缩到 0.4 足够且减少 JPEG 传输。 */
        private const val MODEL_IMAGE_SCALE = 0.4f
        /** 模型服务异常的日志节流间隔。 */
        private const val MODEL_ERROR_LOG_INTERVAL_MS = 5_000L
        const val ACTION_START = "com.sakura.ubox.ocr.START"
        const val ACTION_STOP = "com.sakura.ubox.ocr.STOP"
        const val ACTION_SET_PERIODIC = "com.sakura.ubox.ocr.SET_PERIODIC"
        const val ACTION_SET_MODEL = "com.sakura.ubox.ocr.SET_MODEL"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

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

        /** 从外部开启/关闭模型识别。 */
        fun setModelEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_SET_MODEL
                putExtra(EXTRA_ENABLED, enabled)
            }
            context.startForegroundService(intent)
        }
    }
}