package com.sakura.gamebox.team

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * 「队伍」页的单支队伍设置。
 *
 * @param index 队伍序号，1~[TeamSettingsStore.TEAM_COUNT]
 * @param participating 「我的队伍」勾选：false = 该队完全不参与脚本
 * @param targetLevel 「队伍与目标等级」里填的叛军等级：0 = 该队不参与（勾选了也不打）
 */
data class TeamSetting(
    val index: Int,
    val participating: Boolean = true,
    val targetLevel: Int = 0
) {
    /** 真正会参与脚本的队伍：勾选且填了非 0 等级。 */
    val active: Boolean get() = participating && targetLevel > 0
}

/**
 * 「队伍」页设置的本地持久化（SharedPreferences，进程启动时由 Application/MainActivity 调 [init]）。
 *
 * 页面提供两类设置（对齐桌面端「征战」页）：
 *  1. 「我的队伍」：队伍 1~6 的勾选，决定哪些队伍参与；
 *  2. 「队伍与目标等级」：每支队伍要打的叛军等级，0 = 该队不参与。
 *
 * 这些值通过 [participatingTeams]、[targetLevel]、[snapshotJson] 提供给脚本使用：
 * 脚本规则里可以写占位符（见 [placeholderValues]），由 ScriptRuleParser 在解析规则时替换。
 */
object TeamSettingsStore {

    /** 队伍数量固定 6 支（游戏队伍面板最多 6 行）。 */
    const val TEAM_COUNT = 6

    /** 等级上限：游戏内叛军等级远小于这个值，只用于输入框防误填。 */
    const val MAX_TARGET_LEVEL = 999

    private const val PREFS_NAME = "gamebox_team_settings"
    private const val KEY_PREFIX = "team_"
    private const val KEY_ENABLED_SUFFIX = "_enabled"
    private const val KEY_LEVEL_SUFFIX = "_level"

    private var prefs: SharedPreferences? = null

    /** 占位符表的缓存：脚本每轮每条规则都会查，避免反复拼 Map。设置一变就失效。 */
    @Volatile
    private var cachedPlaceholders: Map<String, String>? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        cachedPlaceholders = null
    }

    /** 全部 6 支队伍的当前设置（按序号升序）。 */
    fun settings(): List<TeamSetting> = (1..TEAM_COUNT).map { team(it) }

    fun team(index: Int): TeamSetting {
        if (index !in 1..TEAM_COUNT) return TeamSetting(index)
        val p = prefs
        val enabled = p?.getBoolean(KEY_PREFIX + index + KEY_ENABLED_SUFFIX, true) ?: true
        val level = p?.getInt(KEY_PREFIX + index + KEY_LEVEL_SUFFIX, 0) ?: 0
        return TeamSetting(index, enabled, level)
    }

    fun setParticipating(index: Int, value: Boolean) {
        if (index !in 1..TEAM_COUNT) return
        prefs?.edit()?.putBoolean(KEY_PREFIX + index + KEY_ENABLED_SUFFIX, value)?.apply()
        cachedPlaceholders = null
    }

    fun setTargetLevel(index: Int, value: Int) {
        if (index !in 1..TEAM_COUNT) return
        val level = value.coerceIn(0, MAX_TARGET_LEVEL)
        prefs?.edit()?.putInt(KEY_PREFIX + index + KEY_LEVEL_SUFFIX, level)?.apply()
        cachedPlaceholders = null
    }

    fun targetLevel(index: Int): Int = team(index).targetLevel

    /** 勾选的队伍序号（升序，1 基）——对应桌面端 `checked_conquest_teams`。 */
    fun participatingTeams(): List<Int> =
        settings().filter { it.participating }.map { it.index }

    /** 真正会参与脚本的队伍：勾选且等级非 0。 */
    fun activeTeams(): List<TeamSetting> = settings().filter { it.active }

    /**
     * 脚本占位符表。规则里的 `{teams}` / `{levelN}` 等会被替换成当前设置：
     *  - `{teams}`        → 勾选的队伍序号，逗号分隔，如 `1,2,3`
     *  - `{active_teams}` → 真正参与（等级非 0）的队伍序号，如 `1,3`
     *  - `{levels}`       → 参与队伍的目标等级，逗号分隔，如 `96,88,87`
     *  - `{level1}`~`{level6}` → 对应队伍的目标等级（0 表示不参与）
     */
    fun placeholderValues(): Map<String, String> =
        cachedPlaceholders ?: buildPlaceholders().also { cachedPlaceholders = it }

    private fun buildPlaceholders(): Map<String, String> {
        val all = settings()
        val participating = all.filter { it.participating }
        val active = all.filter { it.active }
        val map = LinkedHashMap<String, String>()
        map["teams"] = participating.joinToString(",") { it.index.toString() }
        map["active_teams"] = active.joinToString(",") { it.index.toString() }
        map["levels"] = active.joinToString(",") { it.targetLevel.toString() }
        all.forEach { map["level${it.index}"] = it.targetLevel.toString() }
        return map
    }

    /** 规则文本里的占位符替换；未匹配到的占位符原样保留，方便暴露配置错误。 */
    fun expand(text: String): String {
        if (text.indexOf('{') < 0) return text
        var result = text
        for ((key, value) in placeholderValues()) {
            result = result.replace("{$key}", value)
        }
        return result
    }

    /** 给远程日志/本地日志用的一行摘要，如 `队伍=1,2,3 等级=96,88,87`。 */
    fun summary(): String {
        val active = activeTeams()
        if (active.isEmpty()) return "队伍=无（未勾选或等级全为 0）"
        return "队伍=" + active.joinToString(",") { it.index.toString() } +
            " 等级=" + active.joinToString(",") { it.targetLevel.toString() }
    }

    /** 完整快照（JSON），便于把设置整包交给脚本或上报服务端排查。 */
    fun snapshotJson(): String {
        val arr = JSONArray()
        settings().forEach { t ->
            arr.put(
                JSONObject()
                    .put("index", t.index)
                    .put("participating", t.participating)
                    .put("target_level", t.targetLevel)
                    .put("active", t.active)
            )
        }
        return JSONObject()
            .put("teams", arr)
            .put("active_teams", JSONArray(activeTeams().map { it.index }))
            .toString()
    }
}
