package com.sakura.ubox.ocr

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/** 一帧的模型判定结果，字段与 tools/mobileclip2/server.py 的 /infer 响应一致。 */
data class ModelFrameResult(
    val isYoungWoman: Boolean,
    val label: String,
    val score: Double,
    val latencyMs: Long
)

/**
 * 模型识别工作线程（UBoxModelInfer）：把帧线程交来的 Bitmap 压成 JPEG，POST 给本机 Python
 * MobileCLIP2-S2 服务。同一时刻只允许一帧在途，推理期间新帧直接回收丢弃，不排队积压。
 * 回调在推理线程上执行，调用方需自行切回主线程；sessionId 原样回传用于丢弃过期结果。
 */
class ModelRecognitionWorker(
    private val endpointProvider: () -> String,
    private val onResult: (sessionId: Long, result: ModelFrameResult) -> Unit,
    private val onError: (sessionId: Long, message: String) -> Unit
) {
    private val thread = HandlerThread("UBoxModelInfer").apply { start() }
    private val handler = Handler(thread.looper)
    private val busy = AtomicBoolean(false)

    @Volatile
    private var stopped = false

    /**
     * 帧线程调用：移交 Bitmap 所有权。返回 false 表示上一帧仍在推理，本帧已被回收丢弃。
     * 无论成功、失败还是丢弃，Bitmap 都由本类负责 recycle。
     */
    fun submit(bitmap: Bitmap, sessionId: Long): Boolean {
        if (stopped) {
            bitmap.recycle()
            return false
        }
        if (!busy.compareAndSet(false, true)) {
            bitmap.recycle()
            return false
        }
        val posted = handler.post {
            try {
                if (!stopped) {
                    val jpeg = compressToJpeg(bitmap)
                    val result = requestInference(jpeg)
                    if (!stopped) onResult(sessionId, result)
                }
            } catch (e: Exception) {
                if (!stopped) onError(sessionId, e.message ?: e.javaClass.simpleName)
            } finally {
                bitmap.recycle()
                busy.set(false)
            }
        }
        if (!posted) {
            bitmap.recycle()
            busy.set(false)
            return false
        }
        return true
    }

    fun shutdown() {
        stopped = true
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        runCatching { thread.join(SHUTDOWN_JOIN_TIMEOUT_MS) }
    }

    private fun compressToJpeg(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, MODEL_JPEG_QUALITY, out)) {
            throw IllegalStateException("JPEG 压缩失败")
        }
        return out.toByteArray()
    }

    private fun requestInference(jpeg: ByteArray): ModelFrameResult {
        val endpoint = endpointProvider().trim()
        if (endpoint.isEmpty()) throw IllegalArgumentException("模型服务地址为空")
        val conn = (URL(endpoint).openConnection() as? HttpURLConnection)
            ?: throw IllegalArgumentException("模型服务地址必须是 http(s) URL")
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.useCaches = false
            conn.setRequestProperty("Content-Type", "image/jpeg")
            conn.setFixedLengthStreamingMode(jpeg.size)
            conn.outputStream.use { it.write(jpeg) }

            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            if (code !in 200..299) {
                val detail = runCatching { JSONObject(body).optString("error") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: body.take(200).replace('\n', ' ')
                throw IllegalStateException("HTTP $code $detail")
            }
            val json = JSONObject(body)
            if (!json.has("is_young_woman")) throw IllegalStateException("响应缺少 is_young_woman 字段")
            val isYoungWoman = json.getBoolean("is_young_woman")
            return ModelFrameResult(
                isYoungWoman = isYoungWoman,
                label = json.optString("label").ifBlank { if (isYoungWoman) "年轻女性" else "非年轻女性" },
                score = json.optDouble("score", Double.NaN),
                latencyMs = json.optDouble("latency_ms", 0.0).toLong()
            )
        } finally {
            conn.disconnect()
        }
    }

    private companion object {
        private const val MODEL_JPEG_QUALITY = 80
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L
    }
}
