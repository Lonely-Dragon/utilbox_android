package com.sakura.gamebox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.paddle.ocr.util.OpenCVUtils
import com.sakura.gamebox.net.ScriptRuleParser
import com.sakura.gamebox.ocr.IconMatcher
import com.sakura.gamebox.ocr.IconRef
import com.sakura.gamebox.ocr.IconRuleEngine
import com.sakura.gamebox.ocr.IconTemplateStore
import com.sakura.gamebox.ocr.TriggerType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.imgproc.Imgproc
import java.io.File

/**
 * 图标识别全链路验证：后端 JSON → [ScriptRuleParser] → [IconTemplateStore] → [IconMatcher]
 * → [IconRuleEngine] → 命中坐标。
 *
 * 关键点：模板文件直接写进 App 的 `files/icon-templates/` 缓存目录，
 * 因此不需要后端真的上传过图标，也能验证「按 hash 找缓存 → 解码成灰度 Mat → 匹配 → 出坐标」。
 */
@RunWith(AndroidJUnit4::class)
class IconPipelineInstrumentedTest {

    companion object {
        /** 截图里一个真实图标的包围盒（离线回归已确认可命中）。 */
        private const val ICON_X = 404
        private const val ICON_Y = 1085
        private const val ICON_W = 86
        private const val ICON_H = 86
        private const val ICON_HASH = "testhash0123456789"

        private lateinit var screen: Mat

        @BeforeClass
        @JvmStatic
        fun setUpClass() {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            assertTrue(OpenCVUtils.init(instrumentation.targetContext))

            val assetBitmap = instrumentation.context.assets
                .open("icon_source.png").use { BitmapFactory.decodeStream(it) }
            val rgba = Mat()
            Utils.bitmapToMat(assetBitmap, rgba)
            val gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            rgba.release()

            // 把真实图标裁出来，按后端约定以 hash 命名写进模板缓存目录
            val templateMat = gray.submat(Rect(ICON_X, ICON_Y, ICON_W, ICON_H)).clone()
            val templateBitmap = Bitmap.createBitmap(ICON_W, ICON_H, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(templateMat, templateBitmap)
            templateMat.release()

            val store = IconTemplateStore
            store.init(instrumentation.targetContext)
            val dir = File(instrumentation.targetContext.filesDir, "icon-templates")
            dir.mkdirs()
            File(dir, "$ICON_HASH.png").outputStream().use {
                templateBitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            templateBitmap.recycle()
            assetBitmap.recycle()
            screen = gray
        }
    }

    /** 后端下发的规则 JSON（trigger.type=icon + 内联 icon 对象），应被完整解析。 */
    private fun iconRuleJson(): JSONObject = JSONObject(
        """
        {
          "id": "rule-icon-1",
          "name": "点击图标",
          "enabled": true,
          "trigger": {
            "type": "icon",
            "icon": {
              "id": "icon-abc12345",
              "name": "测试图标",
              "hash": "$ICON_HASH",
              "width": $ICON_W,
              "height": $ICON_H,
              "threshold": 0.85
            }
          },
          "actions": [
            { "type": "click", "by": "ocr", "x": 0, "y": 0 },
            { "type": "wait", "ms": 1500 }
          ]
        }
        """.trimIndent()
    )

    @Test
    fun ruleWithIconTriggerIsParsed() {
        val rules = ScriptRuleParser.parse(listOf(iconRuleJson()))
        assertEquals("图标规则应被解析出来", 1, rules.size)
        val rule = rules.single()
        assertEquals(TriggerType.ICON, rule.triggerType)
        val icon = rule.icon
        assertNotNull("图标引用不能为空", icon)
        assertEquals(ICON_HASH, icon!!.hash)
        assertEquals(ICON_HASH, icon.cacheKey)
        assertEquals(0.85f, icon.threshold, 1e-6f)
        assertEquals("动作应全部解析（click + wait）", 2, rule.actions.size)
    }

    @Test
    fun iconIdOnlyTriggerIsAlsoParsed() {
        // 后端只给 icon_id 时（不带 hash），客户端仍应得到引用，由图标库接口补全
        val json = JSONObject(
            """{ "id": "r2", "trigger": { "type": "icon", "icon_id": "icon-xyz" },
                 "actions": [ { "type": "click" } ] }"""
        )
        val rule = ScriptRuleParser.parse(listOf(json)).singleOrNull()
        assertNotNull(rule)
        assertEquals(TriggerType.ICON, rule!!.triggerType)
        assertEquals("icon-xyz", rule.icon?.id)
        assertEquals("icon-xyz", rule.icon?.cacheKey)
    }

    @Test
    fun templateLoadsFromLocalCacheAndMatches() {
        val ref = IconRef(id = "icon-abc12345", hash = ICON_HASH, width = ICON_W, height = ICON_H)
        // 本地已有缓存文件，不应触发网络下载
        val loaded = IconTemplateStore.ensureLoaded(listOf(ref))
        assertEquals("缓存模板应加载成功", 1, loaded)
        val template = IconTemplateStore.get(ref)
        assertNotNull(template)
        assertEquals(ICON_W, template!!.width)
        assertEquals(ICON_H, template.height)

        val match = IconMatcher.find(screen, template, ref.threshold)
        assertNotNull("模板应在截图里命中", match)
        println("全链路命中: rect=${match!!.rect} score=${match.score} verified=${match.verified}")
        assertTrue(
            "命中坐标应接近真实图标位置: ${match.rect}",
            kotlin.math.abs(match.rect.x - ICON_X) <= 3 && kotlin.math.abs(match.rect.y - ICON_Y) <= 3
        )
    }

    @Test
    fun ruleEngineProducesClickableCenter() {
        val rules = ScriptRuleParser.parse(listOf(iconRuleJson()))
        val matches = IconRuleEngine(rules).matchAll(screen)
        assertEquals("应产出 1 条命中", 1, matches.size)
        val match = matches.single()
        val expectedX = ICON_X + ICON_W / 2f
        val expectedY = ICON_Y + ICON_H / 2f
        println("命中中心: (${match.hitX}, ${match.hitY}) 期望 ($expectedX, $expectedY)")
        assertTrue(
            "命中中心应落在图标内部（供 click 使用）",
            match.hitX in ICON_X.toFloat()..(ICON_X + ICON_W).toFloat() &&
                match.hitY in ICON_Y.toFloat()..(ICON_Y + ICON_H).toFloat()
        )
        assertTrue(
            "命中中心应接近图标几何中心",
            kotlin.math.abs(match.hitX - expectedX) <= 3f &&
                kotlin.math.abs(match.hitY - expectedY) <= 3f
        )
    }

    @Test
    fun unknownTemplateIsSkippedWithoutCrash() {
        // 模板既不在本地缓存、也下载不到（无 hash 无 file）：规则应被静默跳过
        val json = JSONObject(
            """{ "id": "r3", "trigger": { "type": "icon", "icon_id": "icon-missing" },
                 "actions": [ { "type": "click", "x": 100, "y": 200 } ] }"""
        )
        val rules = ScriptRuleParser.parse(listOf(json))
        assertEquals(1, rules.size)
        val matches = IconRuleEngine(rules).matchAll(screen)
        assertTrue("模板缺失时不应产出命中，也不能崩溃", matches.isEmpty())
    }

    /** 单帧匹配耗时：脚本循环按 loop_delay 反复跑，这个数字决定帧率是否够用。 */
    @Test
    fun matchLatencyIsAcceptable() {
        val ref = IconRef(id = "icon-abc12345", hash = ICON_HASH)
        IconTemplateStore.ensureLoaded(listOf(ref))
        val template = IconTemplateStore.get(ref) ?: return
        // 预热一次，避免把首次的 SIFT 特征计算与模板缩放算进耗时
        IconMatcher.find(screen, template, ref.threshold)

        val rounds = 5
        val start = System.nanoTime()
        repeat(rounds) { IconMatcher.find(screen, template, ref.threshold) }
        val perMatchMs = (System.nanoTime() - start) / 1e6 / rounds
        println("单模板单帧匹配耗时: ${"%.1f".format(perMatchMs)} ms (${screen.cols()}x${screen.rows()})")
        assertTrue("单模板匹配耗时过长: ${perMatchMs}ms", perMatchMs < 3000)
    }
}
