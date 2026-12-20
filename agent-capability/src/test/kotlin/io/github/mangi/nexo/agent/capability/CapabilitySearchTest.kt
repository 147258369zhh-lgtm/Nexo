package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.junit.Assert.*
import org.junit.Test

class CapabilitySearchTest {
    @Test fun equivalentOperationsPreferHealthyLayersWithoutCollapsingServicesOrWrites() {
        val layers = listOf("observe_screen", "browser_use", "native_read", "terminal")
            .map { row(it, "查看文件") }
        for (end in layers.indices) {
            val selected = CapabilitySearch.select("查看文件", layers) { id ->
                layers.indexOfFirst { it.id == id } <= end
            }
            assertEquals(layers[end], selected.single())
        }
        val separate = layers + listOf(row("mcp_a_file", "查看文件"), row("mcp_b_file", "查看文件"),
            row("save_file", "查看文件").copy(effectClass = EffectClass.REVERSIBLE_WRITE))
        assertEquals(4, CapabilitySearch.select("查看文件", separate).size)
    }

    private fun row(id: String, description: String = "执行 Shell 命令", available: Boolean = true) =
        CapabilitySummary(id, "native", description, EffectClass.READ, available, false)

    @Test fun linuxPackageWordsFindTheExistingTerminalRatherThanInventingTools() {
        val results = CapabilitySearch.rank("Linux Python", listOf(row("read_file"), row("terminal")))
        assertEquals(listOf("terminal"), results.map { it.id })
    }

    @Test fun exactAndMultipleTermsRankMatchingLiveToolsBeforeUnrelatedOrUnavailableOnes() {
        val results = CapabilitySearch.rank("calendar search", listOf(
            row("old_calendar", "calendar search", false), row("calendar_search", "calendar search events"),
            row("file_search", "search text"), row("terminal")))
        assertEquals("calendar_search", results.first().id)
        assertEquals("old_calendar", results.last().id)
        assertFalse(results.any { it.id == "terminal" })
    }

    @Test fun chineseAndSkillAliasesRemainMetadataSearchOnly() {
        assertEquals("skills_list", CapabilitySearch.rank("技能库", listOf(row("skills_list"))).single().id)
        assertTrue(CapabilitySearch.rank("不存在的服务", listOf(row("terminal"))).isEmpty())
        assertTrue(CapabilitySearch.rank(" ", listOf(row("terminal"))).isEmpty())
    }

    @Test fun naturalChineseTasksDistinguishPurposeAndSource() {
        val tools = listOf("terminal", "terminal_job", "cloud_document", "cloud_media", "grep_files",
            "glob_files", "input_text", "skills_list").map { row(it, "") } + listOf(
            row("plugin__notes__export", "导出笔记"),
            row("mcp_notes_export", "导出笔记"), row("ssh_export", "导出笔记").copy(namespace = "ssh"),
        )
        val scenarios = mapOf(
            "请用ＦＦｍｐｅｇ把视频转码" to "terminal",
            "让脚本作为后台任务运行" to "terminal_job",
            "请从扫描件提取表格" to "cloud_document",
            "在项目里按文件名查找" to "glob_files",
            "在项目里搜索文件内容" to "grep_files",
            "通过无线调试输入英文" to "input_text",
            "请用二代插件导出笔记" to "plugin__notes__export",
            "请用MCP导出笔记" to "mcp_notes_export",
            "在远端电脑上导出笔记" to "ssh_export",
        )
        scenarios.forEach { (query, expected) ->
            assertEquals(query, expected, CapabilitySearch.rank(query, tools).firstOrNull()?.id)
        }
    }

    @Test fun bm25UsesCorpusRarityFrequencySaturationAndLength() {
        fun first(query: String, vararg docs: CapabilitySummary) = CapabilitySearch.rank(query, docs.toList()).first().id
        val common = (1..10).map { row("common_$it", "report") }
        assertEquals("rare", first("report zircon", row("rare", "zircon"), *common.toTypedArray()))
        assertEquals("twice", first("zircon", row("once", "zircon text"), row("twice", "zircon zircon")))
        assertEquals("short", first("zircon", row("long", "zircon " + "padding ".repeat(30)), row("short", "zircon")))
        assertEquals("both", first("zircon cobalt", row("repeat", "zircon ".repeat(50)), row("both", "zircon cobalt")))
    }

    @Test fun exactIdAndCurrentFilteredSnapshotSurviveCachedQueries() {
        val rows = mutableListOf(row("mcp__calendar-find", ""), row("lookup", "mcp calendar find"))
        val query = "MCP__CALENDAR-FIND"
        assertEquals(rows[0], CapabilitySearch.rank(query, rows).first())
        rows[0] = rows[0].copy(available = false)
        assertEquals(listOf("mcp__calendar-find", "lookup"), CapabilitySearch.rank(query, rows).map { it.id })
        rows.removeAt(0)
        assertEquals(rows, CapabilitySearch.rank(query, rows))
        rows[0] = row("lookup", "完全不同")
        assertTrue(CapabilitySearch.rank(query, rows).isEmpty())
    }

    @Test(timeout = 5_000) fun boundedQueriesOverALargeCatalogIncludeTheLastCandidate() {
        val rows = List(2000) { row("tool_$it", "工作区 文件查找 ".repeat(8)) } + row("needle", "发票验真")
        val longQuery = "查验发票" + "。".repeat(100_000) + "文件查找"
        repeat(100) {
            assertEquals("needle", CapabilitySearch.rank(longQuery, rows).single().id)
        }
        val manyWords = (1..40).joinToString(" ") { "absent$it" }
        assertTrue(CapabilitySearch.rank("$manyWords 发票", rows).isEmpty())
    }
}
