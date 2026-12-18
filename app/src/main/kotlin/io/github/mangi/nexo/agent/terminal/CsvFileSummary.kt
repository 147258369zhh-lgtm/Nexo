package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import io.github.mangi.nexo.data.csv.CsvRecords
import java.math.BigDecimal
import org.json.JSONObject

internal object CsvFileSummary {
    fun calculate(chunks: Sequence<String>, groupBy: String, sumColumn: String): JSONObject {
        var groupIndex = -1
        var sumIndex = -1
        var rows = 0L
        var total = BigDecimal.ZERO
        val groups = linkedMapOf<String, BigDecimal>()
        try {
            CsvRecords.forEach(chunks, maxColumns = 1024, maxFieldLength = 4096) { row ->
                if (groupIndex < 0) {
                    fun indexOf(name: String): Int = row.indices.singleOrNull { row[it] == name }
                        ?: throw FileToolException("CSV_COLUMN_INVALID", "所选列必须与唯一的表头名称完全一致")
                    groupIndex = indexOf(groupBy)
                    sumIndex = indexOf(sumColumn)
                } else {
                    val number = row[sumIndex].trim().toBigDecimalOrNull()
                    if (number == null || number.scale() !in -4096..4096)
                        throw FileToolException("CSV_NUMBER_INVALID", "第 ${rows + 1} 条数据的数值缺失或不是可计算的十进制数")
                    val group = row[groupIndex]
                    if (groups.size >= 512 && group !in groups)
                        throw FileToolException("FILE_OUTPUT_LIMIT", "分类过多，请用表格或数据库工具分批处理")
                    groups[group] = (groups[group] ?: BigDecimal.ZERO) + number
                    total += number
                    rows++
                }
            }
        } catch (_: IllegalArgumentException) {
            throw FileToolException("CSV_INVALID", "CSV 格式、列数或字段长度不符合要求")
        }
        val byGroup = JSONObject()
        groups.forEach { (group, value) -> byGroup.put(group, value.toPlainString()) }
        val result = JSONObject().put("rows", rows).put("group_by", groupBy).put("sum_column", sumColumn)
            .put("by_group", byGroup).put("total", total.toPlainString())
        if (result.toString().length > 16_000)
            throw FileToolException("FILE_OUTPUT_LIMIT", "完整汇总超过单次返回上限，请用表格或数据库工具分批处理")
        return result
    }
}
