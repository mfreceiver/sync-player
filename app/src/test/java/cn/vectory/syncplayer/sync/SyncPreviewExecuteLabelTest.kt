package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.R
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 合并计划（ADR-049）执行/确认按钮文案：只按计划里实际存在的动作组合选资源。
 * 断言资源 id（不锁文案）。
 */
class SyncPreviewExecuteLabelTest {

    @Test
    fun `label follows the action groups present in the plan`() {
        // 无计划 / 空计划：回退到中性的「确认下载」
        assertEquals(R.string.sync_preview_confirm_download, executeLabel(null))
        assertEquals(R.string.sync_preview_confirm_download, executeLabel(PlanSummary(0, 0L, 0, 0L)))

        assertEquals(R.string.sync_preview_confirm_download, executeLabel(PlanSummary(2, 20L, 0, 0L)))
        assertEquals(R.string.sync_preview_confirm_remove_local, executeLabel(PlanSummary(0, 0L, 1, 10L)))
        assertEquals(
            R.string.sync_preview_confirm_delete,
            executeLabel(PlanSummary(0, 0L, 1, 10L, permanentCount = 1)),
        )
        assertEquals(
            R.string.sync_preview_confirm_download_and_remove,
            executeLabel(PlanSummary(2, 20L, 1, 10L)),
        )
        assertEquals(
            R.string.sync_preview_confirm_download_and_delete,
            executeLabel(PlanSummary(2, 20L, 1, 10L, permanentCount = 1)),
        )
        assertEquals(
            R.string.sync_preview_confirm_remove_and_delete,
            executeLabel(PlanSummary(0, 0L, 2, 20L, permanentCount = 1)),
        )
        assertEquals(
            R.string.sync_preview_confirm_all,
            executeLabel(PlanSummary(2, 20L, 3, 30L, permanentCount = 1)),
        )
    }
}
