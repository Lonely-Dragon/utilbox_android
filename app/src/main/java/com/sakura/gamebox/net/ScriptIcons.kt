package com.sakura.gamebox.net

import android.util.Log
import com.sakura.gamebox.ocr.IconRef
import com.sakura.gamebox.ocr.IconTemplateStore
import com.sakura.gamebox.ocr.OcrRule
import com.sakura.gamebox.ocr.PreloadReport
import com.sakura.gamebox.ocr.TriggerType
import org.json.JSONObject

/**
 * 脚本 → 图标：把「一次脚本配置里涉及到的图标」解析成可下载的 [IconRef]，
 * 并在绑定脚本时一次性把模板拉全（下载 PNG + 加载成灰度 Mat），
 * 这样脚本第一轮就能用图标规则，而不是跑到第一个图标规则才发现模板没准备。
 *
 * 涉及图标的来源有三处，全部合并去重：
 * 1. `icons`：后端解析后的图标对象数组（id / name / hash / file / width / height）；
 * 2. `image_names`：识别图像名称列表（与图标库 name 对应），只能按名称找图；
 * 3. `rules[].trigger`：`type=icon` 的规则自身引用的图标（`icon` 对象 / `icon_id` / `text` 名称）。
 *
 * 名称解析成 [IconRef] 后如果拿不到 hash/file，[IconTemplateStore] 会按名称去
 * `/static/script-icons/<name>[.png]` 试下载，所以后端只下发名称也能跑通。
 */
object ScriptIcons {
    private const val TAG = "ScriptIcons"

    /**
     * 名称 / id → 图标引用。规则里 `type=icon` 且只给名称时靠它把名称翻译成可下载的引用。
     * 返回的 Map 同时用图标 id 和图标 name 作键，方便规则里两种写法都能命中。
     */
    fun index(config: ScriptConfig): Map<String, IconRef> {
        val out = LinkedHashMap<String, IconRef>()
        for (raw in config.icons) {
            val ref = raw.iconObject().toIconRefOrNull() ?: continue
            putKeys(out, ref)
        }
        // 只在 image_names 里出现、没有对应图标对象的名称：先登记名称，
        // 下载时由 IconTemplateStore 按名称试静态目录。
        for (rawName in config.imageNames) {
            val name = rawName.trim()
            if (name.isEmpty() || out.containsKey(name)) continue
            val ref = IconRef(id = name, name = name)
            putKeys(out, ref)
        }
        return out
    }

    /**
     * 该脚本涉及的全部图标（去重）：声明出来的图标 + 规则自身引用的图标。
     * 声明但暂时没被任何规则用到的也一并拉取——它们同样是「脚本涉及的图标」，
     * 后台随时可能新增规则引用，提前下好可以避免运行时临时下载。
     */
    fun collect(config: ScriptConfig, rules: List<OcrRule>): List<IconRef> {
        val declared = index(config).values
        val fromRules = rules
            .filter { it.triggerType == TriggerType.ICON }
            .mapNotNull { it.icon }
        return (declared + fromRules).distinctBy { it.cacheKey }
    }

    /**
     * 绑定脚本时调用：拉取并加载该脚本涉及的全部图标。
     * 网络/解码失败只记日志并在结果里返回原因，不抛异常打断脚本切换。
     */
    suspend fun loadFor(config: ScriptConfig, rules: List<OcrRule>): PreloadReport {
        val refs = collect(config, rules)
        if (refs.isEmpty()) {
            Log.i(TAG, "script ${config.id.ifBlank { "?" }} 未引用任何图标")
            return PreloadReport(0, 0, emptyList())
        }
        Log.i(
            TAG,
            "script ${config.id.ifBlank { "?" }} 涉及图标 ${refs.size} 个："
                    + refs.joinToString { it.name.ifBlank { it.id } }
        )
        return IconTemplateStore.preloadRefs(refs)
    }

    private fun putKeys(out: MutableMap<String, IconRef>, ref: IconRef) {
        ref.id.trim().takeIf { it.isNotEmpty() }?.let { out[it] = ref }
        ref.name.trim().takeIf { it.isNotEmpty() }?.let { out.putIfAbsent(it, ref) }
    }

    /** `icons` 数组里的元素可能是图标对象，也可能是 `{icon: {...}}` 包装。 */
    private fun JSONObject.iconObject(): JSONObject = optJSONObject("icon") ?: this
}

/**
 * 把一个图标 JSON 对象转成 [IconRef]。
 * 兼容几种常见字段写法：id / icon_id、name / title、hash / sha256、file / url / path。
 * id 与 hash 全空时返回 null（拿不到任何可用于缓存和下载的线索）。
 */
internal fun JSONObject.toIconRefOrNull(): IconRef? {
    val id = optString("id").ifBlank { optString("icon_id") }
    val name = optString("name").ifBlank { optString("title") }
    val hash = optString("hash").ifBlank { optString("sha256") }
    val file = optString("file").ifBlank { optString("url").ifBlank { optString("path") } }
    if (id.isBlank() && hash.isBlank() && file.isBlank() && name.isBlank()) return null
    return IconRef(
        id = id.ifBlank { hash }.ifBlank { name },
        name = name,
        hash = hash,
        width = optInt("width"),
        height = optInt("height"),
        file = file,
        threshold = optDouble("threshold", IconRef.DEFAULT_THRESHOLD.toDouble())
            .toFloat()
            .coerceIn(0.1f, 1.0f)
    )
}
