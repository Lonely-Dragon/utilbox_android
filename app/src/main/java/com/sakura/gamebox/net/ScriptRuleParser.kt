package com.sakura.gamebox.net

import android.util.Log
import com.sakura.gamebox.ocr.IconRef
import com.sakura.gamebox.ocr.OcrAction
import com.sakura.gamebox.ocr.OcrRule
import com.sakura.gamebox.ocr.TriggerType
import com.sakura.gamebox.team.TeamSettingsStore
import org.json.JSONObject

/**
 * 把后端脚本配置里的 rules（JSON 对象数组）转换成客户端可执行的 [OcrRule]。
 *
 * 后端规则结构（RuleIn）：
 *   { id, name, enabled, trigger: {...}, actions: [RuleAction, ...] }
 *
 * trigger（RuleTrigger）：
 *   type = "ocr"    -> text 是触发关键词，多个用 | / ; / , 分隔
 *   type = "always" -> 每轮都触发
 *   type = "icon"   -> 按 icon_id 引用图标库里的模板图做匹配
 * 图标引用既支持只给 id（`icon_id`），也支持后端内联完整对象（`icon`），
 * 后者可省掉客户端再查一次图标库。
 *
 * RuleAction:
 *   { type, by, text, x, y, x1, y1, x2, y2, ms }
 *
 * type 是自由字符串，这里按常见约定解析：
 *   click/tap            -> 点击（有坐标用坐标，by=text/坐标缺省用命中文字中心）
 *   swipe/drag           -> 滑动（x1,y1 -> x2,y2, ms 时长）
 *   sleep/wait/delay     -> 等待 ms
 *   input/input_text     -> 输入文本（手势无法直接输入，仅记录）
 *   stop                 -> 停止脚本
 * 未知类型记日志跳过。
 *
 * 队伍占位符：trigger.text 与 input 动作的 text 支持「队伍」页提供的占位符
 * （见 [TeamSettingsStore.placeholderValues]）。trigger.text 的占位符在每轮匹配时展开，
 * 改「队伍」页设置后立即生效；input 动作的文本在解析时展开。
 *   {teams}        勾选的队伍序号，如 1,2,3
 *   {active_teams} 勾选且等级非 0 的队伍序号
 *   {levels}       参与队伍的目标等级，如 96,88,87
 *   {level1}~{level6} 对应队伍的目标等级
 */
object ScriptRuleParser {
    private const val TAG = "ScriptRuleParser"

    /**
     * @param icons 脚本配置里解析出的「名称 / id → 图标引用」索引（见 [ScriptIcons.index]）。
     *   只有 `type=icon` 的规则引用图标时才会用到；索引里没有的名称会退化成按名称下载。
     */
    fun parse(
        rules: List<JSONObject>,
        icons: Map<String, IconRef> = emptyMap()
    ): List<OcrRule> = rules.mapNotNull { parseRule(it, icons) }

    private fun parseRule(o: JSONObject, icons: Map<String, IconRef>): OcrRule? {
        val id = o.optString("id")
        val name = o.optString("name").ifBlank { id }
        val enabled = o.optBoolean("enabled", true)
        val trigger = o.optJSONObject("trigger")
        val triggerType = TriggerType.fromRaw(trigger?.optString("type"))

        // 队伍占位符保留原文，由 OcrRule.matches 在匹配时展开（改设置立即生效）。
        val text = trigger?.optString("text").orEmpty()
        // 触发关键词：后端 text 可能用 | / ; / , 分隔多个关键词
        val keywords = text.split('|', ';', ',').map { it.trim() }.filter { it.isNotEmpty() }

        val icon = if (triggerType == TriggerType.ICON) parseIcon(trigger, icons) else null
        if (triggerType == TriggerType.ICON && icon == null) {
            // 图标规则拿不到图标引用就整条作废，但必须留下痕迹：
            // 静默丢弃会让人误以为「图标规则没生效」是匹配算法的问题。
            Log.w(TAG, "图标规则 ${id.ifBlank { "?" }}(${name}) 缺少可用图标引用，已跳过：trigger=$trigger")
            return null
        }
        if (triggerType == TriggerType.OCR && keywords.isEmpty()) return null

        val actionsArray = o.optJSONArray("actions")
        val actions = if (actionsArray == null) emptyList() else
            (0 until actionsArray.length()).mapNotNull { i ->
                parseAction(actionsArray.optJSONObject(i) ?: return@mapNotNull null)
            }
        return OcrRule(id, name, keywords, actions, enabled, triggerType, icon)
    }

    /**
     * 解析图标引用。优先级：
     * 1. `trigger.icon` 内联对象（含 hash / file / width / height，可直接下载）
     * 2. `trigger.icon_id`，用脚本级 `icons` / `image_names` 索引补全 hash / file
     * 3. `trigger.text`（以及 icon_name / image / template / name）里的图标名称，
     *    按索引匹配；索引里没有就当成名称交给 [IconTemplateStore] 去静态目录试下载
     */
    private fun parseIcon(trigger: JSONObject?, icons: Map<String, IconRef>): IconRef? {
        if (trigger == null) return null

        trigger.optJSONObject("icon")?.let { obj ->
            val inline = obj.toIconRefOrNull()
            if (inline != null) return inline.enrich(icons)
        }

        val explicitId = trigger.optString("icon_id").ifBlank {
            trigger.optString("icon").takeIf { it.isNotBlank() && !it.startsWith("{") }.orEmpty()
        }
        if (explicitId.isNotBlank()) return icons[explicitId] ?: IconRef(id = explicitId, name = explicitId)

        val names = buildList {
            addAll(trigger.optString("text").split('|', ';', ','))
            add(trigger.optString("icon_name"))
            add(trigger.optString("image"))
            add(trigger.optString("template"))
            add(trigger.optString("name"))
        }.map { it.trim() }.filter { it.isNotEmpty() }
        for (name in names) {
            icons[name]?.let { return it }
        }
        // 索引里没有：当作图标名称，后续按 `/static/script-icons/<name>` 试下载。
        return names.firstOrNull()?.let { IconRef(id = it, name = it) }
    }

    /** 内联对象缺 hash/file 时，用索引里的同 id / 同名条目补全，避免多余的按名猜测。 */
    private fun IconRef.enrich(icons: Map<String, IconRef>): IconRef {
        if (hash.isNotBlank() || file.isNotBlank()) return this
        val hit = icons[id] ?: name.takeIf { it.isNotBlank() }?.let { icons[it] }
        return if (hit != null && (hit.hash.isNotBlank() || hit.file.isNotBlank())) {
            copy(hash = hash.ifBlank { hit.hash }, file = file.ifBlank { hit.file })
        } else {
            this
        }
    }

    private fun parseAction(o: JSONObject): OcrAction? {
        val type = o.optString("type").trim().lowercase()
        return when (type) {
            "click", "tap" -> {
                val x = o.optInt("x", 0).toFloat()
                val y = o.optInt("y", 0).toFloat()
                OcrAction.Click(x, y) // <=0 由执行端改成命中文字/图标中心
            }
            "swipe", "drag" -> OcrAction.Swipe(
                o.optInt("x1", 0).toFloat(),
                o.optInt("y1", 0).toFloat(),
                o.optInt("x2", 0).toFloat(),
                o.optInt("y2", 0).toFloat(),
                (o.optInt("ms", 400)).toLong().coerceAtLeast(1L)
            )
            "sleep", "wait", "delay" -> OcrAction.Sleep(
                o.optInt("ms", 0).toLong().coerceAtLeast(0L)
            )
            "input", "input_text" -> OcrAction.Input(TeamSettingsStore.expand(o.optString("text")))
            "stop" -> OcrAction.Stop
            else -> null
        }
    }
}
