package com.sakura.ubox.ocr

import android.media.Image
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * 专用 OCR 工作线程（UBoxOcr）：帧线程把图像移交过来，由本线程持续做识别。
 *
 * 帧线程（UBoxImageReader）只负责取帧 + dHash 指纹 + 投递判定，不再同步做 OCR，
 * 避免 ~700ms 的全屏识别阻塞取帧、饿死静止检测。图像所有权随 [submit] 移交本线程，
 * 由本线程负责关闭（处理完或丢弃时）。
 *
 * 收件箱「最新帧优先」：识别期间新到的帧会顶替并关闭尚未处理的旧帧，保证本线程
 * 始终处理最新画面、不积压。识别回调 [onTexts] 在 OCR 线程上执行。
 */
class OcrWorker(
    private val engine: OcrEngine,
    private val scale: Float,
    /** OCR 线程上回调：一帧识别出的文本列表。 */
    private val onTexts: (List<RecognizedText>) -> Unit,
) {

    private val thread = HandlerThread("UBoxOcr").apply { start() }
    private val handler = Handler(thread.looper)

    private val lock = Any()

    /** 待处理 / 处理中暂存的最新一帧；仅在本线程或 [lock] 内访问。 */
    private var mailbox: Image? = null

    @Volatile
    private var stopped = false

    /**
     * 帧线程调用：把一帧移交给 OCR 线程。移交后图像所有权归本类，无论处理还是丢弃
     * 都会被关闭，调用方不得再 close。服务已停止时直接关闭并返回。
     */
    fun submit(image: Image) {
        if (stopped) {
            image.close()
            return
        }
        val replaced: Image?
        synchronized(lock) {
            replaced = mailbox
            mailbox = image
        }
        replaced?.close()
        handler.post(drainTask)
    }

    private val drainTask = Runnable {
        val img: Image?
        synchronized(lock) {
            img = mailbox
            mailbox = null
        }
        if (img == null) return@Runnable
        if (stopped) {
            img.close()
            return@Runnable
        }
        try {
            onTexts(engine.recognize(img, scale))
        } catch (e: Exception) {
            Log.w(TAG, "ocr frame failed: ${e.message}")
        } finally {
            img.close()
        }
    }

    /** 丢弃尚未处理的帧（停止定时识别 / 切换模式时调用，避免旧帧在新会话里误触发上滑）。 */
    fun cancelPending() {
        handler.post {
            synchronized(lock) {
                mailbox?.close()
                mailbox = null
            }
        }
    }

    /** 关停 OCR 线程（仅服务销毁时调用）：不再接收新帧，关闭暂存帧，线程安全退出。 */
    fun shutdown() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        handler.post {
            synchronized(lock) {
                mailbox?.close()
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
