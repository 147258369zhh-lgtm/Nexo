package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.GoalId
import io.github.zhh_lgtm.nexo.kernel.api.PlanDocument
import io.github.zhh_lgtm.nexo.kernel.api.PlanId
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowRequirementsTest {
    @Test
    fun criteriaExtractsDistinctListItemsAndFallsBackWhenTheListIsTooLarge() {
        assertEquals(
            listOf("核对现状", "迁移模块"),
            WorkflowRequirements.criteria("目标说明\n- 核对现状\n1. 迁移模块\n- 核对现状"),
        )

        val oversized = (1..101).joinToString("\n") { "$it. 条件$it" }
        assertTrue(WorkflowRequirements.criteria(oversized).isEmpty())
    }

    @Test
    fun planModificationIntentRecognizesEditsWithoutMatchingOrdinaryRequests() {
        assertTrue(WorkflowRequirements.modifiesPlan("把第二步改成先跑测试"))
        assertFalse(WorkflowRequirements.modifiesPlan("请解释当前计划的风险"))
    }

    @Test
    fun projectionPreservesSavedStepsAndProjectsReviewedListItems() {
        val saved = PlanDocument(
            planId = PlanId("plan-1"),
            goalId = GoalId("goal-1"),
            revision = 3,
            steps = listOf(
                PlanStep(
                    id = "s1",
                    title = "检查现状",
                    description = "读取模块结构",
                    requiredCapabilities = setOf("file_read"),
                    effectClass = EffectClass.READ,
                    verification = "记录依赖图",
                    reversible = true,
                ),
                PlanStep(
                    id = "s2",
                    title = "迁移实现",
                    description = "移动纯逻辑",
                    dependsOn = setOf("s1"),
                    effectClass = EffectClass.HIGH_RISK,
                    estimatedCost = "small",
                    verification = "模块测试通过",
                    reversible = false,
                ),
            ),
        )

        val savedProjection = WorkflowRequirements.projection("- 新方案不覆盖已保存步骤", saved)
        assertEquals(2, savedProjection.length())
        assertEquals("s2", savedProjection.getJSONObject(1).getString("id"))
        assertEquals(JSONArray().put("s1").toString(), savedProjection.getJSONObject(1).getJSONArray("depends_on").toString())
        assertEquals("HIGH_RISK", savedProjection.getJSONObject(1).getString("effect"))
        assertFalse(savedProjection.toString().contains("新方案"))

        val reviewedProjection = WorkflowRequirements.projection("方案\n- **先梳理边界**\n2. 迁移实现", null)
        assertEquals(2, reviewedProjection.length())
        assertEquals("先梳理边界", reviewedProjection.getJSONObject(0).getString("title"))
        assertEquals("核对实际结果", reviewedProjection.getJSONObject(1).getString("verification"))
    }

    @Test
    fun onlyStructuredActionablePlansBecomeReviewable() {
        assertEquals(null, WorkflowRequirements.structuredPlan("1. 无法处理该请求\n2. 建议了解风险"))
        assertEquals(null, WorkflowRequirements.structuredPlan("{\"type\":\"executable_plan\",\"steps\":[{\"title\":\"分析报告\"}]}"))
        val valid = "## 可执行计划\n1. 整理报告\n核验：汇总文件包含全部报告"
        assertEquals(1, WorkflowRequirements.structuredPlan(valid)?.length())
    }

    @Test
    fun reviewedActionsAndSavedStepsUseTheSameValidation() {
        fun assertReview(expected: Boolean, title: String, verification: String) {
            val body = "## 可执行计划\n1. $title\n核验：$verification"
            val plan = PlanDocument(
                planId = PlanId("review"), goalId = null, revision = 0,
                steps = listOf(PlanStep("s1", title, description = "", verification = verification, reversible = true)),
                reviewOnly = true,
            )
            assertEquals(title, expected, WorkflowRequirements.structuredPlan(body) != null)
            assertEquals(title, expected, WorkflowRequirements.isExecutableReview(plan))
        }
        assertReview(true, "检查风险", "列出所有高风险依赖")
        assertReview(true, "补充不支持的格式说明", "说明文档已列出限制")
        assertReview(false, "执行已审阅的方案", "模块测试通过")
        assertReview(false, "无法执行此请求", "模块测试通过")
        assertReview(false, "建议先了解风险", "模块测试通过")
        assertReview(false, "检查风险", "核对实际结果。")
        assertReview(false, "检查风险", "核对执行结果")
    }

    @Test
    fun eachActionRequiresExactlyOneVerification() {
        val body = "## 可执行计划\n1. 检查风险\n核验：列出风险清单"
        assertEquals(null, WorkflowRequirements.structuredPlan("$body\n核验：清单包含风险等级"))
        assertEquals(null, WorkflowRequirements.structuredPlan(body.replace("1.", "核验：孤立核验\n1.")))
    }

    @Test
    fun naturalMarkdownPlansAreExtracted() {
        val markdown = "下面是建议。\n### 实施方案\n1. 检查报告\n- **核验**：列出所有报告\n2. 整理结果\n验收：汇总内容完整"
        val steps = checkNotNull(WorkflowRequirements.structuredPlan(markdown))
        assertEquals(2, steps.length())
        assertEquals("列出所有报告", steps.getJSONObject(0).getString("verification"))
        assertEquals(2, WorkflowRequirements.structuredPlan("1. 检查报告\n2. 整理结果")?.length())
    }

    @Test
    fun executionObjectiveKeepsTheRequestUnlessItWasOnlyAPlanReviewPrompt() {
        val steps = listOf(PlanStep("s1", "运行测试", "核对结果", verification = "测试通过", reversible = true))
        val reviewPrompt = PlanDocument(
            planId = PlanId("plan-review"), goalId = null, revision = 0, steps = steps,
            originalRequest = "先列计划让我看",
        )
        assertEquals("运行测试 核对结果", WorkflowRequirements.executionObjective(reviewPrompt))

        val directRequest = reviewPrompt.copy(originalRequest = "修复重构后的编译错误")
        assertEquals("修复重构后的编译错误\n运行测试 核对结果", WorkflowRequirements.executionObjective(directRequest))
    }
}
