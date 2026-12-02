package com.sakura.gamebox.ocr

import com.sakura.gamebox.team.TeamSettingsStore

/**
 * 一条 OCR 识别结果：文字 + 它在屏幕上的包围盒（屏幕绝对像素坐标）。
 */
data class RecognizedText(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/** 规则触发方式，对应后端 RuleTrigger.type。 */
enum class TriggerType {
    /** 屏幕 OCR 到关键词时触发。 */
    OCR,

    /** 每轮都触发（后端 type=always）。 */
    ALWAYS,

    /** 屏幕匹配到图标模板时触发。 */
    ICON;

    companion object {
        fun fromRaw(raw: String?): TriggerType = when (raw?.trim()?.lowercase()) {
            "always" -> ALWAYS
            "icon", "image", "template" -> ICON
            else -> OCR
        }
    }
}

/**
 * 图标模板引用：由后端脚本配置下发，客户端按 [hash] 缓存 PNG 并加载成灰度 Mat。
 *
 * 后端图标库把图片按内容 sha256 命名存在 `/static/script-icons/<sha256>.png`，
 * 因此 [hash] 本身就是缓存键：hash 变了说明图换了，需要重新下载。
 */
data class IconRef(
    val id: String,
    val name: String = "",
    val hash: String = "",
    val width: Int = 0,
    val height: Int = 0,
    /** 服务端静态路径，如 `/static/script-icons/<sha256>.png`；为空时按 hash 拼。 */
    val file: String = "",
    /** 模板匹配阈值（0~1），越大越严格。 */
    val threshold: Float = DEFAULT_THRESHOLD
) {
    /** 本地缓存键：优先用内容 hash，缺失时退回图标 id。 */
    val cacheKey: String get() = hash.ifBlank { id }

    companion object {
        const val DEFAULT_THRESHOLD = 0.80f
    }
}

/** 规则命中后要执行的动作（由后端脚本配置解析而来）。 */
sealed interface OcrAction {
    /** 点击屏幕绝对坐标。x/y 任一 <= 0 时表示点击命中文字/图标中心。 */
    data class Click(val x: Float, val y: Float) : OcrAction

    /** 从 (x1,y1) 滑动到 (x2,y2)，durationMs 毫秒。 */
    data class Swipe(
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val durationMs: Long
    ) : OcrAction

    /** 等待指定毫秒。 */
    data class Sleep(val ms: Long) : OcrAction

    /** 输入文本（手势无法直接输入时仅记录日志）。 */
    data class Input(val text: String) : OcrAction

    /** 停止当前脚本运行。 */
    data object Stop : OcrAction
}

/**
 * 一条规则：触发条件 + 动作序列。
 *
 * [triggerType] = OCR 时按 [keywords] 匹配识别文字；
 * = ICON 时按 [icon] 做模板匹配；
 * = ALWAYS 时每轮都触发（没有命中位置，点击动作必须给显式坐标）。
 */
data class OcrRule(
    val id: String,
    val name: String,
    val keywords: List<String>,
    val actions: List<OcrAction>,
    val enabled: Boolean = true,
    val triggerType: TriggerType = TriggerType.OCR,
    val icon: IconRef? = null
) {
    /** 仅 OCR 规则用文字匹配；图标 / 每轮规则一律返回 false。 */
    fun matches(rawText: String): Boolean {
        if (!enabled || triggerType != TriggerType.OCR || keywords.isEmpty()) return false
        val text = normalize(rawText)
        if (text.isEmpty()) return false
        return keywords.any { keyword ->
            // 队伍占位符（{teams} / {levelN} …）在匹配时展开：改「队伍」页的设置后
            // 下一轮就生效，不必重新绑定脚本。
            val key = normalize(TeamSettingsStore.expand(keyword))
            key.isNotEmpty() && matchesKeyword(text, key)
        }
    }

    private fun matchesKeyword(text: String, keyword: String): Boolean {
        if (text.contains(keyword, ignoreCase = true)) return true
        // OCR 容错：识别结果漏掉了关键词开头/结尾的字（如「一键前往」识别成「键前往」）。
        // 仅当识别文本至少 3 个字、且确实是关键词的一部分时才认，避免短词误命中。
        return text.length >= 3 &&
            keyword.length > text.length &&
            keyword.contains(text, ignoreCase = true)
    }

    /** 去掉空白，避免 OCR 在汉字之间插空格导致匹配失败。 */
    private fun normalize(value: String): String = value.filterNot { it.isWhitespace() }
}

/**
 * 规则引擎输出：哪条规则命中、命中位置、要执行哪些动作。
 *
 * 文字规则用 [matchedText] 提供命中块；图标规则没有文字，
 * 用 [hitX]/[hitY]（屏幕像素）给出命中中心；每轮规则两者都为空。
 */
data class RuleMatch(
    val rule: OcrRule,
    val matchedText: RecognizedText?,
    val actions: List<OcrAction>,
    val hitX: Float = matchedText?.centerX ?: 0f,
    val hitY: Float = matchedText?.centerY ?: 0f
)

/**
 * 关键词规则引擎：按规则顺序匹配，同一条识别文字只触发第一条命中的规则，
 * 关键词为空或规则关闭都不会触发。图标规则由 [IconRuleEngine] 另行匹配。
 */
class OcrRuleEngine(private val rules: List<OcrRule>) {
    fun match(results: List<RecognizedText>): List<RuleMatch> {
        val matches = mutableListOf<RuleMatch>()
        for (text in results) {
            val rule = rules.firstOrNull { it.matches(text.text) } ?: continue
            matches += RuleMatch(rule, text, rule.actions)
        }
        return matches
    }

    /**
     * 每条规则独立判断，相当于逐个 if：
     * 任意一条规则命中就先执行它，不被其它规则挡住。
     * 同一条规则最多返回一个匹配文本块。
     *
     * `type=always` 的规则不依赖屏幕内容，每轮无条件产出一次命中
     * （没有命中位置，点击动作必须给显式坐标）。
     */
    fun matchAll(results: List<RecognizedText>): List<RuleMatch> =
        rules.mapNotNull { rule ->
            if (!rule.enabled) return@mapNotNull null
            if (rule.triggerType == TriggerType.ALWAYS) {
                return@mapNotNull RuleMatch(rule, null, rule.actions)
            }
            results.firstOrNull { rule.matches(it.text) }
                ?.let { RuleMatch(rule, it, rule.actions) }
        }
}

/**
 * 图标规则引擎：对每条 ICON 规则做模板匹配，命中则产出 [RuleMatch]。
 *
 * 模板未加载（下载失败 / 尚未预热）的规则直接跳过，不影响其它规则。
 * 每帧调用一次；匹配本身是 CPU 密集的同步操作，必须在工作线程执行。
 */
class IconRuleEngine(private val rules: List<OcrRule>) {
    fun matchAll(screenGray: org.opencv.core.Mat): List<RuleMatch> = rules.mapNotNull { rule ->
        if (!rule.enabled || rule.triggerType != TriggerType.ICON) return@mapNotNull null
        val ref = rule.icon ?: return@mapNotNull null
        // 兜底加载：正常情况下脚本循环启动前已预热，但预热失败/进程刚重启时
        // 这里补一次，避免图标规则被静默跳过。ensureLoaded 内部有 failed 集合，
        // 下载失败过的模板不会每帧重试网络。
        val template = IconTemplateStore.get(ref)
            ?: run {
                IconTemplateStore.ensureLoaded(listOf(ref))
                IconTemplateStore.get(ref)
            }
            ?: return@mapNotNull null
        // find() 内部已完成模板质量检查、歧义判断与 SIFT 校验，
        // 能返回非 null 就是可用命中（verified=false 表示像素级一致但无几何校验依据）。
        val hit = IconMatcher.find(screenGray, template, ref.threshold) ?: return@mapNotNull null
        RuleMatch(
            rule = rule,
            matchedText = null,
            actions = rule.actions,
            hitX = hit.rect.x + hit.rect.width / 2f,
            hitY = hit.rect.y + hit.rect.height / 2f
        )
    }
}
