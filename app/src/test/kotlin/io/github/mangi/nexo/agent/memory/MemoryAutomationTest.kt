package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalMode
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import io.github.zhh_lgtm.nexo.memory.MemorySemanticStatus
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import io.github.zhh_lgtm.nexo.memory.TaskMemoryItem
import io.github.zhh_lgtm.nexo.memory.TaskMemorySelector
import android.app.Application
import io.github.mangi.nexo.storage.withTransaction
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.fork.learning.LearningDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36, 37], application = Application::class)
class MemoryAutomationTest {
    @Test fun explicitScopedNotesBecomeActiveAndDoNotLeakToOtherSubjects() = runBlocking {
        val chat = SubjectMemory.access(conversationId = "drawing")
        val meeting = SubjectMemory.access(meetingId = "design-review", taskId = "followup")
        assertEquals(listOf("global", "task:followup", "meeting:design-review"), meeting.readable.map { it.key })
        assertEquals("meeting:design-review", MemoryAutomaticExtractor.resolveScope("current", meeting.readable.map { it.key }))
        assertNull(MemoryAutomaticExtractor.resolveScope("project", chat.readable.map { it.key }))
        assertNull(SubjectMemory.explicitNote("请记住：API Key 不应被保存", chat.readable))
        assertNull(SubjectMemory.explicitNote("请记住：固定用深蓝色绘制背景", SubjectMemory.access().readable))
        val saved = listOf(
            "请记住：固定用深蓝色绘制背景" to chat,
            "记住：下次设计评审核对按钮对比度" to meeting,
            "全局记住：所有对话默认用中文答复" to chat,
        ).map { (message, access) ->
            val note = requireNotNull(SubjectMemory.explicitNote(message, access.readable))
            requireNotNull(repository.propose(note.scope, "core", note.text, note.text, note.text,
                "${access.owner.key}/message:fixture", explicitlyRequested = true))
        }
        assertTrue(saved.all { it.status == "active" })
        assertEquals(setOf(saved[0].id, saved[2].id), repository.active(chat.readable).map { it.id }.toSet())
        assertEquals(setOf(saved[1].id, saved[2].id), repository.active(meeting.readable).map { it.id }.toSet())
        assertEquals(listOf(saved[2].id), repository.active(SubjectMemory.access(conversationId = "other").readable).map { it.id })
        val chatKeys = chat.readable.map { it.key }.toSet()
        val selected = TaskMemorySelector.select(saved.map { TaskMemoryItem(it.id, it.scope, it.content, it.source, true) },
            chatKeys, "继续", 32_000).selected
        assertEquals(setOf(saved[0].id, saved[2].id), selected.map { it.id }.toSet())
    }

    @Test fun explicitCaptureWorksWithoutAutomaticExtractionAndInjectsOnlyIntoItsOwner() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.setMemoryEnabled(true)
        io.github.mangi.nexo.data.repository.AgentMemoryRepository.resetForTests(context)
        val prefs = context.getSharedPreferences("nexo_memory_automation", android.content.Context.MODE_PRIVATE)
        val learningPrefs = context.getSharedPreferences("nexo_learning_settings", android.content.Context.MODE_PRIVATE)
        val learningWasEnabled = learningPrefs.getBoolean("enabled", true)
        assertTrue(prefs.edit().putBoolean("extract", false).commit())
        assertTrue(learningPrefs.edit().putBoolean("enabled", false).commit())
        try {
            val myRoom = SubjectMemory.access(meetingId = "5f2a65d3-2a6d-4f7c-8072-3facbeca1ca5")
            val otherRoom = SubjectMemory.access(meetingId = "other-room")
            val note = "下次评审保留深蓝色按钮"
            val source = "${myRoom.owner.key}/message:e12e1b12-5f24-43c7-acfd-3b750ab8aa99"
            repeat(2) { MemoryAutomationCapture.capture(context, "memo-run", source, "请记住：$note", myRoom.readable) }
            val stored = LearningDatabase.get(context).memoryDao().entries()
            assertEquals(listOf(myRoom.owner.key), stored.map { it.scope })
            assertEquals("active", stored.single().status)
            assertEquals(0, LearningDatabase.get(context).memoryDao().queueSize())
            assertTrue(TaskMemoryContextLoader.build(context, myRoom.readable, "继续", 4096).coreContent.contains(note))
            assertFalse(TaskMemoryContextLoader.build(context, otherRoom.readable, "继续", 16_000).coreContent.contains(note))
        } finally {
            prefs.edit().remove("extract").commit()
            learningPrefs.edit().putBoolean("enabled", learningWasEnabled).commit()
            LearningDatabase.closeForTests()
        }
    }

    @Test fun humanCommandsCorrectForgetAndRecallWithoutCrossingConversationOrMeetingBoundaries() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        LearningDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.setMemoryEnabled(true)
        io.github.mangi.nexo.data.repository.AgentMemoryRepository.resetForTests(context)
        val db = LearningDatabase.get(context)
        val repository = MemoryReviewRepository(db)
        val owners = listOf(SubjectMemory.access(conversationId = "command-a"), SubjectMemory.access(meetingId = "command-a"))
        val others = listOf(SubjectMemory.access(conversationId = "command-b"), SubjectMemory.access(meetingId = "command-b"))
        try {
            owners.forEachIndexed { index, owner ->
                suspend fun send(id: String, message: String, previous: String? = null) {
                    val source = "${owner.owner.key}/message:$id"
                    MemoryAutomationCapture.capture(context, "test-$index-$id", source, message, owner.readable, confirmedConclusion = previous)
                }
                val original = "版式使用珊瑚橙色"
                val updated = "版式使用靛蓝紫色"
                val pending = requireNotNull(repository.propose(owner.owner, "core", "版式", original, original, "background"))
                assertTrue(repository.search(owner.readable, "珊瑚橙色").isEmpty())
                send("first", "记住：版式 = $original")
                assertEquals(pending.id, repository.search(owner.readable, "珊瑚橙色").single().id)
                assertTrue(others.all { repository.search(it.readable, "珊瑚橙色").isEmpty() })
                assertTrue(TaskMemoryContextLoader.build(context, owner.readable, "看版式", 8192).coreContent.contains(original))
                send("revision", "更正记忆：版式 = $updated")
                assertTrue(repository.search(owner.readable, "珊瑚橙色").isEmpty())
                assertEquals(updated, repository.search(owner.readable, "靛蓝紫色").single().content)
                send("forget", "忘记：版式")
                send("first", "记住：版式 = $original")
                send("revision", "更正记忆：版式 = $updated")
                assertTrue(repository.active(owner.readable).isEmpty())
                assertTrue(repository.search(owner.readable, "靛蓝紫色").isEmpty())
                assertFalse(TaskMemoryContextLoader.build(context, owner.readable, "看版式", 8192).coreContent.contains(updated))
                assertNull(repository.propose(owner.owner, "core", "版式", original, original, "another background turn"))
                val confirmed = "评审在桂花厅进行"
                send("confirm", "确认结论", confirmed)
                assertEquals(confirmed, repository.search(owner.readable, "桂花厅").single().content)
                assertTrue(others.all { repository.search(it.readable, "桂花厅").isEmpty() })
            }
            val owner = owners.first()
            MemoryAutomationCapture.capture(context, "global-explicit", "fixture", "全局记住：回复时优先使用简体中文", owner.readable)
            assertEquals("global", repository.search(others.first().readable, "简体中文").single().scope)
            assertTrue(db.memoryDao().jobs().all { it.text.isEmpty() && it.attempts == 0 })
        } finally {
            LearningDatabase.closeForTests()
        }
    }

    @Test fun explicitCategoriesPersistAndExpiryAndSubjectIsolationAreIndependent() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val database = LearningDatabase.inMemoryForTests(context)
        try {
            val now = 10_000L
            val owner = SubjectMemory.access(meetingId = "category-room")
            val repository = MemoryReviewRepository(database) { now }
            val labels = mapOf("核心" to "core", "长期" to "long_term", "任务" to "task", "临时" to "working", "其他" to "other")
            val examples = listOf("回复请用简体中文", "机房位于教学楼二楼", "本次演示优先验证搜索结果", "下午三点要预留场地", "图书馆周六开启侧门")
            labels.entries.zip(examples).forEach { (category, text) ->
                val (label, layer) = category
                val note = requireNotNull(SubjectMemory.explicitNote("记住（$label）：$text", owner.readable))
                assertEquals(layer, note.layer)
                assertEquals(owner.owner, note.scope)
                val expiry = MemoryAutomationPolicy.layerExpiry(layer, note.scope, 30, now)
                val row = requireNotNull(repository.propose(note.scope, layer, "类别:$label", note.text, note.text,
                    "fixture", expiresAt = expiry, explicitlyRequested = true))
                assertEquals("active", row.status)
                assertEquals(layer, row.layer)
                if (layer == "working") assertEquals(now + 86_400_000L, row.expiresAt)
            }
            assertEquals(labels.values.toSet(), database.memoryDao().entriesInScope(owner.owner.key).map { it.layer }.toSet())
            assertTrue(database.memoryDao().entriesInScope("conversation:isolated").isEmpty())
            assertNull(SubjectMemory.explicitNote("记住（项目）：这行不属于当前支持的分类", owner.readable))
        } finally { database.close() }
    }

    @Test fun ungroundedGlobalSuggestionStaysWithTheSourceSubject() {
        val allowed = listOf("global", "meeting:design")
        assertEquals("meeting:design", MemoryAutomaticExtractor.resolveAutomaticScope("global", allowed, "这次评审保留原来的页面布局"))
        assertEquals("global", MemoryAutomaticExtractor.resolveAutomaticScope("global", allowed, "所有会话都用中文回答"))
        assertNull(MemoryAutomaticExtractor.resolveAutomaticScope("meeting:other", allowed, "所有会话都用中文回答"))
    }

    @Test fun currentScopeNeverFallsBackToProjectOrUnattachedScope() {
        val projectOnly = listOf("global", "project:alpha")
        assertNull(MemoryAutomaticExtractor.resolveScope("current", projectOnly))
        assertEquals("project:alpha", MemoryAutomaticExtractor.resolveScope("project", projectOnly))
        val meeting = projectOnly + "meeting:room"
        assertEquals("meeting:room", MemoryAutomaticExtractor.resolveScope("current", meeting))
        assertNull(MemoryAutomaticExtractor.resolveScope("project:other", meeting))
    }

    @Test fun projectExperienceIsProposedToTheExperienceLibraryWithItsOwnScope() = runBlocking {
        val item = ExtractedMemory("learning", "project", "long_term", "procedure", "发布检查",
            "发布 APK 前先运行 Gradle 测试并检查签名", "发布前先运行 Gradle 测试并检查签名")
        val scope = requireNotNull(MemoryAutomaticExtractor.resolveScope(item.scope, listOf("global", "project:a", "conversation:one")))
        val proposal = requireNotNull(MemoryAutomaticExtractor.learningProposal(item, scope, "conversation:one"))
        val learning = io.github.mangi.nexo.fork.learning.LearningRepository(db, { now })
        val candidate = (learning.propose(proposal) as io.github.mangi.nexo.fork.learning.LearningProposalResult.Created).candidate
        assertEquals("project:a", candidate.scope)
        assertTrue(db.memoryDao().entries().isEmpty())
        assertTrue(learning.activeRules(setOf("global", "project:a")).isEmpty())
        assertTrue(learning.confirm(candidate.id) is io.github.mangi.nexo.fork.learning.LearningMutationResult.Success)
        assertTrue(learning.promote(candidate.id) is io.github.mangi.nexo.fork.learning.LearningMutationResult.Success)
        assertEquals(listOf("project:a"), learning.activeRules(setOf("global", "project:a")).map { it.scope })
        assertTrue(learning.activeRules(setOf("global", "project:b")).isEmpty())
        assertEquals(proposal.copy(sourceRef = "source"), MemoryAutomaticExtractor.learningProposal(item.copy(target = "memory"), scope, "source"))
        assertTrue(MemoryAutomaticExtractor.isExperience(io.github.mangi.nexo.fork.learning.LearningKind.FAILURE_FIX))
        assertFalse(MemoryAutomaticExtractor.isExperience(io.github.mangi.nexo.fork.learning.LearningKind.FACT))
        assertNull(MemoryAutomaticExtractor.learningProposal(item.copy(kind = "fact"), scope, "source"))
        assertNull(MemoryAutomaticExtractor.learningProposal(item, "project:invalid/id", "source"))
    }
    private lateinit var db: LearningDatabase
    private lateinit var repository: MemoryReviewRepository
    private var now = 1000L
    @Before fun setup() {
        db = LearningDatabase.inMemoryForTests(RuntimeEnvironment.getApplication())
        repository = MemoryReviewRepository(db, { now })
    }
    @After fun close() { db.close() }
    private suspend fun proposal(content: String = "以后请使用中文回答", scope: AgentMemoryScope = AgentMemoryScope.GLOBAL,
        expires: Long? = null, source: String = "conversation:a") =
        requireNotNull(repository.propose(scope, "long_term", "回复语言", content, content, source, expires))

    @Test
    @Config(sdk = [36])
    fun reviewingCandidateDoesNotIntroduceConflictsFromOtherScopes() = runBlocking {
        val firstScope = AgentMemoryScope.project("review-a")
        val otherScope = AgentMemoryScope.project("review-b")
        val other = proposal("以后请使用英文回答", scope = otherScope)
        assertNull(repository.decide(other.id, other.updatedAt, "confirm"))
        val candidate = proposal(scope = firstScope)
        db.memoryDao().update(candidate.copy(status = "butler_review"))
        assertNull(repository.review(candidate.id, candidate.updatedAt))
        var reviewed = db.memoryDao().entry(candidate.id)!!
        assertEquals("", reviewed.conflictIds)
        db.memoryDao().update(reviewed.copy(status = "butler_review"))
        assertNull(repository.decide(reviewed.id, reviewed.updatedAt, "confirm"))
        reviewed = db.memoryDao().entry(candidate.id)!!
        assertEquals("active", reviewed.status)
        assertEquals("", reviewed.conflictIds)
        assertEquals("active", db.memoryDao().entry(other.id)!!.status)
    }

    @Test fun candidatesAreExcludedUntilConfirmedAndNeverCrossScopes() = runBlocking {
        val scope = AgentMemoryScope.project("a")
        val entry = proposal(scope = scope)
        assertTrue(repository.active(listOf(scope)).isEmpty())
        assertNull(repository.decide(entry.id, entry.updatedAt, "confirm"))
        assertEquals(1, repository.active(listOf(scope)).size)
        assertTrue(repository.active(listOf(AgentMemoryScope.GLOBAL, AgentMemoryScope.project("b"))).isEmpty())
        assertEquals(1, repository.search(listOf(scope), "回复语言").size)
    }
    @Test fun parallelEquivalentProposalsProduceOneCandidateAndRejectionStaysRejected() = runBlocking {
        coroutineScope { List(8) { async(Dispatchers.IO) { proposal() } }.awaitAll() }
        assertEquals(1, db.memoryDao().entries().size)
        val entry = db.memoryDao().entries().single()
        assertNull(repository.decide(entry.id, entry.updatedAt, "reject"))
        proposal()
        assertEquals("rejected", db.memoryDao().entries().single().status)
    }
    @Test fun conflictingValueRequiresExplicitDecisionAndSupersedesOldValue() = runBlocking {
        val old = proposal()
        repository.decide(old.id, old.updatedAt, "confirm")
        val changed = proposal("以后请使用英文回答")
        assertEquals("butler_approved", changed.status)
        assertTrue(changed.conflictIds.isNotBlank())
        assertNotNull(repository.decide(changed.id, changed.updatedAt, "confirm"))
        val current = requireNotNull(db.memoryDao().entry(changed.id))
        assertNull(repository.decide(current.id, current.updatedAt, "replace", current.conflictIds))
        assertEquals("superseded", db.memoryDao().entry(old.id)?.status)
        assertEquals("以后请使用英文回答", repository.active(listOf(AgentMemoryScope.GLOBAL)).single().content)
    }
    @Test fun concurrentFactIntroducesConflictBeforeActivation() = runBlocking {
        val first = proposal()
        val second = proposal("以后请使用英文回答")
        repository.decide(first.id, first.updatedAt, "confirm")
        assertNotNull(repository.decide(second.id, second.updatedAt, "confirm"))
        assertEquals("conflict", db.memoryDao().entry(second.id)?.status)
    }
    @Test fun expiredFactsAreNotInjectedOrReturnedFromSearch() = runBlocking {
        val entry = proposal(scope = AgentMemoryScope.task("a"), expires = 2000)
        repository.decide(entry.id, entry.updatedAt, "confirm")
        now = 3000
        assertTrue(repository.active(listOf(AgentMemoryScope.task("a"))).isEmpty())
        assertEquals("", repository.context(listOf(AgentMemoryScope.task("a"))))
    }
    @Test fun parserRequiresVerbatimEvidenceAndDropsFabricatedOrSecretFacts() {
        val source = "以后请使用中文回答，先给结论再解释。"
        val items = JSONArray()
        fun add(content: String, evidence: String) { items.put(JSONObject().put("target", "memory").put("scope", "global")
            .put("topic", "回复语言").put("content", content).put("evidence", evidence)) }
        add("用户偏好中文回答", "以后请使用中文回答")
        add("用户喜欢英文回答", "用户喜欢英文回答")
        add("password=secret-value", "以后请使用中文回答")
        assertEquals(1, MemoryAutomaticExtractor.parse(JSONObject().put("items", items).toString(), source).size)
    }
    @Test fun optOutAndCredentialsNeverBecomeCandidates() = runBlocking {
        assertFalse(MemoryAutomationPolicy.allowed("这段话不要保存到记忆"))
        assertNull(repository.propose(AgentMemoryScope.GLOBAL, "core", "秘密", "password=not-for-memory", "用户原话", "test"))
        assertNull(repository.propose(AgentMemoryScope.GLOBAL, "core", "禁止", "不要记住我的这个习惯", "用户原话", "test"))
    }
    @Test fun dailyBudgetCountsRetriesAndJobsRecoverAfterProcessDeath() = runBlocking {
        val dao = db.memoryDao()
        dao.insertJob(MemoryJob("a", "source", "global", "text", now, status = "running", attempts = 3))
        dao.insertJob(MemoryJob("b", "source", "global", "text", now, attempts = 2))
        assertEquals(5, dao.attemptsSince(now - 1))
        dao.recoverJobs()
        assertEquals("queued", dao.nextJob()?.status)
    }

    @Test fun queueTotalIncludesSourcesOutsideTheRecentHistoryPage() = runBlocking {
        val dao = db.memoryDao()
        repeat(51) { index ->
            dao.insertJob(MemoryJob("queued-$index", "source", "global", "text", now + index))
        }
        assertEquals(40, dao.observeJobs().first().size)
        assertEquals(51, dao.observeQueueSize().first())
        val oldest = requireNotNull(dao.nextJob())
        dao.updateJob(oldest.copy(status = "done", text = ""))
        assertEquals(50, dao.observeQueueSize().first())
    }

    @Test fun similarWordingWithDifferentNumbersAndSignsIsNotDeduplicated() = runBlocking {
        val old = proposal("项目每次运行测试后需要等待 30 分钟，然后再提交所有文件")
        repository.decide(old.id, old.updatedAt, "confirm")
        val changed = proposal("项目每次运行测试后需要等待 31 分钟，然后再提交所有文件")
        assertNotEquals(old.id, changed.id)
        assertEquals("butler_approved", changed.status)
        assertTrue(changed.conflictIds.isNotBlank())
        assertFalse(MemoryAutomationPolicy.equivalent("项目温度阈值是 -10 度", "项目温度阈值是 10 度"))
        assertFalse(MemoryAutomationPolicy.equivalent("文件位置是 /Data/Cache", "文件位置是 /data/cache"))
    }

    @Test fun aNewSourceRenewsTheSameLongTermFactWithoutDuplicatingOrWideningItsScope() = runBlocking {
        val room = AgentMemoryScope.meeting("design")
        val differentRoom = AgentMemoryScope.meeting("other")
        val fact = "版式始终使用深蓝色标题"
        val old = requireNotNull(repository.propose(room, "long_term", "标题样式", fact, fact,
            "meeting:design/message:first", 5000, explicitlyRequested = true))
        now = 2100
        val renewed = requireNotNull(repository.propose(room, "long_term", "标题样式", fact, fact,
            "meeting:design/message:second", 6000, reaffirmedAt = 2000))
        assertEquals(old.id, renewed.id)
        assertEquals(old.createdAt, renewed.createdAt)
        assertEquals("meeting:design/message:second", renewed.source)
        assertEquals(6000L, renewed.expiresAt)
        assertEquals(1, db.memoryDao().entries().size)
        now = 5500
        assertTrue(repository.forPrompt(listOf(AgentMemoryScope.GLOBAL, differentRoom), "深蓝色标题").isEmpty())
        assertEquals(renewed.id, repository.forPrompt(listOf(room), "深蓝色标题").single().id)
    }

    @Test fun delayedReplayAndChangedFactsCannotExtendOrReplaceTheConfirmedMemory() = runBlocking {
        val chat = AgentMemoryScope.conversation("drawing")
        val fact = "版式始终使用深蓝色标题"
        val old = requireNotNull(repository.propose(chat, "long_term", "标题样式", fact, fact,
            "conversation:drawing/message:first", 5000, explicitlyRequested = true))
        now = 2100
        val replay = repository.propose(chat, "long_term", "标题样式", fact, fact,
            "conversation:drawing/message:first", 10000, reaffirmedAt = 2000)
        assertEquals(old, replay)
        val delayed = repository.propose(chat, "long_term", "标题样式", fact, fact,
            "conversation:drawing/message:earlier", 10000, reaffirmedAt = 999)
        assertEquals(old, delayed)
        val changed = requireNotNull(repository.propose(chat, "long_term", "标题样式", "版式始终使用浅灰色标题",
            "版式始终使用浅灰色标题", "conversation:drawing/message:new", 8000, reaffirmedAt = 2000))
        assertNotEquals(old.id, changed.id)
        assertNotEquals("active", changed.status)
        assertEquals(old, repository.active(listOf(chat)).single())
        now = 5100
        val reaffirmedAfterExpiry = requireNotNull(repository.propose(chat, "long_term", "标题样式", fact, fact,
            "conversation:drawing/message:after-expiry", 11000, reaffirmedAt = 5050))
        assertNotEquals(old.id, reaffirmedAfterExpiry.id)
        assertTrue(repository.active(listOf(chat)).isEmpty())
    }

    @Test fun expiredLocalFactCanBeProposedAgainWithNewEvidence() = runBlocking {
        val scope = AgentMemoryScope.task("local")
        val old = proposal(scope = scope, expires = 2000)
        repository.decide(old.id, old.updatedAt, "confirm")
        now = 3000
        val renewed = proposal(scope = scope, expires = 5000)
        assertNotEquals(old.id, renewed.id)
        assertEquals("butler_approved", renewed.status)
        assertTrue(repository.active(listOf(scope)).isEmpty())
        repository.decide(renewed.id, renewed.updatedAt, "confirm")
        assertEquals(renewed.id, repository.active(listOf(scope)).single().id)
    }

    @Test fun explicitUserCorrectionSupersedesOldFactAndPropagatesToContextAndSearch() = runBlocking {
        val old = proposal("以后请使用英文回答", source = "conversation:old")
        repository.decide(old.id, old.updatedAt, "confirm")
        val corrected = requireNotNull(repository.propose(
            AgentMemoryScope.GLOBAL,
            "long_term",
            "回复语言",
            "以后请使用中文回答",
            "不是英文，而是中文",
            "conversation:new",
            correction = true,
        ))
        assertEquals("active", corrected.status)
        assertEquals(old.id, corrected.supersedes)
        assertEquals("conversation:new", corrected.source)
        assertEquals("superseded", db.memoryDao().entry(old.id)?.status)
        assertEquals("conversation:old", db.memoryDao().entry(old.id)?.source)
        assertEquals(listOf(corrected.id), repository.active(listOf(AgentMemoryScope.GLOBAL)).map { it.id })
        val context = repository.context(listOf(AgentMemoryScope.GLOBAL))
        assertTrue(context.contains("中文"))
        assertFalse(context.contains("英文"))
        assertEquals(corrected.id, repository.search(listOf(AgentMemoryScope.GLOBAL), "回复语言").single().id)
    }

    @Test fun correctionDoesNotCrossScopeBoundaries() = runBlocking {
        val projectA = AgentMemoryScope.project("a")
        val projectB = AgentMemoryScope.project("b")
        val old = proposal("以后请使用英文回答", scope = projectA, source = "conversation:old")
        repository.decide(old.id, old.updatedAt, "confirm")
        val attempt = requireNotNull(repository.propose(
            projectB,
            "long_term",
            "回复语言",
            "以后请使用中文回答",
            "不是英文，而是中文",
            "conversation:other",
            correction = true,
        ))
        assertEquals("butler_approved", attempt.status)
        assertTrue(attempt.conflictIds.isBlank())
        assertEquals(old.id, repository.active(listOf(projectA)).single().id)
        assertTrue(repository.active(listOf(projectB)).isEmpty())
    }

    @Test fun correctionCanRestoreAValueThatWasPreviouslySuperseded() = runBlocking {
        val first = proposal("以后请使用中文回答", source = "conversation:first")
        repository.decide(first.id, first.updatedAt, "confirm")
        val second = requireNotNull(repository.propose(AgentMemoryScope.GLOBAL, "long_term", "回复语言",
            "以后请使用英文回答", "不是中文，而是英文", "conversation:second", correction = true))
        assertEquals("active", second.status)
        assertEquals("superseded", db.memoryDao().entry(first.id)?.status)
        val restored = requireNotNull(repository.propose(AgentMemoryScope.GLOBAL, "long_term", "回复语言",
            "以后请使用中文回答", "不是英文，而是中文", "conversation:third", correction = true))
        assertNotEquals(first.id, restored.id)
        assertEquals("active", restored.status)
        assertEquals("superseded", db.memoryDao().entry(second.id)?.status)
        assertEquals(restored.id, repository.active(listOf(AgentMemoryScope.GLOBAL)).single().id)
        assertEquals("conversation:third", restored.source)
    }

    @Test fun correctionFlagRequiresExplicitUserWording() {
        val source = "我说错了，以后请使用中文回答"
        val item = JSONObject()
            .put("target", "memory")
            .put("scope", "global")
            .put("topic", "回复语言")
            .put("content", "以后请使用中文回答")
            .put("evidence", source)
            .put("correction", true)
        val parsed = MemoryAutomaticExtractor.parse(JSONObject().put("items", JSONArray().put(item)).toString(), source).single()
        assertTrue(parsed.correction)
        assertTrue(MemoryAutomationPolicy.looksLikeCorrection(source))
        assertFalse(MemoryAutomationPolicy.looksLikeCorrection("以后请使用中文回答"))
    }

    @Test fun editingCandidateCannotCreateDuplicateFact() = runBlocking {
        val first = proposal()
        val second = proposal("以后请使用英文回答")
        assertNotNull(repository.edit(second.id, first.content))
        assertEquals(second.content, db.memoryDao().entry(second.id)?.content)
    }

    @Test fun softwareButlerRejectsLowValueMemoryBeforeHumanReview() = runBlocking {
        assertNull(repository.propose(
            AgentMemoryScope.GLOBAL,
            "long_term",
            "任务状态",
            "好的好的好的好的好的好的",
            "完成",
            "conversation:noise",
        ))
        assertTrue(db.memoryDao().entries().isEmpty())
    }

    @Test fun hybridSearchExplainsSignalsAndDegradesExplicitlyWithoutSemanticIndex() = runBlocking {
        val project = AgentMemoryScope.project("release")
        val conversation = AgentMemoryScope.conversation("release-chat")
        now = 1_000_000_000L
        val old = confirmed(project, "发布流程", "周三发布产品并检查回滚", "project:release")
        now += 90L * 86_400_000L
        val recent = confirmed(conversation, "发布准备", "周三发布产品，先通知测试组", "conversation:release-chat")

        val result = repository.searchExplained(listOf(project, conversation), "周三发布", limit = 10)

        assertEquals(MemoryRetrievalMode.KEYWORD_ONLY, result.mode)
        assertEquals(MemorySemanticStatus.UNAVAILABLE, result.semanticStatus)
        assertTrue(result.semanticReason.contains("embedding"))
        assertFalse(result.weights.containsKey("semantic"))
        assertEquals(listOf(recent.id, old.id), result.entries.map { it.entry.id })
        val top = result.entries.first().explanation
        assertNull(top.semantic)
        assertTrue(top.keyword > 0.0)
        assertTrue(top.matchedTerms.contains("周三"))
        assertTrue(top.reasons.any { it.contains("关键词命中") })
        assertTrue(top.reasons.any { it.contains("时间") })
        assertTrue(top.reasons.any { it.contains("作用域") })
        assertTrue(top.freshness > result.entries.last().explanation.freshness)
        assertTrue(top.scope > result.entries.last().explanation.scope)
        assertEquals(conversation.key, result.entries.first().entry.scope)
    }

    @Test fun semanticIndexFailureFallsBackWithoutInventingScores() = runBlocking {
        val scope = AgentMemoryScope.project("semantic")
        val entry = confirmed(scope, "构建命令", "发布前运行 ./gradlew assembleRelease", "project:semantic")
        val failing = object : MemorySemanticScorer<MemoryEntry> {
            override suspend fun scores(query: String, entries: List<MemoryEntry>): Map<String, Double> =
                error("embedding service offline")
        }

        val result = repository.searchExplained(listOf(scope), "assembleRelease", semanticScorer = failing)

        assertEquals(MemoryRetrievalMode.KEYWORD_ONLY, result.mode)
        assertEquals(MemorySemanticStatus.FAILED, result.semanticStatus)
        assertTrue(result.semanticReason.contains("IllegalStateException"))
        assertFalse(result.weights.containsKey("semantic"))
        assertEquals(entry.id, result.entries.single().entry.id)
        assertNull(result.entries.single().explanation.semantic)
        assertEquals("project:semantic", result.entries.single().entry.source)
    }

    @Test fun semanticScoresAreOptionalSignalsRatherThanAReplacementForKeywordProvenance() = runBlocking {
        val scope = AgentMemoryScope.project("semantic-ok")
        val entry = confirmed(scope, "构建命令", "发布前运行 ./gradlew assembleRelease", "project:semantic-ok")
        val scorer = object : MemorySemanticScorer<MemoryEntry> {
            override suspend fun scores(query: String, entries: List<MemoryEntry>): Map<String, Double> =
                entries.associate { it.id to 0.75 }
        }

        val result = repository.searchExplained(listOf(scope), "assembleRelease", semanticScorer = scorer)

        assertEquals(MemoryRetrievalMode.HYBRID, result.mode)
        assertEquals(MemorySemanticStatus.AVAILABLE, result.semanticStatus)
        assertEquals(0.45, result.weights.getValue("semantic"), 0.0001)
        assertEquals(entry.id, result.entries.single().entry.id)
        assertEquals(0.75, result.entries.single().explanation.semantic!!, 0.0001)
        assertEquals("project:semantic-ok", result.entries.single().entry.source)
    }

    @Test fun parserAcceptsProseWrappedJsonAndNormalizedPunctuationEvidence() {
        val source = "以后回答请使用中文，而且先给结论！"
        val raw = """
            我已分析用户原话，结果如下：
            {"decisions":[
              {"action":"ADD","scope":"global","layer":"core","kind":"preference","topic":"回复方式","content":"用户偏好中文回答且先给结论","evidence":"以后回答请使用中文 而且先给结论"}
            ]}
            请核对。
        """.trimIndent()
        val parsed = MemoryAutomaticExtractor.parseDecisions(raw, source)
        assertEquals(1, parsed.size)
        assertEquals("回复方式", parsed.single().item.topic)
    }

    @Test fun unconflictedAutoExtractionActivatesImmediatelyWhileConflictWaitsForReview() = runBlocking {
        val scope = AgentMemoryScope.GLOBAL
        val first = requireNotNull(repository.propose(
            scope, "long_term", "代码风格", "默认使用 Kotlin 编写 Android 模块",
            "默认使用 Kotlin 编写 Android 模块", "conversation:auto-1",
            autoActivateWhenUnconflicted = true,
        ))
        assertEquals("active", first.status)

        val conflicted = requireNotNull(repository.propose(
            scope, "long_term", "代码风格", "改用 Java 编写 Android 模块",
            "改用 Java 编写 Android 模块", "conversation:auto-2",
            autoActivateWhenUnconflicted = true,
        ))
        assertEquals("conflict", conflicted.status)
        assertTrue(conflicted.conflictIds.isNotBlank())
    }

    @Test fun naturalPersonalFactsRouteToGlobalWithoutBroadPhraseAndParseNewLayers() {
        val chatScopes = listOf("global", "conversation:chat-1")
        assertEquals(
            "global",
            MemoryAutomaticExtractor.resolveAutomaticScope(
                "global",
                chatScopes,
                "我主力机是一加 13，写 Android 偏好 Kotlin 和 Compose",
                layer = "core",
                domain = "user",
            ),
        )
        assertEquals(
            "conversation:chat-1",
            MemoryAutomaticExtractor.resolveAutomaticScope(
                "global",
                chatScopes,
                "这次先把按钮改成深蓝色",
                layer = "long_term",
                domain = "user",
            ),
        )
        assertEquals(
            "conversation:chat-1",
            MemoryAutomaticExtractor.resolveAutomaticScope(
                "global",
                chatScopes,
                "待办：下午核对构建产物",
                layer = "working",
                domain = "task",
            ),
        )
        val source = "今天出差抵达上海虹桥。遇到 Gradle OOM 先调整 jvmargs。临时先把日志级别调成 debug。"
        val raw = JSONObject().put(
            "decisions",
            JSONArray()
                .put(JSONObject().put("action", "ADD").put("scope", "global").put("layer", "episodic")
                    .put("domain", "event").put("tier", "l3_event").put("kind", "fact").put("topic", "上海出差")
                    .put("content", "用户今天出差抵达上海虹桥").put("evidence", "今天出差抵达上海虹桥"))
                .put(JSONObject().put("action", "ADD").put("scope", "global").put("layer", "experience")
                    .put("domain", "experience").put("kind", "procedure").put("topic", "Gradle OOM 排查")
                    .put("content", "遇到 Gradle OOM 先调整 jvmargs 再重试编译").put("evidence", "遇到 Gradle OOM 先调整 jvmargs"))
                .put(JSONObject().put("action", "ADD").put("scope", "current").put("layer", "working")
                    .put("kind", "fact").put("topic", "调试日志").put("content", "临时把日志级别调成 debug")
                    .put("evidence", "临时先把日志级别调成 debug")),
        ).toString()
        val parsed = MemoryAutomaticExtractor.parseDecisions(raw, source)
        assertEquals(listOf("episodic", "experience", "working"), parsed.map { it.item.layer })
    }

    @Test fun sedimentReviewEvidenceLengthAlignsWithFourCharExtractorMinimum() {
        val decision = io.github.mangi.nexo.fork.learning.SedimentReviewPolicy.reviewMemory(
            topic = "用户称呼",
            content = "用户偏好被称呼为小明同学",
            evidence = "我叫小明",
            source = "conversation:c1/message:1",
        )
        assertTrue("Expected 4-char verbatim evidence to pass SedimentReviewPolicy: ${decision.summary}", decision.approved)
    }

    @Test fun automaticUpdateCannotReintroduceForgottenContentAsActiveOrConflict() = runBlocking {
        val scope = AgentMemoryScope.conversation("privacy")
        val forgotten = confirmed(scope, "出行记录", "每次出发前核对天气预报", scope.key)
        assertEquals(1, repository.forget(scope, forgotten.topic))
        val current = confirmed(scope, "出行安排", "每次出发前核对车票时间", scope.key)
        val presented = current.copy(confidence = 1.0)
        db.memoryDao().update(presented)
        val before = db.memoryDao().entries().associateBy { it.id }
        for (correction in listOf(false, true)) {
            val item = ExtractedMemory("memory", "current", "long_term", "fact", current.topic,
                forgotten.content, "改成每次出发前核对天气预报", correction = correction)
            val decision = MemoryExtractionDecision(MemoryExtractionAction.UPDATE, current.id, item)
            val saved = db.withTransaction {
                MemoryDecisionWriter.applyDecisionInTx(
                    db, db.memoryDao(), repository, decision, MemoryAutomationSettings(captureDecisions = true),
                    listOf("global", scope.key), emptyMap(), "conversation:privacy/msg:2",
                    now, item.evidence, presented, now,
                )
            }
            assertNull(saved)
            assertEquals(before, db.memoryDao().entries().associateBy { it.id })
            assertTrue(repository.conflictInbox().isEmpty())
        }
    }

    @Test fun delayedDecisionsRequireThePresentedRevisionButTolerateOrdinaryAccess() = runBlocking {
        val scope = AgentMemoryScope.conversation("history")
        val entry = confirmed(scope, "代码审查", "代码审查需要运行单元测试", scope.key).copy(confidence = 0.7)
        val dao = db.memoryDao()
        dao.update(entry)
        val item = ExtractedMemory("memory", "current", "long_term", "fact", entry.topic,
            "提交代码前需要执行完整测试", "改成提交代码前需要执行完整测试", correction = true)
        suspend fun apply(action: MemoryExtractionAction, presented: MemoryEntry?) = db.withTransaction {
            MemoryDecisionWriter.applyDecisionInTx(
                db, dao, repository, MemoryExtractionDecision(action, entry.id, item),
                MemoryAutomationSettings(captureDecisions = true), listOf("global", scope.key), emptyMap(),
                "conversation:history/msg:2", now, item.evidence, presented, now,
            )
        }
        val pinned = requireNotNull(repository.pin(entry.id, true))
        for (action in listOf(MemoryExtractionAction.INVALIDATE, MemoryExtractionAction.UPDATE)) {
            assertNull(apply(action, null))
            assertNull(apply(action, entry))
            assertNull(apply(action, pinned.copy(content = "another revision")))
            assertEquals(pinned, dao.entries().single())
        }
        dao.incrementAccess(listOf(entry.id), now + 10)
        assertEquals("archived", apply(MemoryExtractionAction.INVALIDATE, pinned)?.status)
        assertEquals(1, dao.entry(entry.id)?.accessCount)
    }

    @Test fun invalidationIsLimitedToActiveEntriesOfTheResolvedOwner() = runBlocking {
        val source = "代码审查需要运行单元测试"
        val scope = AgentMemoryScope.conversation("one")
        val entry = confirmed(scope, "代码审查", source, scope.key)
        val presented = entry.copy(confidence = 0.7)
        db.memoryDao().update(presented)
        val item = ExtractedMemory("memory", "project", "project", "fact", "代码审查", source, source)
        val decision = MemoryExtractionDecision(MemoryExtractionAction.INVALIDATE, entry.id, item)
        suspend fun apply(value: MemoryExtractionDecision) = db.withTransaction {
            MemoryDecisionWriter.applyDecisionInTx(
                db, db.memoryDao(), repository, value, MemoryAutomationSettings(), listOf("global", "project:a", scope.key),
                emptyMap(), scope.key, now, source, presented, now,
            )
        }
        assertNull(apply(decision.copy(targetId = null)))
        assertNull(apply(decision.copy(action = MemoryExtractionAction.NOOP)))
        assertNull(apply(decision))
        assertEquals("active", db.memoryDao().entries().single().status)
        val local = decision.copy(item = item.copy(scope = "current", layer = "long_term"))
        assertEquals("archived", apply(local)?.status)
        assertNull(apply(local))
    }

    @Test fun staleOrCrossScopeCorrectionsCannotReplaceAnotherEntryWithTheSameTopic() = runBlocking {
        val local = AgentMemoryScope.conversation("work")
        val task = AgentMemoryScope.task("travel")
        val current = confirmed(local, "行程检查", "每次出行前核对出发时间", local.key)
        val source = confirmed(task, "行程检查", "出行之前核对车票信息", task.key)
        val item = ExtractedMemory("memory", "current", "long_term", "fact", "行程检查",
            "出发前先核对天气预报", "改成出发前先核对天气预报", correction = true)
        val decision = MemoryExtractionDecision(MemoryExtractionAction.UPDATE, source.id, item)
        val scopes = listOf("global", task.key, local.key)
        suspend fun apply(id: String) = db.withTransaction {
            MemoryDecisionWriter.applyDecisionInTx(
                db, db.memoryDao(), repository, decision.copy(targetId = id), MemoryAutomationSettings(), scopes,
                emptyMap(), "conversation:work/msg:2", now, item.evidence, source, now,
            )
        }
        assertNull(apply("missing"))
        assertEquals(2, db.memoryDao().entries().size)
        apply(source.id)
        assertEquals(source, db.memoryDao().entry(source.id))
        assertEquals(current, db.memoryDao().entry(current.id))
        val unknown = decision.copy(item = item.copy(scope = "project:unknown", layer = "project"))
        assertNull(MemoryExtractionRouting.resolveDecisionTarget(unknown, scopes + "project:other"))
        assertEquals("project:unknown", MemoryExtractionRouting.resolveDecisionTarget(
            unknown, scopes + listOf("project:other", "project:unknown"),
        )?.scope?.key)
    }

    @Test fun readableTaskIsNotAnUpdateTargetForAnUnrelatedChatEntry() = runBlocking {
        val task = AgentMemoryScope.task("flight")
        val previous = confirmed(task, "行程检查", "每次出行前核对出发时间", task.key)
        val item = ExtractedMemory("memory", "current", "long_term", "fact", "行程检查",
            "出发前先核对天气预报", "改成出发前先核对天气预报", correction = true)
        val decision = MemoryExtractionDecision(MemoryExtractionAction.UPDATE, previous.id, item)
        val saved = db.withTransaction {
            MemoryDecisionWriter.applyDecisionInTx(
                db, db.memoryDao(), repository, decision, MemoryAutomationSettings(), listOf("global", task.key, "conversation:chat"),
                emptyMap(), "conversation:chat/msg:1", now, item.evidence, previous, now,
            )
        }
        assertEquals("conversation:chat", saved?.scope)
        assertEquals(previous, db.memoryDao().entry(previous.id))
    }

    @Test fun projectMemoriesNeverSilentlyDropAndTargetedUpdateHonorsTargetIdAndExperience() = runBlocking {
        val scopeKeys = listOf("global", "conversation:chat-1")
        val projDecision = MemoryExtractionDecision(
            action = MemoryExtractionAction.ADD,
            item = ExtractedMemory(
                target = "memory", scope = "project", layer = "project", kind = "fact",
                topic = "Nexo 构建约定", content = "Nexo 项目发布前必须跑 checkNexoArchitecture",
                evidence = "发布前必须跑 checkNexoArchitecture",
            ),
            domain = "project",
        )
        val inferred = requireNotNull(
            MemoryExtractionRouting.resolveDecisionTarget(
                projDecision,
                scopeKeys,
                knownProjects = mapOf("proj-nexo" to "Nexo"),
            ),
        )
        assertEquals("project:proj-nexo", inferred.scope.key)
        assertEquals("project", inferred.layer)

        val fallback = requireNotNull(
            MemoryExtractionRouting.resolveDecisionTarget(projDecision, scopeKeys, knownProjects = emptyMap()),
        )
        assertEquals("conversation:chat-1", fallback.scope.key)
        assertEquals("project", fallback.layer)
        assertEquals("project", fallback.domain)

        val settings = MemoryAutomationSettings(capturePreferences = true, captureDecisions = true, captureProcedures = true)
        val initial = requireNotNull(
            db.withTransaction {
                MemoryDecisionWriter.applyDecisionInTx(
                    db = db, dao = db.memoryDao(), repo = repository, decision = projDecision, settings = settings,
                    scopeKeys = scopeKeys, knownProjects = emptyMap(), jobSource = "conversation:chat-1/msg:1",
                    jobCreatedAt = now, contextText = projDecision.item.evidence, presentedTarget = null, now = now,
                )
            },
        )
        assertEquals("active", initial.status)
        assertEquals("project", initial.layer)

        now += 1_000L
        val updateDecision = MemoryExtractionDecision(
            action = MemoryExtractionAction.UPDATE,
            targetId = initial.id,
            item = ExtractedMemory(
                target = "memory", scope = "project", layer = "project", kind = "fact",
                topic = "Nexo 构建约定", content = "Nexo 项目发布前必须跑 checkNexoArchitecture 和单元测试",
                evidence = "改成发布前必须跑 checkNexoArchitecture 和单元测试", correction = true,
            ),
            domain = "project",
        )
        val updated = requireNotNull(
            db.withTransaction {
                MemoryDecisionWriter.applyDecisionInTx(
                    db = db, dao = db.memoryDao(), repo = repository, decision = updateDecision, settings = settings,
                    scopeKeys = scopeKeys, knownProjects = emptyMap(), jobSource = "conversation:chat-1/msg:2",
                    jobCreatedAt = now, contextText = updateDecision.item.evidence, presentedTarget = initial, now = now,
                )
            },
        )
        assertEquals("active", updated.status)
        assertEquals(initial.id, updated.supersedes)
        assertEquals("superseded", db.memoryDao().entry(initial.id)?.status)

        now += 1_000L
        val expDecision = MemoryExtractionDecision(
            action = MemoryExtractionAction.ADD,
            item = ExtractedMemory(
                target = "memory", scope = "global", layer = "experience", kind = "procedure",
                topic = "Gradle 内存溢出排查", content = "遇到 Gradle OOM 时先执行增大 org.gradle.jvmargs 并重试构建",
                evidence = "遇到 Gradle OOM 时先执行增大 jvmargs",
            ),
            domain = "experience",
        )
        val savedExp = requireNotNull(
            db.withTransaction {
                MemoryDecisionWriter.applyDecisionInTx(
                    db = db, dao = db.memoryDao(), repo = repository, decision = expDecision, settings = settings,
                    scopeKeys = scopeKeys, knownProjects = emptyMap(), jobSource = "conversation:chat-1/msg:3",
                    jobCreatedAt = now, contextText = expDecision.item.evidence, presentedTarget = null, now = now,
                )
            },
        )
        assertEquals("active", savedExp.status)
        assertEquals("experience", savedExp.layer)

        db.memoryDao().incrementAccessNow(listOf(savedExp.id), now + 500L)
        val refreshed = requireNotNull(db.memoryDao().entry(savedExp.id))
        assertEquals(1, refreshed.accessCount)
        assertEquals(now + 500L, refreshed.lastAccessedAt)
    }

    @Test fun automaticCaptureCoalescesConsecutiveTurnsInSameConversation() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        LearningDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.setMemoryEnabled(true)
        io.github.mangi.nexo.data.repository.AgentMemoryRepository.resetForTests(context)
        context.getSharedPreferences("nexo_memory_automation", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        try {
            val access = SubjectMemory.access(conversationId = "coalesce-chat")
            MemoryAutomationCapture.capture(context, "run-1", "${access.owner.key}/message:1", "我平时开发主要用 Kotlin 和 Compose", access.readable)
            MemoryAutomationCapture.capture(context, "run-2", "${access.owner.key}/message:2", "主力手机是一加 13，系统是 ColorOS", access.readable)
            val jobs = LearningDatabase.get(context).memoryDao().jobs()
            assertEquals("Consecutive turns should coalesce into 1 queued job", 1, jobs.size)
            assertTrue(jobs.single().text.contains("Kotlin"))
            assertTrue(jobs.single().text.contains("一加 13"))
        } finally {
            LearningDatabase.closeForTests()
        }
    }

    private suspend fun confirmed(
        scope: AgentMemoryScope,
        topic: String,
        content: String,
        source: String,
    ): MemoryEntry {
        val proposed = requireNotNull(repository.propose(scope, "long_term", topic, content, content, source))
        assertNull(repository.decide(proposed.id, proposed.updatedAt, "confirm"))
        return requireNotNull(db.memoryDao().entry(proposed.id))
    }

    @Test fun personalSummaryIsPersistedGloballyFromMultilineIntroduction() = runBlocking {
        val text = "我叫小明\n平时主要写 Android Kotlin，喜欢简洁回答"
        val turn = requireNotNull(MemoryJobQueue.prepare(text, null))
        val keys = listOf("global", "conversation:personal")
        val job = MemoryJobQueue.enqueue(null, "personal", MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + "personal",
            keys.joinToString(","), turn, now)
        val working = MemoryJobQueue.start(job, now + 1)
        db.memoryDao().insertJob(working)
        val raw = """{"decisions":[{"action":"ADD","scope":"current","topic":"个人背景",
            "content":"用户叫小明，主要写 Kotlin，偏好简洁回答","evidence":"我叫小明，平时主要写 Android Kotlin 喜欢简洁回答"}]}"""
        val decisions = MemoryExtractionPrompts.parseGrounded(raw, text, emptyList())
        db.withTransaction {
            MemoryDecisionWriter.commitExtractionInTx(db, db.memoryDao(), repository, job, working, decisions,
                MemoryAutomationSettings(captureDecisions = true), keys, emptyMap(), emptyList())
        }
        val entry = repository.active(listOf(AgentMemoryScope.GLOBAL)).single()
        assertEquals("global", entry.scope)
        assertEquals("用户叫小明，主要写 Kotlin，偏好简洁回答", entry.content)
    }

    @Test fun extractionCommitsOnlyGroundedUserStatements() = runBlocking {
        val dao = db.memoryDao()
        val first = "我平时开发主要用 Kotlin 和 Compose"
        val second = "我习惯使用中文讨论项目方案"
        val trustedSource = MemoryJobQueue.TRUSTED_USER_SOURCE_PREFIX + "conversation:grounding"
        val item = ExtractedMemory(
            target = "memory", scope = "global", layer = "long_term", kind = "fact",
            topic = "项目讨论语言", content = second, evidence = second,
        )
        val decision = MemoryExtractionDecision(MemoryExtractionAction.ADD, item = item)

        suspend fun commit(id: String, source: String, text: String, candidate: MemoryExtractionDecision): List<MemoryEntry> {
            val job = MemoryJob(id, source, "global", text, now)
            val working = MemoryJobQueue.start(job, now + 1)
            dao.insertJob(working)
            return requireNotNull(db.withTransaction {
                MemoryDecisionWriter.commitExtractionInTx(
                    db, dao, repository, job, working, listOf(candidate),
                    MemoryAutomationSettings(captureDecisions = true), listOf("global"), emptyMap(), emptyList(),
                )
            }).also {
                assertEquals("done", dao.job(id)?.status)
                assertEquals("", dao.job(id)?.text)
            }
        }

        val merged = "$first\n---\n【后续用户原话】\n$second"
        val saved = commit("grounded", trustedSource, merged, decision)
        assertEquals(1, saved.size)
        assertEquals(second, saved.single().content)

        val forged = decision.copy(item = item.copy(content = first))
        assertTrue(commit("cross-turn", trustedSource, merged, forged).isEmpty())
        assertTrue(commit("untrusted", "conversation:grounding", second, decision).isEmpty())
        assertTrue(commit("quoted", trustedSource, "助手说：$second", decision).isEmpty())
        assertEquals(listOf(saved.single().id), repository.active(listOf(AgentMemoryScope.GLOBAL)).map { it.id })
    }

    @Test fun extractionMustNotFinishAReplacedRunningJob() = runBlocking {
        val dao = db.memoryDao()
        val job = MemoryJob("id", "source", "global", "original", now)
        val working = MemoryJobQueue.start(job, now + 1)
        val replacement = working.copy(text = "restored", updatedAt = now + 2)
        dao.insertJob(replacement)
        suspend fun commit() = db.withTransaction {
            MemoryDecisionWriter.commitExtractionInTx(
                db, dao, repository, job, working, emptyList(), MemoryAutomationSettings(),
                listOf("global"), emptyMap(), emptyList(),
            )
        }
        assertNull(commit())
        assertEquals(replacement, dao.job(job.id))
        dao.updateJob(working)
        assertEquals(emptyList<MemoryEntry>(), commit())
        val completed = checkNotNull(dao.job(job.id))
        assertEquals("done", completed.status)
        assertEquals("", completed.text)
        assertNull(commit())
        assertEquals(completed, dao.job(job.id))
    }
}
