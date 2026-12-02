package com.sakura.gamebox

import com.sakura.gamebox.team.TeamSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 队伍占位符的纯 JVM 测试（不依赖 Android 运行时）。
 *
 * `TeamSettingsStore` 未 init 时所有读取都走默认值：6 支队伍全部勾选、等级全 0。
 * 这里验证占位符替换的语法与兜底行为；真实持久化由仪器化测试覆盖。
 */
class TeamSettingsStoreTest {

    @Test
    fun placeholderValuesContainAllTeams() {
        val values = TeamSettingsStore.placeholderValues()
        assertEquals("1,2,3,4,5,6", values["teams"])
        // 默认等级全 0 → 没有「真正参与」的队伍
        assertEquals("", values["active_teams"])
        assertEquals("", values["levels"])
        for (i in 1..TeamSettingsStore.TEAM_COUNT) {
            assertEquals("0", values["level$i"])
        }
    }

    @Test
    fun expandReplacesKnownPlaceholders() {
        val text = "队伍{teams} 等级{level1} 参与{active_teams}"
        assertEquals("队伍1,2,3,4,5,6 等级0 参与", TeamSettingsStore.expand(text))
    }

    @Test
    fun expandLeavesUnknownPlaceholdersUntouched() {
        val text = "{unknown} 与 {level9}"
        assertEquals(text, TeamSettingsStore.expand(text))
    }

    @Test
    fun expandIsNoOpWithoutPlaceholder() {
        assertEquals("一键补兵", TeamSettingsStore.expand("一键补兵"))
    }

    @Test
    fun summaryMentionsEmptyState() {
        assertTrue(TeamSettingsStore.summary().contains("无"))
    }
}
