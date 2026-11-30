package com.sakura.gamebox.ocr

import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.DMatch
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 图标模板：灰度 Mat + 按需缓存的缩放副本。
 *
 * 模板来自后端图标库（PNG），同一张图会被多种缩放比例反复使用，
 * 因此缩放结果缓存在 [scaled] 里，避免每帧重复 resize。
 */
class IconTemplate internal constructor(
    val ref: IconRef,
    private val gray: Mat
) {
    val width: Int get() = gray.cols()
    val height: Int get() = gray.rows()

    /** 原图（未缩放）灰度 Mat，SIFT 特征从这里算。 */
    internal val source: Mat get() = gray

    private val scaled = HashMap<Int, Mat>()
    private var keyPoints: MatOfKeyPoint? = null
    private var descriptors: Mat? = null
    private var featuresComputed = false
    private var qualityChecked = false
    private var qualityIssue: String? = null

    /** 取 [scale] 倍缩放后的模板；比例键用千分位整数，避免浮点误差。 */
    internal fun at(scale: Float): Mat? {
        val key = (scale * 1000f).roundToInt()
        if (key == 1000) return gray
        scaled[key]?.let { return it }
        val w = (gray.cols() * scale).roundToInt()
        val h = (gray.rows() * scale).roundToInt()
        if (w < MIN_TEMPLATE_SIDE || h < MIN_TEMPLATE_SIDE) return null
        if (w > MAX_TEMPLATE_SIDE || h > MAX_TEMPLATE_SIDE) return null
        return try {
            val dst = Mat()
            Imgproc.resize(gray, dst, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            scaled[key] = dst
            dst
        } catch (t: Throwable) {
            Log.w(IconMatcher.TAG, "resize template failed: ${t.message}")
            null
        }
    }

    /**
     * 模板可用性检查（只算一次）。
     *
     * `TM_CCOEFF_NORMED` 对低对比度与单方向结构极其敏感：
     *  - 纯色块：方差为 0，相关度退化，任意位置都可能给出 1.0；
     *  - 只有一条水平/垂直边缘的模板：沿边缘方向平移完全不改变响应，会命中一整条线。
     * 这两类模板必须提前拒绝，否则脚本会被误触发。返回 null 表示模板合格。
     */
    internal fun qualityIssue(): String? {
        if (qualityChecked) return qualityIssue
        qualityChecked = true
        qualityIssue = try {
            val stdDev = stdOf(gray)
            if (stdDev < MIN_TEMPLATE_STD) {
                "flat(std=%.2f)".format(stdDev)
            } else {
                // dim=1 归约出每一行的均值（列方向结构），dim=0 归约出每一列的均值（行方向结构）
                val rowStd = stdOfReduced(1)
                val colStd = stdOfReduced(0)
                if (rowStd < MIN_AXIS_STD || colStd < MIN_AXIS_STD) {
                    "1d(row=%.2f,col=%.2f)".format(rowStd, colStd)
                } else {
                    null
                }
            }
        } catch (t: Throwable) {
            // 检查失败不阻断匹配，交给后续 SIFT 校验兜底
            Log.w(IconMatcher.TAG, "template quality check failed: ${t.message}")
            null
        }
        return qualityIssue
    }

    private fun stdOf(src: Mat): Double {
        val mean = MatOfDouble()
        val std = MatOfDouble()
        return try {
            Core.meanStdDev(src, mean, std)
            std.toArray().firstOrNull() ?: 0.0
        } finally {
            mean.release()
            std.release()
        }
    }

    private fun stdOfReduced(dim: Int): Double {
        val reduced = Mat()
        return try {
            Core.reduce(gray, reduced, dim, Core.REDUCE_AVG)
            stdOf(reduced)
        } finally {
            reduced.release()
        }
    }

    /**
     * 模板自身的 SIFT 特征（延迟计算一次）。
     * 特征点太少（纯色按钮、渐变条）时返回 null，调用方跳过 SIFT 校验。
     */
    internal fun features(): Pair<MatOfKeyPoint, Mat>? {
        if (featuresComputed) {
            val kp = keyPoints
            val desc = descriptors
            return if (kp == null || desc == null || desc.empty() || desc.rows() < MIN_INLIERS) {
                null
            } else {
                kp to desc
            }
        }
        featuresComputed = true
        return try {
            val detector = SIFT.create()
            val kp = MatOfKeyPoint()
            val desc = Mat()
            detector.detectAndCompute(gray, Mat(), kp, desc)
            detector.clear()
            if (desc.empty() || desc.rows() < MIN_INLIERS) {
                kp.release()
                desc.release()
                null
            } else {
                keyPoints = kp
                descriptors = desc
                kp to desc
            }
        } catch (t: Throwable) {
            Log.w(IconMatcher.TAG, "template SIFT failed: ${t.message}")
            null
        }
    }

    fun release() {
        scaled.values.forEach { runCatching { it.release() } }
        scaled.clear()
        runCatching { keyPoints?.release() }
        runCatching { descriptors?.release() }
        keyPoints = null
        descriptors = null
        runCatching { gray.release() }
    }

    private companion object {
        const val MIN_TEMPLATE_SIDE = 6
        const val MAX_TEMPLATE_SIDE = 1200
        const val MIN_INLIERS = 8
        /** 模板整体标准差下限；低于此值视为纯色/近纯色。 */
        const val MIN_TEMPLATE_STD = 3.0
        /** 行/列均值序列的标准差下限；低于此值视为单方向结构。 */
        const val MIN_AXIS_STD = 1.5
    }
}

/**
 * 高精准度图标匹配。
 *
 * 三级策略（精准度优先）：
 *  1. 粗扫：整屏按 [COARSE_SCREEN_SCALE] 降采样，模板同步缩放后跑 0.5×~2.0× 全部尺度，
 *     只用来定位候选区域。降采样把这一步的像素量降到 1/4，避免整屏 16 个尺度
 *     的 `matchTemplate` 把脚本循环拖死。
 *  2. 细扫：回到原分辨率，只在候选区域外扩一圈的 ROI 内，围绕粗扫最优点 ±0.09
 *     以 0.03 步进再扫一遍，并对相关度响应图做抛物线插值取亚像素峰值。
 *  3. 判定：模板匹配给出候选，再用 SIFT + 暴力匹配 + 比值筛选 + `findHomography(RANSAC)`
 *     （内点 ≥ 8）确认。SIFT 通过即接受；SIFT 不通过但相关度极高（≥ [STRICT_SCORE]）
 *     且次优峰值明显更低（非周期纹理）时也接受，标记为未校验；其余全部拒绝。
 *
 * 最终判定与坐标都在原分辨率上得出，粗扫的降采样不影响精度。
 * 每张模板只返回一个最优命中位置（脚本触发只需要一个位置）。
 */
object IconMatcher {

    internal const val TAG = "IconMatcher"

    /** 粗扫范围与步进（相对原分辨率模板尺寸）。 */
    private const val COARSE_MIN = 0.50f
    private const val COARSE_MAX = 2.00f
    private const val COARSE_STEP = 0.10f

    /** 细扫范围（相对粗扫最优点）与步进。 */
    private const val FINE_SPAN = 0.09f
    private const val FINE_STEP = 0.03f

    /** 粗扫时整屏缩放比例；屏幕短边小于 [MIN_COARSE_SIDE] 时不缩放。 */
    private const val COARSE_SCREEN_SCALE = 0.5f
    private const val MIN_COARSE_SIDE = 240

    /** 相关度低于该值直接放弃，不做细扫与校验。 */
    private const val MIN_SCORE_FLOOR = 0.30

    /** 参与匹配的模板边长下限（像素）；过小的模板在降采样后极易产生虚假峰值。 */
    private const val MIN_SCAN_SIDE = 12

    /** SIFT 比值筛选阈值与最少内点数。 */
    private const val RATIO = 0.75f
    private const val MIN_INLIERS = 8

    /** 次优峰值达到最优峰值的该比例时，视为周期纹理/歧义匹配。 */
    private const val AMBIGUITY_RATIO = 0.97

    /** 未通过 SIFT 校验时，仍可接受的最低相关度（要求像素级一致）。 */
    private const val STRICT_SCORE = 0.95

    /** 一次命中结果，坐标为屏幕像素（左闭右开，与 OCR 的包围盒一致）。 */
    data class IconMatch(
        val rect: Rect,
        val score: Double,
        val scale: Float,
        /** true = 通过 SIFT 几何校验；false = 相关度极高但 SIFT 无判据，仅靠模板匹配。 */
        val verified: Boolean
    )

    /** 屏幕 Bitmap → 灰度 Mat；调用方负责 release。 */
    fun toGrayMat(bitmap: Bitmap): Mat? = try {
        val rgba = Mat()
        Utils.bitmapToMat(bitmap, rgba)
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()
        gray
    } catch (t: Throwable) {
        Log.w(TAG, "bitmap -> gray failed: ${t.message}", t)
        null
    }

    /**
     * 在 [screenGray] 里查找 [template]。
     * @param threshold 相关度阈值（0~1），低于它直接判为未命中。
     * @return 命中位置；未命中或模板不合格返回 null。
     */
    fun find(screenGray: Mat, template: IconTemplate, threshold: Float): IconMatch? {
        if (screenGray.empty() || template.width < 4 || template.height < 4) return null
        template.qualityIssue()?.let {
            Log.w(TAG, "icon ${template.ref.id} template unusable: $it")
            return null
        }
        val screenW = screenGray.cols()
        val screenH = screenGray.rows()

        // ---- 第一级：降采样整屏粗扫，只求候选位置 ----
        val coarseScale =
            if (min(screenW, screenH) >= MIN_COARSE_SIDE) COARSE_SCREEN_SCALE else 1f
        val coarsePeak = Peak()
        var smallScreen: Mat? = null
        try {
            val scanScreen: Mat
            if (coarseScale < 1f) {
                val dst = Mat()
                Imgproc.resize(
                    screenGray, dst, Size(),
                    coarseScale.toDouble(), coarseScale.toDouble(), Imgproc.INTER_AREA
                )
                smallScreen = dst
                scanScreen = dst
            } else {
                scanScreen = screenGray
            }
            scan(scanScreen, template, coarseScales().map { it * coarseScale }, coarsePeak)
        } catch (t: Throwable) {
            Log.w(TAG, "coarse scan failed: ${t.message}")
        } finally {
            coarsePeak.map?.let { runCatching { it.release() } }
            coarsePeak.map = null
            smallScreen?.let { runCatching { it.release() } }
        }
        if (coarsePeak.score < MIN_SCORE_FLOOR) {
            Log.d(
                TAG,
                "icon ${template.ref.id} coarse score=${"%.3f".format(coarsePeak.score)} too low"
            )
            return null
        }

        // 粗扫坐标 / 尺度换回原分辨率
        val centerScale = (coarsePeak.scale / coarseScale).coerceIn(COARSE_MIN, COARSE_MAX)
        val tplAtCenter = template.at(centerScale) ?: return null
        val tw = tplAtCenter.cols()
        val th = tplAtCenter.rows()
        val candX = (coarsePeak.locX / coarseScale).roundToInt()
        val candY = (coarsePeak.locY / coarseScale).roundToInt()

        // ---- 第二级：原分辨率候选 ROI 细扫 ----
        val peak = Peak()
        var originX = 0
        var originY = 0
        var roi: Mat? = null
        try {
            val pad = (max(tw, th) * 0.6f).roundToInt().coerceAtLeast(12)
            val x0 = (candX - pad).coerceAtLeast(0)
            val y0 = (candY - pad).coerceAtLeast(0)
            val x1 = (candX + tw + pad).coerceAtMost(screenW)
            val y1 = (candY + th + pad).coerceAtMost(screenH)
            val region: Mat
            if (x1 - x0 >= tw && y1 - y0 >= th) {
                val sub = screenGray.submat(Rect(x0, y0, x1 - x0, y1 - y0))
                roi = sub
                region = sub
                originX = x0
                originY = y0
            } else {
                region = screenGray
            }
            scan(region, template, scalesAround(centerScale, FINE_SPAN, FINE_STEP), peak)
            if (peak.map == null) {
                // ROI 太窄或细扫全部尺度被跳过：退回整屏全尺度扫描，慢但保证有结果。
                scan(screenGray, template, coarseScales(), peak)
                originX = 0
                originY = 0
            }
            val map = peak.map ?: return null
            val (subX, subY) = subPixel(map, peak.locX, peak.locY)
            // 亚像素偏移算完再抹掉峰值邻域，用于取次优峰值做歧义判断。
            val runnerUp = runnerUp(map, peak.locX, peak.locY, peak.width, peak.height)
            peak.map = null
            runCatching { map.release() }

            if (peak.score < threshold) {
                Log.d(TAG, "icon ${template.ref.id} score=${"%.3f".format(peak.score)} < $threshold")
                return null
            }

            val x = (originX + peak.locX + subX).roundToInt()
                .coerceIn(0, max(0, screenW - peak.width))
            val y = (originY + peak.locY + subY).roundToInt()
                .coerceIn(0, max(0, screenH - peak.height))
            val rect = Rect(x, y, peak.width, peak.height)
            val verify = verifyBySift(screenGray, rect, template)
            val ambiguous = runnerUp >= peak.score * AMBIGUITY_RATIO
            val verified = when {
                verify.passed == true -> true
                // SIFT 无判据（模板特征太少）或校验不通过时，只有像素级一致且非歧义才放行。
                peak.score >= STRICT_SCORE && !ambiguous -> false
                else -> {
                    Log.d(
                        TAG,
                        "icon ${template.ref.id} rejected: ${verify.detail}, " +
                            "score=${"%.3f".format(peak.score)}, runnerUp=${"%.3f".format(runnerUp)}"
                    )
                    return null
                }
            }
            Log.d(
                TAG,
                "icon ${template.ref.id} hit score=${"%.3f".format(peak.score)} " +
                    "scale=${peak.scale} rect=$rect verified=$verified (${verify.detail})"
            )
            return IconMatch(rect, peak.score, peak.scale, verified)
        } catch (t: Throwable) {
            Log.w(TAG, "fine scan failed: ${t.message}")
            return null
        } finally {
            peak.map?.let { runCatching { it.release() } }
            runCatching { roi?.release() }
        }
    }

    /** 粗扫 + 细扫共用的峰值容器；坐标是所扫 Mat 的本地坐标。 */
    private class Peak {
        var score: Double = -1.0
        var scale: Float = 1f
        var locX: Double = 0.0
        var locY: Double = 0.0
        var width: Int = 0
        var height: Int = 0
        var map: Mat? = null
    }

    private fun scan(screen: Mat, template: IconTemplate, scales: List<Float>, peak: Peak) {
        val screenW = screen.cols()
        val screenH = screen.rows()
        for (scale in scales) {
            val tpl = template.at(scale) ?: continue
            val tw = tpl.cols()
            val th = tpl.rows()
            if (tw > screenW || th > screenH) continue
            if (tw < MIN_SCAN_SIDE || th < MIN_SCAN_SIDE) continue
            val result = Mat()
            try {
                Imgproc.matchTemplate(screen, tpl, result, Imgproc.TM_CCOEFF_NORMED)
                val mm = Core.minMaxLoc(result)
                if (mm.maxVal > peak.score) {
                    peak.score = mm.maxVal
                    peak.scale = scale
                    peak.locX = mm.maxLoc.x
                    peak.locY = mm.maxLoc.y
                    peak.width = tw
                    peak.height = th
                    peak.map?.let { runCatching { it.release() } }
                    peak.map = result
                } else {
                    result.release()
                }
            } catch (t: Throwable) {
                runCatching { result.release() }
                Log.w(TAG, "matchTemplate failed at scale $scale: ${t.message}")
            }
        }
    }

    /**
     * 抹掉峰值邻域后取次优峰值。
     * 次优峰值接近最优说明模板在画面上重复出现（列表、平铺背景、周期纹理），
     * 此时单点命中不可信。会就地修改 [map]，调用方随即将它 release。
     */
    private fun runnerUp(map: Mat, x: Double, y: Double, width: Int, height: Int): Double {
        return try {
            val cx = x.roundToInt()
            val cy = y.roundToInt()
            val rad = max(4, (min(width, height) * 0.5f).roundToInt())
            val x0 = (cx - rad).coerceAtLeast(0)
            val y0 = (cy - rad).coerceAtLeast(0)
            val x1 = (cx + rad).coerceAtMost(map.cols() - 1)
            val y1 = (cy + rad).coerceAtMost(map.rows() - 1)
            if (x1 <= x0 || y1 <= y0) return -1.0
            val hole = map.submat(Rect(x0, y0, x1 - x0 + 1, y1 - y0 + 1))
            try {
                hole.setTo(Scalar(-2.0))
            } finally {
                hole.release()
            }
            Core.minMaxLoc(map).maxVal
        } catch (t: Throwable) {
            Log.w(TAG, "runner-up probe failed: ${t.message}")
            -1.0
        }
    }

    /**
     * 抛物线插值求亚像素峰值偏移。
     * 分母接近 0（平台区）时退回整数峰值。
     */
    private fun subPixel(map: Mat, x: Double, y: Double): Pair<Double, Double> {
        val cx = x.roundToInt()
        val cy = y.roundToInt()
        val cols = map.cols()
        val rows = map.rows()
        if (cx <= 0 || cy <= 0 || cx >= cols - 1 || cy >= rows - 1) return 0.0 to 0.0
        return try {
            val center = map.get(cy, cx)?.getOrNull(0) ?: return 0.0 to 0.0
            val left = map.get(cy, cx - 1)?.getOrNull(0) ?: center
            val right = map.get(cy, cx + 1)?.getOrNull(0) ?: center
            val up = map.get(cy - 1, cx)?.getOrNull(0) ?: center
            val down = map.get(cy + 1, cx)?.getOrNull(0) ?: center
            val dx = parabolicOffset(left, center, right)
            val dy = parabolicOffset(up, center, down)
            dx to dy
        } catch (t: Throwable) {
            0.0 to 0.0
        }
    }

    private fun parabolicOffset(before: Double, center: Double, after: Double): Double {
        val denom = before - 2 * center + after
        if (abs(denom) < 1e-6) return 0.0
        return (0.5 * (before - after) / denom).coerceIn(-1.0, 1.0)
    }

    /** SIFT 校验结果；[passed] 为 null 表示模板特征不足、没有校验依据。 */
    private class VerifyResult(val passed: Boolean?, val detail: String)

    /**
     * SIFT + RANSAC 校验候选区域。
     * 模板特征不足时返回 `passed = null`（无判据），由调用方决定是否接受。
     */
    private fun verifyBySift(screenGray: Mat, rect: Rect, template: IconTemplate): VerifyResult {
        val (templateKp, templateDesc) = template.features()
            ?: return VerifyResult(null, "no-template-features")

        val pad = (max(rect.width, rect.height) * 0.35f).roundToInt().coerceAtLeast(8)
        val x0 = (rect.x - pad).coerceAtLeast(0)
        val y0 = (rect.y - pad).coerceAtLeast(0)
        val x1 = (rect.x + rect.width + pad).coerceAtMost(screenGray.cols())
        val y1 = (rect.y + rect.height + pad).coerceAtMost(screenGray.rows())
        if (x1 - x0 < 16 || y1 - y0 < 16) return VerifyResult(null, "roi-too-small")

        var roi: Mat? = null
        var screenKp: MatOfKeyPoint? = null
        var screenDesc: Mat? = null
        var matcher: DescriptorMatcher? = null
        try {
            roi = screenGray.submat(Rect(x0, y0, x1 - x0, y1 - y0))
            val detector = SIFT.create()
            val kp = MatOfKeyPoint()
            val desc = Mat()
            detector.detectAndCompute(roi, Mat(), kp, desc)
            detector.clear()
            screenKp = kp
            screenDesc = desc
            if (desc.empty() || desc.rows() < MIN_INLIERS) {
                return VerifyResult(false, "few-screen-features(${desc.rows()})")
            }

            val m = DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE)
            matcher = m
            val knn = mutableListOf<MatOfDMatch>()
            m.knnMatch(templateDesc, desc, knn, 2)

            val good = mutableListOf<DMatch>()
            for (pair in knn) {
                val arr = pair.toArray()
                if (arr.size >= 2 && arr[0].distance < RATIO * arr[1].distance) good += arr[0]
                pair.release()
            }
            if (good.size < MIN_INLIERS) {
                return VerifyResult(false, "few-good-matches(${good.size})")
            }

            val templatePoints = templateKp.toArray()
            val screenPoints = kp.toArray()
            val srcPts = MatOfPoint2f(*good.map { templatePoints[it.queryIdx].pt }.toTypedArray())
            val dstPts = MatOfPoint2f(*good.map { screenPoints[it.trainIdx].pt }.toTypedArray())
            val mask = Mat()
            return try {
                val homography = Calib3d.findHomography(srcPts, dstPts, Calib3d.RANSAC, 3.0, mask)
                val inliers = if (homography.empty()) 0 else Core.countNonZero(mask)
                homography.release()
                VerifyResult(
                    inliers >= MIN_INLIERS,
                    "inliers=$inliers/${good.size}"
                )
            } finally {
                srcPts.release()
                dstPts.release()
                mask.release()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SIFT verify failed: ${t.message}")
            return VerifyResult(false, "sift-error(${t.message})")
        } finally {
            runCatching { matcher?.clear() }
            runCatching { screenDesc?.release() }
            runCatching { screenKp?.release() }
            runCatching { roi?.release() }
        }
    }

    private fun coarseScales(): List<Float> {
        val out = ArrayList<Float>()
        var s = COARSE_MIN
        while (s <= COARSE_MAX + 1e-4f) {
            out += (s * 1000f).roundToInt() / 1000f
            s += COARSE_STEP
        }
        return out
    }

    private fun scalesAround(center: Float, span: Float, step: Float): List<Float> {
        val out = ArrayList<Float>()
        var s = center - span
        while (s <= center + span + 1e-4f) {
            val v = (s * 1000f).roundToInt() / 1000f
            if (v in COARSE_MIN..COARSE_MAX) out += v
            s += step
        }
        return out
    }
}
