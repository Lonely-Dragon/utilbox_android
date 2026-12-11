package com.sakura.ubox.ocr

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.util.Log
import com.equationl.ncnnandroidppocr.OCR
import com.equationl.ncnnandroidppocr.bean.Device
import com.equationl.ncnnandroidppocr.bean.ImageSize
import com.equationl.ncnnandroidppocr.bean.ModelType

/**
 * PaddleOCR（ncnn，PP-OCRv5 离线模型）文字识别。
 *
 * ncnn 引擎的 so 按 16 KB 页大小对齐，兼容 Android 15+ 16 KB 设备。
 * 模型放在 assets 根目录（PP_OCRv5_mobile_*），首次识别时加载，之后复用。
 * recognize() 为同步方法，供 ImageReader 回调线程调用。
 */
class OcrEngine(context: Context) {
    private val ocr = OCR()
    private val assetManager = context.applicationContext.assets
    private val initLock = Any()
    @Volatile
    private var initialized = false

    /** 在工作线程确保模型已加载。 */
    private fun ensureInit(): Boolean {
        if (initialized) return true
        synchronized(initLock) {
            if (initialized) return true
            val result = ocr.initModelFromAssert(
                assetManager,
                ModelType.Mobile,
                ImageSize.Size720,
                Device.CPU
            )
            initialized = result.also {
                if (!it) Log.w(TAG, "PaddleOCR(ncnn) init failed")
            }
            Log.d(TAG, "PaddleOCR(ncnn) initialized=$initialized")
            return initialized
        }
    }

    /**
     * 识别一帧 YUV 图像，返回文字块（坐标为旋转后图像中的像素，与屏幕坐标一致）。
     * @param image ImageReader 提供的 YUV_420_888 图像，调用方负责在返回后 close()。
     */
    fun recognize(image: Image): List<RecognizedText> = recognize(image, 1f)

    /**
     * 与 [recognize] 相同，但可在 OCR 前把画面等比缩小（如 0.5 倍）以降低耗时。
     * 用于定时检测等高频场景。返回坐标会除回 scale，仍是屏幕绝对像素坐标。
     */
    fun recognize(image: Image, scale: Float): List<RecognizedText> {
        if (!ensureInit()) return emptyList()
        val bitmap = rgbaToBitmap(image, scale) ?: return emptyList()
        return try {
            val result = ocr.detectBitmap(bitmap)
            if (result == null) {
                Log.w(TAG, "PaddleOCR(ncnn) run failed")
                return emptyList()
            }
            val items = mutableListOf<RecognizedText>()
            for (model in result.textLines) {
                val label = model.text.trim()
                if (label.isEmpty()) continue
                val points = model.points
                if (points.isEmpty()) continue
                var left = Int.MAX_VALUE
                var top = Int.MAX_VALUE
                var right = Int.MIN_VALUE
                var bottom = Int.MIN_VALUE
                for (p in points) {
                    left = minOf(left, p.x)
                    top = minOf(top, p.y)
                    right = maxOf(right, p.x)
                    bottom = maxOf(bottom, p.y)
                }
                items += RecognizedText(
                    text = label,
                    left = left / scale,
                    top = top / scale,
                    right = right / scale,
                    bottom = bottom / scale
                )
            }
            Log.d(TAG, "PaddleOCR(ncnn) recognized ${items.size} blocks")
            items
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * RGBA_8888 的 Image → Bitmap。
     * 注意 rowStride 可能大于 width*4（存在行尾 padding），必须按实际 stride 拷贝后再裁剪。
     */
    private fun rgbaToBitmap(image: Image, scale: Float = 1f): Bitmap? {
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
        ocr.release()
    }

    companion object {
        private const val TAG = "OcrEngine"
    }
}
