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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MediaProjection 截屏管理器（常驻 VirtualDisplay 版）。
 *
 * 关键约束：Android 14+ 起，同一个 MediaProjection 实例**只允许 createVirtualDisplay 一次**，
 * 重复调用会抛
 * `SecurityException: Don't take multiple captures by invoking MediaProjection#createVirtualDisplay multiple times on the same instance.`
 * 因此这里在 [prepare] 时一次性创建 VirtualDisplay + ImageReader 并全程保活，
 * 点 OCR 时只是从常驻的 ImageReader 里取一帧，不再重建。
 *
 * 取帧策略：优先直接取队列里最新的一帧（屏幕静止时无需等待新帧）；队列为空才等 onImageAvailable，
 * 并带超时兜底，避免画面静止不再产帧时 capturing 永久卡在 true 导致点击 OCR 卡死。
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
    private val capturing = AtomicBoolean(false)

    /** 当前等待中的取帧请求；为空表示空闲（不消费帧）。 */
    @Volatile
    private var pendingFrame: ((image: Image) -> Unit)? = null

    @Volatile
    private var pendingDelivered: (() -> Unit)? = null

    /** 投影被系统/用户停止时的回调（例如用户点了「停止投放」）。 */
    @Volatile
    private var onProjectionStopped: (() -> Unit)? = null

    /** 取帧超时兜底：静止画面下 ImageReader 可能不再产出新帧，必须强制复位 capturing 并回调交付。 */
    private val deliveryTimeout = Runnable {
        if (!capturing.get()) return@Runnable
        Log.w(TAG, "captureOneFrame: delivery timeout, force reset")
        pendingFrame = null
        completeCapture()
    }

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
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, MAX_IMAGES)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            // 运行在 HandlerThread 上：任何未捕获异常都会杀掉整个进程，必须整体兜住。
            val cb = pendingFrame ?: return@setOnImageAvailableListener
            pendingFrame = null
            workerHandler?.removeCallbacks(deliveryTimeout)
            var image: Image? = null
            try {
                image = r.acquireLatestImage()
                if (image != null) safeDeliver(cb, image)
            } catch (e: Exception) {
                Log.w(TAG, "frame callback failed: ${e.message}", e)
            } catch (t: Throwable) {
                Log.w(TAG, "frame callback crashed: ${t.message}", t)
            } finally {
                runCatching { image?.close() }
                completeCapture()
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
     * 优先直接交付队列里最新的一帧（静止画面无需等新帧）；队列为空才等待，且带超时兜底。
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
        // 上一次请求可能因画面静止卡住：强制完成后再接新请求，绝不让 capturing 永久为 true。
        if (capturing.get()) {
            Log.w(TAG, "captureOneFrame: previous capture stuck, forcing previous delivery")
            handler.removeCallbacks(deliveryTimeout)
            pendingFrame = null
            completeCapture()
        }
        capturing.set(true)
        pendingDelivered = onDelivered
        handler.post {
            var latest: Image? = null
            try {
                // 排空积压帧，保留最新一帧直接交付；避免「flush 完等新帧」在静止画面下永远等不到。
                while (true) {
                    val img = runCatching { reader.acquireLatestImage() }.getOrNull() ?: break
                    latest?.close()
                    latest = img
                }
                if (latest != null) {
                    pendingFrame = null
                    safeDeliver(onFrame, latest)
                    runCatching { latest?.close() }
                    latest = null
                    completeCapture()
                } else {
                    // 队列为空：等下一帧并设置超时兜底。画面静止时该分支会高频出现，日志降级避免刷屏。
                    pendingFrame = onFrame
                    handler.postDelayed(deliveryTimeout, FRAME_TIMEOUT_MS)
                }
            } catch (e: Exception) {
                Log.w(TAG, "captureOneFrame failed: ${e.message}", e)
                pendingFrame = null
                completeCapture()
            } finally {
                runCatching { latest?.close() }
            }
        }
    }

    /** 交付一帧给业务回调，整体兜底防止回调异常杀进程。图片关闭由调用方负责。 */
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
        if (!capturing.get()) return
        workerHandler?.removeCallbacks(deliveryTimeout)
        pendingFrame = null
        pendingDelivered = null
        capturing.set(false)
    }

    /** 复位取帧状态并回调交付完成（可能来自正常交付或超时兜底）。 */
    private fun completeCapture() {
        capturing.set(false)
        val delivered = pendingDelivered
        pendingDelivered = null
        runCatching { delivered?.invoke() }
    }

    /** 彻底释放投影权限与所有资源（仅在服务销毁或投影失效时调用）。 */
    fun release() {
        clearProjection(stopProjection = true)
    }

    private fun clearProjection(stopProjection: Boolean) {
        workerHandler?.removeCallbacks(deliveryTimeout)
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        pendingFrame = null
        pendingDelivered = null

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
        capturing.set(false)
        if (stopProjection && proj != null) {
            runCatching { proj.stop() }
        }
        Log.d(TAG, "projection resources released")
    }

    val isPrepared: Boolean get() = projection != null && virtualDisplay != null
    val isCapturing: Boolean get() = capturing.get()

    companion object {
        private const val TAG = "ScreenCaptureManager"
        private const val VIRTUAL_DISPLAY_NAME = "UBoxCapture"
        private const val MAX_IMAGES = 2
        private const val FRAME_TIMEOUT_MS = 3_000L
    }
}
