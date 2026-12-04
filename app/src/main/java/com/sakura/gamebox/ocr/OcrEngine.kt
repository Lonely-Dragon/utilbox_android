package com.sakura.gamebox.ocr

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.util.Log
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCR
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.model.OCRRunResult
import com.paddle.ocr.util.OpenCVUtils
import kotlinx.coroutines.runBlocking

/**
 * PaddleOCR（官方 Android ONNX SDK，PP-OCRv6_small 离线模型）文字识别。
 *
 * 模型放在 assets/models 下：
 *  - models/det/inference.onnx
 *  - models/rec/inference.onnx
 *  - models/rec/inference.yml
 * 首次识别时加载，之后复用。recognize() 为同步方法，阻塞当前工作线程，
 * 只能在 ImageReader / 协程 IO 线程调用，不能放在主线程。
 */
class OcrEngine(context: Context) {
    private val appContext = context.applicationContext
    private val initLock = Any()
    private val recognizeLock = Any()

    @Volatile
    private var engine: PaddleOCR? = null

    @Volatile
    private var initFailed = false

    private fun ensureInit(): PaddleOCR? {
        engine?.let { return it }
        synchronized(initLock) {
            engine?.let { return it }
            if (initFailed) return null
            return try {
                if (!OpenCVUtils.init(appContext)) {
                    initFailed = true
                    Log.e(TAG, "OpenCV init failed")
                    return null
                }
                val started = System.currentTimeMillis()
                val created = runBlocking {
                    PaddleOCR.create(
                        context = appContext,
                        config = PaddleOCRConfig(
                            // 默认配置不缩小大图；手机整屏 1080x2400 会直接送入检测，
                            // 这里限制最长边 960，兼顾速度与按钮文字精度。
                            detLimitSideLen = 960,
                            detLimitType = "max",
                            detMaxSideLimit = 1600,
                            // 0.6 会放进大量单字噪声框（冈/区/X），每个都要多跑一次 rec。
                            detBoxThresh = 0.65f,
                            // 默认 recBatchSize=1 时每个文字框单独跑一次 rec 推理，
                            // 战场画面 80~95 个文字块会让单帧涨到 5~11s。
                            // 模型 rec 输入 batch 维是动态的，这里按批推理降低 session.run 次数。
                            recBatchSize = 8,
                        ),
                        // XNNPACK EP 在 ORT 1.32 + 动态 shape 下首轮推理就 SIGSEGV
                        // （libonnxruntime.so 内 SEGV_ACCERR），实测不可用，保持关闭。
                        engineConfig = EngineConfig(numThreads = 6, useXnnpack = false),
                        detModelAssetPath = "models/det/inference.onnx",
                        recModelAssetPath = "models/rec/inference.onnx",
                        recConfigAssetPath = "models/rec/inference.yml",
                    )
                }
                engine = created
                Log.d(
                    TAG,
                    "PP-OCRv6_small initialized in ${System.currentTimeMillis() - started}ms"
                )
                created
            } catch (t: Throwable) {
                initFailed = true
                Log.e(TAG, "PP-OCRv6_small init failed: ${t.message}", t)
                null
            }
        }
    }

    /**
     * 识别一帧图像，返回文字块（坐标为旋转后图像中的像素，与屏幕坐标一致）。
     * @param image ImageReader 提供的 RGBA_8888 图像，调用方负责在返回后 close()。
     */
    fun recognize(image: Image): List<RecognizedText> = recognize(image, 1f)

    /**
     * 与 [recognize] 相同，但可在 OCR 前把画面等比缩小（如 0.5 倍）以降低耗时。
     */
    fun recognize(image: Image, scale: Float): List<RecognizedText> {
        val bitmap = toBitmap(image, scale) ?: return emptyList()
        return try {
            recognize(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * 识别已经解码好的 Bitmap。
     * 图标匹配与文字 OCR 需要同一帧时，调用方先用 [toBitmap] 拿 Bitmap，
     * 再分别做灰度模板匹配和这里的方法，避免重复解码 Image。
     */
    fun recognize(bitmap: Bitmap): List<RecognizedText> {
        val ocr = ensureInit() ?: return emptyList()
        return try {
            synchronized(recognizeLock) {
                val result = runBlocking { ocr.recognize(bitmap) }
                val items = result.results.mapNotNull { line ->
                    val points = line.box.points
                    if (points.isEmpty()) return@mapNotNull null
                    var left = Float.MAX_VALUE
                    var top = Float.MAX_VALUE
                    var right = Float.MIN_VALUE
                    var bottom = Float.MIN_VALUE
                    for (p in points) {
                        left = minOf(left, p.x)
                        top = minOf(top, p.y)
                        right = maxOf(right, p.x)
                        bottom = maxOf(bottom, p.y)
                    }
                    RecognizedText(
                        text = line.text.trim(),
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom
                    )
                }.filter { it.text.isNotEmpty() }
                Log.d(
                    TAG,
                    "PP-OCRv6_small recognized ${items.size} blocks in ${result.totalTimeMs}ms"
                )
                logBreakdown(result)
                items
            }
        } catch (t: Throwable) {
            Log.w(TAG, "PP-OCRv6_small recognize failed: ${t.message}", t)
            emptyList()
        }
    }

    /**
     * 分段耗时日志。脚本模式下战场画面文字块能到 80~95 个，单帧会涨到 5~11s，
     * 只看总耗时无法判断是 det 还是 rec 占大头，所以把各阶段单独打出来。
     */
    private fun logBreakdown(result: OCRRunResult) {
        // 不要用 Log.isLoggable(TAG, Log.DEBUG) 兜门：默认最低级别是 INFO，
        // 它恒返回 false，会把这条日志整个吞掉（而 Log.d 本身是能打出来的）。
        Log.d(
            TAG,
            "ocr breakdown: det[pre=${result.detPreprocessMs} inf=${result.detInferenceMs} " +
                "post=${result.detPostprocessMs}] rec[pre=${result.recPreprocessMs} " +
                "inf=${result.recInferenceMs} post=${result.recPostprocessMs}] " +
                "overhead=${result.pipelineOverheadMs} lines=${result.lineCount} " +
                "detIn=${result.detInputShape} recIn=${result.recInputShapes.size}"
        )
    }

    /**
     * RGBA_8888 的 Image → Bitmap。
     * 注意 rowStride 可能大于 width*4（存在行尾 padding），必须按实际 stride 拷贝后再裁剪。
     * 返回的 Bitmap 由调用方负责 recycle()。
     */
    fun toBitmap(image: Image, scale: Float = 1f): Bitmap? {
        return try {
            val width = image.width
            val height = image.height
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + rowPadding / pixelStride

            buffer.rewind()
            val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)

            // 镜像缓冲已经是用户看到的画面朝向，无需再按 rotation 旋转。
            val cropped = if (paddedWidth != width) {
                Bitmap.createBitmap(padded, 0, 0, width, height).also { padded.recycle() }
            } else {
                padded
            }
            if (scale < 1f) {
                val w = (width * scale).toInt().coerceAtLeast(1)
                val h = (height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(cropped, w, h, true).also { cropped.recycle() }
            } else {
                cropped
            }
        } catch (e: Exception) {
            Log.w(TAG, "Image -> Bitmap failed: ${e.message}", e)
            null
        }
    }

    fun close() {
        val current = engine ?: return
        engine = null
        runCatching { runBlocking { current.release() } }
    }

    companion object {
        private const val TAG = "OcrEngine"
    }
}
