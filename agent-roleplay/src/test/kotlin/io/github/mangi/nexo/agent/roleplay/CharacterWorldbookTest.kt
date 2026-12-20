package io.github.mangi.nexo.agent.roleplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CharacterWorldbookTest {
    @Test
    fun keywordsSecondaryKeysAndRecursionProduceOrderedUniqueEntries() {
        val card = card(""""recursive_scanning":true,"scan_depth":2,"entries":[
          {"id":1,"keys":["小镇"],"content":"灯塔","enabled":true,"insertion_order":2},
          {"id":1,"keys":["灯塔"],"content":"小镇与海","enabled":true,"insertion_order":1,"position":"before_char"},
          {"keys":["小镇"],"secondary_keys":["夜晚"],"selective":true,"content":"夜景","enabled":true,"insertion_order":3},
          {"constant":true,"content":"禁用","enabled":false},
          {"keys":["不存在"],"content":"不出现","enabled":true}
        ]""")
        val result = CharacterWorldbook.resolve(card, listOf("我走进小镇", "夜晚"), 1000) { it.length }
        assertEquals("小镇与海", result.beforeCharacter)
        assertEquals("灯塔\n\n夜景", result.afterCharacter)
    }

    @Test
    fun disabledRecursionAndEmptySecondaryKeysDoNotActivateEntries() {
        val card = card(""""entries":[
          {"keys":["入口"],"content":"暗号","enabled":true},
          {"keys":["暗号"],"content":"隐藏","enabled":true},
          {"keys":["入口"],"secondary_keys":[],"selective":true,"content":"空条件","enabled":true}
        ]""")
        assertEquals("暗号", CharacterWorldbook.resolve(card, listOf("入口"), 100) { it.length }.afterCharacter)
    }

    @Test
    fun budgetKeepsCompleteConstantEntriesAndHonorsExplicitZero() {
        val body = """"token_budget":6,"entries":[
          {"constant":true,"content":"常驻","enabled":true,"insertion_order":9},
          {"keys":["x"],"content":"过长的完整条目","enabled":true,"priority":100},
          {"keys":["x"],"content":"短句","enabled":true,"insertion_order":1}
        ]"""
        val result = CharacterWorldbook.resolve(card(body), listOf("x"), 100) { it.length }
        assertEquals("短句\n\n常驻", result.afterCharacter)
        assertFalse(result.afterCharacter.contains("过长"))
        assertEquals("", CharacterWorldbook.resolve(card(body.replace("\"token_budget\":6", "\"token_budget\":0")), listOf("x"), 100) { it.length }.afterCharacter)
    }

    @Test
    fun ordinaryWordsRemainLiteralWhileSafeRegexMatchesAndInvalidRegexDoesNotCrash() {
        val card = card(""""entries":[
          {"keys":["A.B"],"use_regex":true,"content":"字面词","enabled":true,"extensions":{"position":0,"case_sensitive":true}},
          {"keys":["/hello/i"],"content":"表达式","enabled":true},
          {"keys":["/[bad/"],"content":"无效","enabled":true}
        ]""")
        val result = CharacterWorldbook.resolve(card, listOf("A.B HELLO"), 100) { it.length }
        assertEquals("字面词", result.beforeCharacter)
        assertEquals("表达式", result.afterCharacter)
        assertEquals(listOf(2), CharacterWorldbook.unsupportedEntries(card).map { it.index })
        assertTrue(CharacterWorldbook.resolve(card, listOf("a.b"), 100) { it.length }.beforeCharacter.isEmpty())
    }

    @Test
    fun sillyTavernObjectMapAtDepthSelectiveLogicWholeWordsProbabilityAndDecorativeFlagsWork() {
        val card = card(""""entries":{
          "0":{"key":["cat"],"content":"整词猫","disable":false,"order":1,"matchWholeWords":true,"position":0},
          "1":{"key":["/dragon|wyrm/i"],"content":"深度龙设定","disable":false,"order":2,"position":4,"depth":2,"role":1},
          "2":{"key":["森林"],"keysecondary":["雨","雪"],"selective":true,"selectiveLogic":2,"content":"晴朗森林","order":3},
          "3":{"key":["森林"],"keysecondary":["雾","风"],"selective":true,"selectiveLogic":3,"content":"风雨迷雾","order":4},
          "4":{"key":["概率"],"content":"命中概率","order":5,"probability":40,"useProbability":true},
          "5":{"constant":true,"content":"@@depth 2\n装饰正文","extensions":{"group":"g1","cooldown":2}},
          "6":{"keys":["/(a+)+$/"],"content":"灾难正则","enabled":true}
        }""")

        val hit = CharacterWorldbook.resolve(
            card = card,
            messages = listOf("a cat saw a DRAGON in 森林 with 雾 and 风 and 概率 " + "a".repeat(10_000) + "!"),
            inputTokenBudget = 1000,
            estimateTokens = { it.length },
            random = { 25.0 },
        )
        assertEquals("整词猫", hit.beforeCharacter)
        assertEquals(listOf(WorldbookDepthEntry("深度龙设定", depth = 2, role = "user", order = 2)), hit.atDepth)
        assertTrue(hit.afterCharacter.contains("晴朗森林"))
        assertTrue(hit.afterCharacter.contains("风雨迷雾"))
        assertTrue(hit.afterCharacter.contains("命中概率"))
        assertTrue(hit.afterCharacter.contains("装饰正文"))
        assertFalse(hit.afterCharacter.contains("@@depth"))
        assertFalse(hit.afterCharacter.contains("灾难正则"))

        // Whole-word check: "scatter" must NOT trigger "cat", and probability 40 with roll 80 must NOT trigger.
        val miss = CharacterWorldbook.resolve(
            card = card,
            messages = listOf("scatter 森林 雨 概率"),
            inputTokenBudget = 1000,
            estimateTokens = { it.length },
            random = { 80.0 },
        )
        assertEquals("", miss.beforeCharacter)
        assertFalse(miss.afterCharacter.contains("晴朗森林"))
        assertFalse(miss.afterCharacter.contains("命中概率"))
    }

    private fun card(book: String) = CharacterCardCodec.decodeJson(
        """{"spec":"chara_card_v2","data":{"name":"角色","character_book":{$book}}}""",
    )
}
