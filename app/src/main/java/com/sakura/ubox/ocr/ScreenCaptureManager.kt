package com.sakura.ubox.ocr

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.sakura.ubox.util.StateLog

/**
 * MediaProjection 截屏管理器（常驻 VirtualDisplay 版）。
 *
 * 关键约束：Android 14+ 起，同一个 MediaProjection 实例**只允许 createVirtualDisplay 一次**，
 * 重复调用会抛
 * `SecurityException: Don't take multiple captures by invoking MediaProjection#createVirtualDisplay multiple times on the same instance.`
 * 因此这里在 [prepare] 时一次性创建 VirtualDisplay + ImageReader 并全程保活，
 * 点 OCR 时只是从常驻的 ImageReader 里取一帧，不再重建。
 *
 * 取帧策略（常驻消费、保留最新帧）：ImageReader 回调**始终**排空队列、只把最新一帧留在
 * latestFrame，与「有没有取帧请求」完全解耦；请求到来时直接取走持有的最新帧立即交付，
 * 没有持有帧才登记等待请求并启动超时兜底。这样消除了旧版「请求等帧 → 队列为空 → 下个
 * 请求强制复位上一个」的取帧风暴（画面静止时曾每秒刷一条 `previous capture stuck`）。
 *
 * 帧饥饿诊断：生产者停止产帧（采集被系统掐断 / 画面完全静止）时，请求拿不到新帧，会打出
 * 节流 Log.w，并在每轮饥饿首次出现时写一条 StateLog，便于区分「采集已死」与「画面静止」。
 */
class ScreenCaptureManager(
    private val context: Context
) {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    /**
     * 最近一帧已产出但尚未被请求取走；null 表示当前无帧可取。
     * 仅在 workerHandler 线程访问（监听器与 captureOneFrame 的 post 块都跑在该线程），
     * @Volatile 只为 clearProjection 跨线程时可见。帧被交付时所有权移交给业务方
     * （handleFrame 负责 close），管理器侧不再重复 close。
     */
    @Volatile
    private var latestFrame: Image? = null

    /** 正在等待下一帧的取帧请求（latestFrame 为空时登记）；null 表示无等待请求。 */
    @Volatile
    private var pendingRequest: PendingRequest? = null

    /** 投影被系统/用户停止时的回调（例如用户点了「停止投放」）。 */
    @Volatile
    private var onProjectionStopped: (() -> Unit)? = null

    /** 最近一次产帧的时间戳，用于帧饥饿诊断。仅在 workerHandler 线程访问。 */
    private var lastFrameAtMs = 0L

    /** 累计消费的帧数，用于帧饥饿诊断。仅在 workerHandler 线程访问。 */
    private var frameCount = 0L

    /** 上一次帧饥饿 Log.w 的时间戳（节流用）。仅在 workerHandler 线程访问。 */
    private var lastStarvationLogMs = 0L

    /** 本轮帧饥饿是否已写过 StateLog（每轮只写一次；有新帧后复位）。 */
    private var starvationReported = false

    /** 取帧请求等不到帧的兜底：放弃并回调交付完成，同时上报帧饥饿。 */
    private val captureWaitTimeout = Runnable {
        val req = pendingRequest ?: return@Runnable
        pendingRequest = null
        reportFrameStarvation("帧请求等待 ${FRAME_TIMEOUT_MS}ms 仍无新帧")
        runCatching { req.onDelivered.invoke() }
    }

    private data class PendingRequest(
        val onFrame: (Image) -> Unit,
        val onDelivered: () -> Unit
    )

    /**
     * 持有投影权限并创建常驻 VirtualDisplay + ImageReader。整个过程只需调用一次，
     * 之后可长期复用，不再请求授权、也不再 createVirtualDisplay。
     */
    fun prepare(
        projection: MediaProjection,
        width: Int,
        height: Int,
        density: Int,
        onProjectionStopped: () -> Unit
    ) {
        release()
        this.projection = projection
        this.onProjectionStopped = onProjectionStopped
        workerThread = HandlerThread("UBoxImageReader").also { it.start() }
        val handler = workerThread?.looper?.let(::Handler)
        workerHandler = handler

        // Android 14+（targetSdk 34+）要求在 createVirtualDisplay 之前注册 Callback，
        // 否则抛 IllegalStateException: Must register a callback before starting capture。
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG, "projection stopped by system/user")
                clearProjection(stopProjection = false)
                onProjectionStopped()
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, handler)

        // 屏幕镜像的 VirtualDisplay 生产者输出 RGBA_8888；必须按同格式创建 ImageReader，
        // 否则 acquireLatestImage() 抛 UnsupportedOperationException（0x1 vs 0x23）。
        // maxImages 取 3：常驻保留最新帧会长期占用 1 个缓冲，留足余量避免生产者无空闲缓冲可写。
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            // 运行在 HandlerThread 上：任何未捕获异常都会杀掉整个进程，必须整体兜住。
            var image: Image? = null
            try {
                // 常驻消费：无论有无请求等待，都排空队列、只保留最新一帧。
                while (true) {
                    val next = runCatching { r.acquireLatestImage() }.getOrNull() ?: break
                    image?.close()
                    image = next
                }
            } catch (e: Exception) {
                Log.w(TAG, "frame consume failed: ${e.message}", e)
            } catch (t: Throwable) {
                Log.w(TAG, "frame consume crashed: ${t.message}", t)
            }
            if (image != null) {
                runCatching { latestFrame?.close() }
                latestFrame = image
                lastFrameAtMs = System.currentTimeMillis()
                frameCount++
                starvationReported = false
                // 有等待中的请求就立即交付；帧所有权移交给业务回调。
                val req = pendingRequest
                if (req != null) {
                    pendingRequest = null
                    workerHandler?.removeCallbacks(captureWaitTimeout)
                    latestFrame = null
                    deliver(req, image)
                }
            }
        }, handler)

        try {
            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            Log.d(TAG, "virtual display created (resident) ${width}x${height}")
        } catch (e: Exception) {
            // 令牌失效 / 重复创建都会走到这里，不能让异常冒到服务里崩进程。
            Log.w(TAG, "createVirtualDisplay failed: ${e.message}", e)
            clearProjection(stopProjection = false)
            onProjectionStopped()
        }
    }

    /**
     * 从常驻 ImageReader 取一帧。
     * 有持有的最新帧就直接交付（画面静止无需等新帧）；没有才登记等待请求并启动超时兜底。
     */
    fun captureOneFrame(
        onFrame: (image: Image) -> Unit,
        onDelivered: () -> Unit
    ) {
        val reader = imageReader
        val handler = workerHandler
        if (reader == null || handler == null || projection == null) {
            Log.w(TAG, "captureOneFrame: projection not prepared")
            onDelivered()
            return
        }
        handler.post {
            // 仍有等待中的请求时，新请求取代它（回调旧请求的交付完成，避免悬挂）。
            pendingRequest?.let { old -> runCatching { old.onDelivered.invoke() } }
            pendingRequest = null
            handler.removeCallbacks(captureWaitTimeout)

            val frame = latestFrame
            latestFrame = null
            if (frame != null) {
                deliver(PendingRequest(onFrame, onDelivered), frame)
            } else {
                noteNoFrameAvailable()
                pendingRequest = PendingRequest(onFrame, onDelivered)
                handler.postDelayed(captureWaitTimeout, FRAME_TIMEOUT_MS)
            }
        }
    }

    /** 交付一帧给业务回调，随后回调交付完成；图片关闭由业务方负责。 */
    private fun deliver(req: PendingRequest, image: Image) {
        safeDeliver(req.onFrame, image)
        runCatching { req.onDelivered.invoke() }
    }

    /** 交付一帧给业务回调，整体兜底防止回调异常杀进程。 */
    private fun safeDeliver(cb: (Image) -> Unit, image: Image) {
        try {
            cb(image)
        } catch (e: Exception) {
            Log.w(TAG, "frame callback failed: ${e.message}", e)
        } catch (t: Throwable) {
            Log.w(TAG, "frame callback crashed: ${t.message}", t)
        }
    }

    /** 撤销尚未完成的取帧请求，避免旧帧/超时回调继续触发识别或弹框。 */
    fun cancelPendingRequest() {
        workerHandler?.removeCallbacks(captureWaitTimeout)
        pendingRequest = null
    }

    /**
     * 把任务投递到取帧工作线程（UBoxImageReader，帧交付回调所在的同一线程），
     * 供需要与帧处理串行的业务（如清空指纹窗口）使用。
     * 投影未就绪 / 已释放时返回 false。
     */
    fun postToFrameThread(action: () -> Unit): Boolean {
        val handler = workerHandler ?: return false
        return handler.post(action)
    }

    /** 请求拿不到新鲜帧：若生产者已有一段时间没产帧，则上报帧饥饿（节流）。 */
    private fun noteNoFrameAvailable() {
        if (lastFrameAtMs == 0L) return  // 从未收到过帧，不算「饥饿」，避免误导。
        val gap = System.currentTimeMillis() - lastFrameAtMs
        if (gap < FRAME_STALE_MS) return  // 帧刚产出不久，短暂空档属正常。
        reportFrameStarvation("已 ${gap}ms 没有新帧")
    }

    /** 帧饥饿上报：节流 Log.w，并在每轮饥饿首次出现时写一条 StateLog。 */
    private fun reportFrameStarvation(detail: String) {
        val now = System.currentTimeMillis()
        if (now - lastStarvationLogMs >= FRAME_STARVATION_LOG_MS) {
            lastStarvationLogMs = now
            Log.w(TAG, "frame starvation: $detail（累计消费 $frameCount 帧）")
        }
        if (!starvationReported) {
            starvationReported = true
            runCatching { StateLog.log(context, "取帧诊断：$detail（累计消费 $frameCount 帧）") }
        }
    }

    /** 彻底释放投影权限与所有资源（仅在服务销毁或投影失效时调用）。 */
    fun release() {
        clearProjection(stopProjection = true)
    }

    private fun clearProjection(stopProjection: Boolean) {
        workerHandler?.removeCallbacks(captureWaitTimeout)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        runCatching { latestFrame?.close() }
        latestFrame = null
        pendingRequest = null

        val proj = projection
        val cb = projectionCallback
        if (proj != null && cb != null) {
            runCatching { proj.unregisterCallback(cb) }
        }
        projectionCallback = null
        projection = null
        onProjectionStopped = null
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        if (stopProjection && proj != null) {
            runCatching { proj.stop() }
        }
        Log.d(TAG, "projection resources released")
    }

    val isPrepared: Boolean get() = projection != null && virtualDisplay != null

    companion object {
        private const val TAG = "ScreenCaptureManager"
        private const val VIRTUAL_DISPLAY_NAME = "UBoxCapture"
        private const val MAX_IMAGES = 3
        private const val FRAME_TIMEOUT_MS = 3_000L
        /** 超过该时长没有新帧即认为生产者「停帧」，开始帧饥饿诊断。 */
        private const val FRAME_STALE_MS = 2_000L
        /** 帧饥饿 Log.w 的节流间隔（毫秒）。 */
        private const val FRAME_STARVATION_LOG_MS = 10_000L
    }
}