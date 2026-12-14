package com.sakura.ubox.ocr

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * 专用 OCR 工作线程（UBoxOcr）：帧线程把图像转成 Bitmap 后移交过来，由本线程持续识别。
 *
 * 帧线程（UBoxImageReader）只负责取帧 + dHash 指纹 + 转 Bitmap + 投递判定，不再同步做 OCR；
 * 原 Image 在帧线程转完 Bitmap 后立即 close，绝不长期占用 ImageReader 的有限缓冲（否则
 * 生产者无缓冲可写、帧流饿死）。识别用 [engine] 的 [recognizeBitmap]，Bitmap 所有权随
 * [submit] 移交本线程，由本线程负责 recycle（处理或丢弃时）。
 *
 * 收件箱「最新帧优先」：识别期间新到的帧会 recycle 掉尚未处理的旧 Bitmap，保证本线程
 * 始终处理最新画面、不积压。识别回调 [onTexts] 在 OCR 线程上执行。
 */
class OcrWorker(
    private val engine: OcrEngine,
    /** Bitmap 相对屏幕的缩放比例，用于把识别坐标除回屏幕坐标。 */
    private val scale: Float,
    /** OCR 线程上回调：一帧识别出的文本列表。 */
    private val onTexts: (List<RecognizedText>) -> Unit,
) {

    private val thread = HandlerThread("UBoxOcr").apply { start() }
    private val handler = Handler(thread.looper)

    private val lock = Any()

    /** 待处理 / 处理中暂存的最新 Bitmap；仅在本线程或 [lock] 内访问。 */
    private var mailbox: Bitmap? = null

    @Volatile
    private var stopped = false

    /**
     * 帧线程调用：把一帧的 Bitmap 移交给 OCR 线程。移交后 Bitmap 所有权归本类，
     * 无论处理还是丢弃都会被 recycle，调用方不得再 recycle。服务已停止时直接回收。
     */
    fun submit(bitmap: Bitmap) {
        if (stopped) {
            bitmap.recycle()
            return
        }
        val replaced: Bitmap?
        synchronized(lock) {
            replaced = mailbox
            mailbox = bitmap
        }
        replaced?.recycle()
        handler.post(drainTask)
    }

    private val drainTask = Runnable {
        val bmp: Bitmap?
        synchronized(lock) {
            bmp = mailbox
            mailbox = null
        }
        if (bmp == null) return@Runnable
        if (stopped) {
            bmp.recycle()
            return@Runnable
        }
        try {
            onTexts(engine.recognizeBitmap(bmp, scale))
        } catch (e: Exception) {
            Log.w(TAG, "ocr frame failed: ${e.message}")
        } finally {
            bmp.recycle()
        }
    }

    /** 丢弃尚未处理的帧（停止定时识别 / 切换模式时调用，避免旧帧在新会话里误触发上滑）。 */
    fun cancelPending() {
        handler.post {
            synchronized(lock) {
                mailbox?.recycle()
                mailbox = null
            }
        }
    }

    /** 关停 OCR 线程（仅服务销毁时调用）：不再接收新帧，回收暂存帧，线程安全退出。 */
    fun shutdown() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        handler.post {
            synchronized(lock) {
                mailbox?.recycle()
                mailbox = null
            }
        }
        thread.quitSafely()
        // 等待可能正在执行的 recognize 结束再返回，避免调用方（onDestroy）紧接着 close
        // OcrEngine 与它竞争。主线程在此短暂阻塞（通常 <1s），服务销毁时可接受。
        runCatching { thread.join(SHUTDOWN_JOIN_TIMEOUT_MS) }
    }

    private companion object {
        private const val TAG = "OcrWorker"

        /** shutdown() 等待 OCR 线程退出的上限（毫秒），防止正在进行的 recognize 与引擎关闭竞争。 */
        private const val SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L
    }
}
