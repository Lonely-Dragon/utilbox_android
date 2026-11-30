package com.sakura.gamebox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sakura.gamebox.ocr.IconMatcher
import com.sakura.gamebox.ocr.IconRef
import com.sakura.gamebox.ocr.IconTemplate
import com.paddle.ocr.util.OpenCVUtils
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import kotlin.math.abs

/**
 * 在真机上验证 [IconMatcher] 的精度。
 *
 * 基准来自 Python/OpenCV 离线回归（icon_bench8.py）：真实图标 5 个 × 3 个缩放全部命中、
 * 7 个负样本全部拒绝。这里用同一张截图在设备上复现，确保 Kotlin 移植与离线验证一致
 * —— 匹配算法一旦出现平台差异（Mat 生命周期、resize 插值、SIFT 实现），
 * 只有真机跑才能发现。
 */
@RunWith(AndroidJUnit4::class)
class IconMatcherInstrumentedTest {

    companion object {
        /** 离线回归里确认可用的 5 个真实图标（x, y, w, h），取自「切换脚本」弹框截图。 */
        private val REAL_ICONS = listOf(
            intArrayOf(404, 1085, 86, 86),
            intArrayOf(674, 815, 86, 87),
            intArrayOf(944, 1085, 86, 68),
            intArrayOf(674, 1085, 86, 86),
            intArrayOf(944, 815, 86, 86)
        )
        private const val THRESHOLD = 0.8f
        /** 允许的坐标误差（像素）：粗扫降采样 + 亚像素插值带来的偏差。 */
        private const val TOLERANCE = 3

        private lateinit var screen: Mat

        @BeforeClass
        @JvmStatic
        fun setUpClass() {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            assertTrue("OpenCV 初始化失败", OpenCVUtils.init(context))
            val bitmap = InstrumentationRegistry.getInstrumentation().context.assets
                .open("icon_source.png").use { BitmapFactory.decodeStream(it) }
            assertNotNull("测试截图解码失败", bitmap)
            val gray = Mat()
            val rgba = Mat()
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            rgba.release()
            bitmap.recycle()
            screen = gray
        }
    }

    private fun crop(x: Int, y: Int, w: Int, h: Int): Mat =
        screen.submat(Rect(x, y, w, h)).clone()

    /** 按比例缩放模板，模拟不同分辨率下同一 UI 元素的大小差异。 */
    private fun scale(src: Mat, factor: Float): Mat {
        val dst = Mat()
        Imgproc.resize(
            src, dst, org.opencv.core.Size(),
            factor.toDouble(), factor.toDouble(), Imgproc.INTER_AREA
        )
        return dst
    }

    private fun templateOf(mat: Mat, id: String) = IconTemplate(IconRef(id = id), mat)

    @Test
    fun realIconsAreFoundAtAllScales() {
        var hit = 0
        var total = 0
        for ((index, box) in REAL_ICONS.withIndex()) {
            val (x, y, w, h) = box
            val base = crop(x, y, w, h)
            for (factor in listOf(1.0f, 0.75f, 1.4f)) {
                total++
                val tpl = scale(base, factor)
                val match = IconMatcher.find(screen, templateOf(tpl, "icon$index"), THRESHOLD)
                val rect = match?.rect
                val ok = rect != null &&
                    abs(rect.x - x) <= TOLERANCE && abs(rect.y - y) <= TOLERANCE
                if (ok) hit++
                println(
                    "icon$index factor=$factor -> " +
                        (rect?.let { "rect=(${it.x},${it.y},${it.width},${it.height})" } ?: "MISS") +
                        " score=${match?.score} verified=${match?.verified}"
                )
                tpl.release()
            }
            base.release()
        }
        println("命中 $hit / $total")
        assertTrue("真实图标命中率过低：$hit/$total", hit == total)
    }

    @Test
    fun flatTemplateIsRejected() {
        val flat = Mat(40, 40, screen.type())
        flat.setTo(org.opencv.core.Scalar(128.0))
        val match = IconMatcher.find(screen, templateOf(flat, "flat"), THRESHOLD)
        flat.release()
        assertNull("纯色模板必须拒绝（TM_CCOEFF_NORMED 零方差退化）", match)
    }

    @Test
    fun singleDirectionEdgeIsRejected() {
        // 4x200 横条：只有水平方向有结构，沿边缘平移响应不变，会命中一整条线。
        val hEdge = crop(200, 1318, 200, 4)
        val hMatch = IconMatcher.find(screen, templateOf(hEdge, "h-edge"), THRESHOLD)
        hEdge.release()
        assertNull("一维水平结构模板必须拒绝", hMatch)

        val vEdge = crop(1278, 1300, 4, 200)
        val vMatch = IconMatcher.find(screen, templateOf(vEdge, "v-edge"), THRESHOLD)
        vEdge.release()
        assertNull("一维垂直结构模板必须拒绝", vMatch)
    }

    @Test
    fun noiseTemplateIsRejected() {
        val noise = Mat(48, 48, screen.type())
        val rnd = java.util.Random(7)
        val bytes = ByteArray(48 * 48)
        rnd.nextBytes(bytes)
        noise.put(0, 0, bytes)
        val match = IconMatcher.find(screen, templateOf(noise, "noise"), THRESHOLD)
        noise.release()
        assertNull("随机噪声模板不应在截图里命中", match)
    }

    @Test
    fun grayConversionMatchesBitmapSize() {
        val context = InstrumentationRegistry.getInstrumentation().context
        val bitmap = context.assets.open("icon_source.png").use { BitmapFactory.decodeStream(it) }
        val gray = IconMatcher.toGrayMat(bitmap)
        assertNotNull("Bitmap 转灰度失败", gray)
        assertTrue("灰度图尺寸与 Bitmap 不一致", gray!!.cols() == bitmap.width && gray.rows() == bitmap.height)
        gray.release()
        bitmap.recycle()
    }
}
