package io.github.mangi.nexo.data.repository

import android.content.ContentValues
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.mangi.nexo.data.model.GoalUsage
import io.github.mangi.nexo.storage.NexoRunLedgerSchema
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.kernel.api.*
import java.security.MessageDigest

data class UnresolvedUserInput(
    val runId: String,
    val itemId: String,
    val payloadRef: String,
    val createdAt: Long,
    val rowId: Long = 0,
)

/** Event rows contain no user payloads; private checkpoint content has separate bounded rows. */
abstract class ExecutionLedger(
    classify: (String) -> EffectClass,
    private val approvalItemId: (RunId, String) -> String,
) : ExecutionStore, ModelBudgetStore {
    protected abstract val writableDatabase: SupportSQLiteDatabase
    protected abstract val readableDatabase: SupportSQLiteDatabase
    private val checks = ExecutionFactChecks(classify)
    private val modelBudgetLedger = NexoModelBudgetLedger(::findIn) { db, run, fact -> appendIn(db, run, fact, terminalReceipt = true) }

    override fun create(request: RunRequest, now: Long): ExecutionRunSnapshot {
        require(now >= 0)
        val db = writableDatabase
        return transaction(db) {
            findIn(db, request.runId)?.let { existing ->
                require(existing.admittedRequest == request) { "RUN_ID_CONFLICT" }
                return@transaction existing
            }
            val admitted = encodeRunRequest(request)
            NexoRunLedgerSchema.insertOrThrow(db, "execution_runs", ContentValues().apply {
                put("run_id", request.runId.value); put("request_json", admitted)
                put("admitted_request_json", admitted)
                put("state", RunState.CREATED.name); put("last_sequence", -1L)
                put("created_at", now); put("updated_at", now)
            })
            NexoExecutionRunLinks.insert(db, request)
            appendIn(db, request.runId, ExecutionFact("run:created", RunEventType.RUN_CREATED, now, state = RunState.CREATED))
            checkNotNull(findIn(db, request.runId))
        }
    }

    override fun append(runId: RunId, fact: ExecutionFact): ExecutionCommit = transaction(writableDatabase) { db ->
        require(fact.type !in setOf(
            RunEventType.MODEL_BUDGET_RESERVED, RunEventType.MODEL_BUDGET_SETTLED,
            RunEventType.BUDGET_INCREASED, RunEventType.TOOL_EFFECT_REVIEW_RESOLVED,
        )) { "EXECUTION_OWNER_REQUIRED" }
        // A resume link can only be minted by the active suspension's one-shot transaction.
        require(fact.type != RunEventType.RUN_RESUMED || !fact.key.startsWith("approval:resume:")) {
            "APPROVAL_DECISION_REQUIRED"
        }
        if (fact.type != RunEventType.APPROVAL_SUSPENDED) return@transaction appendIn(db, runId, fact)
        val previous = checkNotNull(findIn(db, runId)).lastSequence
        val committed = appendIn(db, runId, fact)
        // Redelivery of a past suspension must never reopen a newer dispatch. A fresh wait
        // becomes visible on every still-running predecessor at the same commit boundary.
        if (committed.event.sequence > previous) {
            for (owner in ApprovalRunLinks(db).runningOwners(runId.value)) {
                appendIn(db, owner, fact.copy(itemId = ItemId(approvalItemId(owner, fact.key))))
            }
        }
        committed
    }

    /** A redelivered command must not start a second continuation or settle a later suspension. */
    fun appendApprovalDecision(runId: RunId, approvalId: String, fact: ExecutionFact): ExecutionCommit? =
        transaction(writableDatabase) { db ->
            when (fact.type) {
                RunEventType.RUN_RESUMED -> require(
                    fact.key == "approval:resume:$approvalId" && fact.state == RunState.RUNNING && fact.success == true,
                )
                RunEventType.RUN_FAILED -> require(
                    fact.key == "approval:reject:$approvalId" && fact.state == RunState.FAILED && fact.success == false,
                )
                else -> error("INVALID_APPROVAL_DECISION")
            }
            val group = ApprovalRunLinks(db)
            val waiting = group.suspension(runId) ?: return@transaction null
            if (waiting.id != approvalId || waiting.tool != fact.toolName) return@transaction null
            val owners = group.waitingOwners(waiting)
            if (runId !in owners) return@transaction null
            owners.associateWith { appendIn(db, it, fact) }.getValue(runId)
        }

    /** Cancel and claim serialize on the same database writer. A transferred run is not cancelled here. */
    fun cancelApprovalWait(runId: RunId, now: Long): ApprovalCancellation =
        transaction(writableDatabase) { db ->
            val group = ApprovalRunLinks(db)
            val wait = group.suspension(runId)
            if (wait == null) return@transaction group.cancellationState(runId)
            val owners = group.waitingOwners(wait)
            check(runId in owners) { "MISSING_APPROVAL_OWNER" }
            val fact = ExecutionFact(
                key = "approval:cancel:" + wait.id, type = RunEventType.RUN_CANCELLED,
                createdAt = now, state = RunState.CANCELLED, success = false,
            )
            owners.forEach { appendIn(db, it, fact) }
            group.cancelTicket(wait.id, now)
            ApprovalCancellation.Cancelled(owners)
        }

    /** Only the latest continuation can finish its still-running predecessors. */
    fun finishApprovalChain(origin: RunId, continuation: String, terminal: ExecutionFact): ExecutionCommit? =
        transaction(writableDatabase) { db ->
            require(terminal.type in setOf(RunEventType.RUN_SUCCEEDED, RunEventType.RUN_FAILED, RunEventType.RUN_CANCELLED))
            val links = ApprovalRunLinks(db)
            if (links.suspension(RunId(continuation)) != null) return@transaction null
            val owners = links.runningOwners(continuation)
            if (origin !in owners) return@transaction null
            owners.associateWith { appendIn(db, it, terminal) }.getValue(origin)
        }

    fun hasTerminalResult(runId: RunId, reference: String): Boolean = NexoRunLedgerSchema.rawQuery(
        readableDatabase,
        "SELECT 1 FROM execution_events WHERE run_id=? AND fact_key='run:terminal' AND payload_ref=?",
        arrayOf(runId.value, reference),
    ).use { it.moveToFirst() }

    override fun increaseBudget(
        runId: RunId, expected: RunBudget, fact: ExecutionFact, approvalRunId: RunId,
        approvalCapability: String,
    ): ExecutionCommit = transaction(writableDatabase) { db ->
        require(fact.type == RunEventType.BUDGET_INCREASED && fact.budgetLimit != null)
        val current = findIn(db, runId) ?: error("RUN_NOT_FOUND")
        check(current.request.budget == expected) { "BUDGET_CHANGED_SINCE_APPROVAL" }
        expected.withIncreasedGoalBudget(expected, checkNotNull(fact.budgetLimit))
        check(current.request.goalId == fact.goalId) { "GOAL_SCOPE_MISMATCH" }
        fun family(id: RunId): RunId {
            var member = findIn(db, id) ?: error("RUN_NOT_FOUND")
            val seen = mutableSetOf<RunId>()
            while (member.request.parentRunId != null) {
                check(seen.add(member.request.runId)) { "RUN_PARENT_CYCLE" }
                member = findIn(db, member.request.parentRunId!!) ?: error("PARENT_RUN_NOT_FOUND")
            }
            return member.request.runId
        }
        check(family(runId) == family(approvalRunId)) { "BUDGET_APPROVAL_FAMILY_MISMATCH" }
        val approved = NexoRunLedgerSchema.rawQuery(
            db, "SELECT COUNT(*) FROM execution_events WHERE run_id=? AND type=? AND tool_name=? AND success=1",
            arrayOf(approvalRunId.value, RunEventType.APPROVAL_RESOLVED.name, approvalCapability),
        ).use { it.moveToFirst(); it.getLong(0) }
        check(approved == 1L && (approvalCapability.startsWith("workflow.goal.budget:") ||
            approvalCapability.startsWith("run_budget:extend:"))) { "LOCAL_BUDGET_APPROVAL_REQUIRED" }
        appendIn(db, runId, fact)
    }

    private fun appendIn(db: SupportSQLiteDatabase, runId: RunId, fact: ExecutionFact, terminalReceipt: Boolean = false): ExecutionCommit {
        val run = findIn(db, runId) ?: error("RUN_NOT_FOUND")
        NexoRunLedgerSchema.queryTable(db, "execution_events", null, "run_id=? AND fact_key=?", arrayOf(runId.value, fact.key)).use { row ->
            if (row.moveToFirst()) {
                // Observation time may differ on redelivery; the first committed timestamp wins.
                require(readFact(row).copy(createdAt = fact.createdAt) == fact) { "EVENT_KEY_CONFLICT" }
                return readCommit(row, run.request)
            }
        }
        val reviewAddendum = fact.type == RunEventType.TOOL_EFFECT_REVIEW_RESOLVED && (fact.state == null || fact.state == run.state)
        val recoveredWrite = terminalReceipt && run.state != RunState.SUCCEEDED && fact.state == run.state &&
            fact.type == RunEventType.TOOL_ITEM_COMPLETED && fact.success == null &&
            fact.errorCode == "EFFECT_REVIEW_REQUIRED" && checks.toolNeedsEffectReview(fact.toolName)
        check(run.state !in terminalStates || terminalReceipt && fact.type == RunEventType.MODEL_BUDGET_SETTLED ||
            reviewAddendum || recoveredWrite) { "RUN_ALREADY_TERMINAL" }
        checks.validateToolFact(db, runId, fact)
        checks.validateEffectReviewFact(db, runId, fact)
        checks.validateApprovalFact(db, runId, fact)
        checks.validateWorkflowFact(db, runId, fact)
        checks.validateInputFact(db, runId, fact)
        checks.validateEventWaitFact(db, runId, fact)
        if (fact.state == RunState.SUCCEEDED) {
            check(checks.unsettledToolCount(db, runId) == 0L) { "UNRESOLVED_TOOL_EFFECT" }
            check(checks.pendingApprovalCount(db, runId) == 0L) { "UNRESOLVED_APPROVAL" }
            check(checks.pendingInputCount(db, runId) == 0L) { "UNRESOLVED_USER_INPUT" }
            check(checks.pendingEventWaitCount(db, runId) == 0L) { "UNRESOLVED_EVENT_WAIT" }
            check(checks.unsettledWorkflowCount(db, runId) == 0L) { "UNRESOLVED_WORKFLOW_EFFECT" }
            check(!checks.hasUnsettledModelRequest(db, runId)) { "UNRESOLVED_MODEL_REQUEST" }
        }
        val nextState = fact.state ?: run.state
        val requiredState = when (fact.type) {
            RunEventType.RUN_CREATED -> RunState.CREATED
            RunEventType.RUN_ADMITTED -> RunState.ADMITTED
            RunEventType.RUN_STARTED -> RunState.RUNNING
            RunEventType.APPROVAL_SUSPENDED -> RunState.WAITING_FOR_APPROVAL
            RunEventType.RUN_SUCCEEDED -> RunState.SUCCEEDED
            RunEventType.RUN_FAILED -> RunState.FAILED
            RunEventType.RUN_CANCELLED -> RunState.CANCELLED
            RunEventType.RUN_INTERRUPTED -> RunState.INTERRUPTED
            else -> null
        }
        require(requiredState == null || fact.state == requiredState) { "EVENT_STATE_MISMATCH" }
        require(validTransition(run.state, nextState)) { "INVALID_RUN_TRANSITION:${run.state}:$nextState" }
        // Keep the terminal event last. A missing write receipt is never evidence of success or failure.
        val interrupted = fact.type == RunEventType.RUN_FAILED || fact.type == RunEventType.RUN_CANCELLED ||
            fact.type == RunEventType.RUN_INTERRUPTED
        val previous = if (interrupted && recovery(db).markUnconfirmedWrites(runId, fact.createdAt) > 0) {
            checkNotNull(findIn(db, runId)).lastSequence
        } else run.lastSequence
        val sequence = Math.addExact(previous, 1L)
        val eventId = hash("${runId.value}\u0000${fact.key}")
        NexoRunLedgerSchema.insertOrThrow(db, "execution_events", ContentValues().apply {
            put("run_id", runId.value); put("sequence", sequence); put("event_id", eventId)
            put("fact_key", fact.key); put("type", fact.type.name); put("created_at", fact.createdAt)
            put("turn_id", fact.turnId?.value); put("item_id", fact.itemId?.value)
            put("state", fact.state?.name); put("tool_name", fact.toolName)
            if (fact.success == null) putNull("success") else put("success", if (fact.success == true) 1 else 0)
            put("error_code", fact.errorCode)
            put("payload_ref", fact.payloadRef)
            put("budget_json", fact.budgetLimit?.let(::encodeBudget)?.toString())
            put("goal_id", fact.goalId?.value)
        })
        NexoExecutionProjection.apply(db, runId, fact)
        check(NexoRunLedgerSchema.update(db, "execution_runs", ContentValues().apply {
            put("state", nextState.name); put("last_sequence", sequence)
            put("updated_at", maxOf(run.updatedAt, fact.createdAt))
            fact.budgetLimit?.let { limit ->
                put("request_json", encodeRunRequest(run.request.copy(
                    budget = if (fact.type == RunEventType.BUDGET_INCREASED) limit else run.request.budget.intersect(limit),
                    goalId = run.request.goalId ?: fact.goalId,
                )))
            }
        }, "run_id=?", arrayOf(runId.value)) == 1) { "RUN_PROJECTION_NOT_UPDATED" }
        return ExecutionCommit(eventId, executionEvent(run.request, sequence, fact), fact)
    }

    /** Counts started tools whose outcome is still unknown and whose effect was not reviewed yet. */
    fun pendingEffectReviewCount(runId: RunId, exceptItemId: String? = null): Int =
        checks.pendingEffectReviewCount(readableDatabase, runId, exceptItemId)

    private fun recovery(db: SupportSQLiteDatabase) = ExecutionRecovery(
        db, checks, { findIn(db, it) }, { run, fact -> appendIn(db, run, fact, terminalReceipt = true) },
    )

    open fun reconcileAbandonedRuns(now: Long, liveRoots: Set<RunId>) =
        transaction(writableDatabase) { db -> recovery(db).reconcileAbandonedRuns(now, liveRoots) }

    fun reconcileAbandonedToolEffects(now: Long, protectedIds: Set<String> = emptySet()): Int =
        transaction(writableDatabase) { db -> recovery(db).reconcileAbandonedToolEffects(now, protectedIds) }

    fun reconcileAbandonedApprovals(now: Long, protectedIds: Set<String> = emptySet()): Int =
        transaction(writableDatabase) { db -> recovery(db).reconcileAbandonedApprovals(now, protectedIds) }

    fun reconcileAbandonedEventWaits(now: Long, protectedIds: Set<String> = emptySet()): Int =
        transaction(writableDatabase) { db -> recovery(db).reconcileAbandonedEventWaits(now, protectedIds) }

    fun resolveEffectReview(itemId: ItemId, decision: EffectReviewDecision, now: Long): ExecutionCommit {
        require(now >= 0)
        val db = writableDatabase
        return transaction(db) {
            val runId = NexoRunLedgerSchema.rawQuery(
                db, "SELECT DISTINCT run_id FROM execution_events WHERE item_id=? LIMIT 2", arrayOf(itemId.value),
            ).use { rows ->
                if (!rows.moveToFirst()) error("EFFECT_REVIEW_NOT_FOUND")
                val id = RunId(rows.getString(0))
                check(!rows.moveToNext()) { "EXECUTION_ITEM_AMBIGUOUS" }
                id
            }
            val run = findIn(db, runId) ?: error("RUN_NOT_FOUND")
            val events = NexoRunLedgerSchema.queryTable(
                db, "execution_events", null, "run_id=? AND item_id=?", arrayOf(runId.value, itemId.value),
                orderBy = "sequence ASC", limit = "4",
            ).use { rows ->
                buildList { while (rows.moveToNext()) add(readCommit(rows, run.request)) }
            }
            check(events.size in 2..3 && events.first().fact.type == RunEventType.TOOL_ITEM_STARTED &&
                events[1].fact.type == RunEventType.TOOL_ITEM_COMPLETED && events[1].fact.success == null &&
                events.last().event.sequence <= run.lastSequence) { "EFFECT_REVIEW_NOT_REQUIRED" }
            val start = events.first()
            val toolName = checkNotNull(start.fact.toolName) { "EFFECT_REVIEW_TOOL_REQUIRED" }
            check(start.fact.turnId != null && events.all {
                it.fact.turnId == start.fact.turnId && it.fact.toolName == toolName
            }) { "EFFECT_REVIEW_IDENTITY_MISMATCH" }
            require(checks.toolNeedsEffectReview(toolName)) { "EFFECT_REVIEW_NOT_REQUIRED" }
            if (events.size == 3) {
                val existing = events.last()
                check(existing.fact.type == RunEventType.TOOL_EFFECT_REVIEW_RESOLVED && existing.fact.success == true) {
                    "EFFECT_REVIEW_NOT_PENDING"
                }
                require(existing.fact.payloadRef == decision.reference) { "EFFECT_REVIEW_ALREADY_RESOLVED" }
                return@transaction existing
            }
            val others = checks.pendingEffectReviewRows(db, runId.value, exceptItemId = itemId.value).size
            val target = when {
                run.state in terminalStates -> run.state
                checks.pendingApprovalCount(db, runId) > 0L -> RunState.WAITING_AUTH
                checks.pendingInputCount(db, runId) > 0L -> RunState.WAITING_USER
                checks.pendingEventWaitCount(db, runId) > 0L -> RunState.WAITING_EVENT
                others > 0 -> run.state
                decision == EffectReviewDecision.CANCELLED -> RunState.CANCELLED
                else -> RunState.INTERRUPTED
            }
            appendIn(db, runId, ExecutionFact(
                key = "effect-review:${itemId.value}:${decision.name.lowercase()}",
                type = RunEventType.TOOL_EFFECT_REVIEW_RESOLVED,
                createdAt = now, turnId = start.fact.turnId, itemId = itemId, state = target,
                toolName = toolName, success = true, payloadRef = decision.reference,
            ))
        }
    }

    fun requireGoalEditSettled(
        sessionId: SessionId,
        drainedRunIds: Collection<RunId>,
        excludingRoot: RunId? = null,
        requiredToolReceipts: Set<String> = emptySet(),
    ) {
        val db = readableDatabase
        transaction(db) {
            val missingReceipts = requiredToolReceipts.toMutableSet()
            val unverifiedDrained = drainedRunIds.toMutableSet()
            // IDs are unique per run. Verify requested receipts in batches across all runs,
            // including excluded roots and runs belonging to another session.
            for (ids in requiredToolReceipts.chunked(500)) {
                val args = ids.joinToString(",") { "?" }
                NexoRunLedgerSchema.rawQuery(
                    db,
                    "SELECT item_id FROM execution_items WHERE item_id IN ($args) GROUP BY item_id HAVING COUNT(*) > 1 LIMIT 1",
                    ids.toTypedArray(),
                ).use { check(!it.moveToFirst()) { GOAL_EDIT_EFFECT_REVIEW_REQUIRED } }
            }
            var foundExcludedRoot = excludingRoot == null
            NexoRunLedgerSchema.rawQuery(db, NexoExecutionRunLinks.FAMILY_QUERY, arrayOf(sessionId.value)).use { rows ->
                while (rows.moveToNext()) {
                    val id = RunId(rows.getString(0))
                    val state = RunState.valueOf(rows.getString(1))
                    if (id == excludingRoot) {
                        check(rows.getInt(2) == 1 && state !in terminalStates) { GOAL_EDIT_EFFECT_REVIEW_REQUIRED }
                        foundExcludedRoot = true
                    } else {
                        check(
                            state in terminalStates && checks.pendingEffectReviewCount(db, id) == 0 &&
                                checks.unsettledWorkflowCount(db, id) == 0L && !checks.hasUnsettledModelRequest(db, id),
                        ) { GOAL_EDIT_EFFECT_REVIEW_REQUIRED }
                        unverifiedDrained.remove(id)
                        if (missingReceipts.isNotEmpty()) {
                            NexoRunLedgerSchema.rawQuery(db, NexoExecutionRunLinks.SUCCESSFUL_TOOL_RECEIPTS, arrayOf(id.value)).use { receipts ->
                                while (missingReceipts.isNotEmpty() && receipts.moveToNext()) {
                                    missingReceipts.remove(receipts.getString(0))
                                }
                            }
                        }
                    }
                }
            }
            check(foundExcludedRoot && unverifiedDrained.isEmpty() && missingReceipts.isEmpty()) { GOAL_EDIT_EFFECT_REVIEW_REQUIRED }
        }
    }

    fun closeSettledWorkflowOrphan(session: SessionId, previous: RunId, current: RunId, now: Long) {
        require(previous != current)
        val db = writableDatabase
        transaction(db) {
            val active = findIn(db, current)?.takeIf {
                it.request.sessionId == session && it.request.parentRunId == null &&
                    it.state in setOf(RunState.ADMITTED, RunState.RUNNING)
            } ?: return@transaction
            val old = findIn(db, previous)?.takeIf {
                it.request.sessionId == session && it.request.parentRunId == null &&
                    it.request.mode == active.request.mode && it.request.mode in setOf(RunMode.PLAN, RunMode.GOAL) &&
                    it.request.source in setOf(RunSource.CHAT, RunSource.GOAL) && it.state !in terminalStates
            } ?: return@transaction
            val openChild = NexoRunLedgerSchema.rawQuery(
                db,
                """WITH RECURSIVE descendants(run_id) AS (
                    SELECT run_id FROM execution_run_links WHERE parent_run_id=?
                    UNION ALL SELECT l.run_id FROM descendants d JOIN execution_run_links l ON l.parent_run_id=d.run_id
                ) SELECT 1 FROM descendants d CROSS JOIN execution_runs r ON r.run_id=d.run_id
                    WHERE r.state NOT IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED') LIMIT 1""".trimIndent(),
                arrayOf(previous.value),
            ).use { it.moveToFirst() }
            if (openChild || checks.pendingEffectReviewCount(db, previous) != 0 || checks.unsettledWorkflowCount(db, previous) != 0L ||
                checks.hasUnsettledModelRequest(db, previous) || checks.pendingApprovalCount(db, previous) != 0L ||
                checks.pendingInputCount(db, previous) != 0L || checks.pendingEventWaitCount(db, previous) != 0L
            ) return@transaction
            appendIn(db, old.request.runId, ExecutionFact(
                "run:checkpoint-interrupted", RunEventType.RUN_INTERRUPTED, now,
                state = RunState.INTERRUPTED, errorCode = "WORKFLOW_PROCESS_RESTARTED",
            ))
        }
    }

    override fun find(runId: RunId): ExecutionRunSnapshot? = findIn(readableDatabase, runId)

    fun goalUsage(session: SessionId, goal: GoalId, currency: String): GoalUsage {
        val db = readableDatabase
        return transaction(db) {
            var rounds = 0L
            var tools = 0L
            var time = 0L
            var cost = 0L
            var unknown = false
            NexoRunLedgerSchema.rawQuery(db, """
                SELECT r.* FROM execution_runs r JOIN execution_run_links l ON r.run_id=l.run_id
                WHERE l.session_id=? AND l.parent_run_id IS NULL
            """.trimIndent(), arrayOf(session.value)).use { rows ->
                while (rows.moveToNext()) {
                    val run = readRun(rows)
                    if (run.request.goalId != goal) continue
                    val id = run.request.runId
                    val usage = modelBudgetLedger.totals(db, id)
                    rounds += usage.requests
                    cost = Math.addExact(cost, usage.knownCostMicros)
                    unknown = unknown || usage.openRequests != 0L || usage.unknownCharges != 0L || usage.currency != currency
                    time = Math.addExact(time, (run.updatedAt - run.createdAt).coerceAtLeast(0L))
                    NexoRunLedgerSchema.rawQuery(db, """
                        WITH RECURSIVE family(run_id) AS (
                          SELECT ? UNION SELECT l.run_id FROM execution_run_links l JOIN family ON l.parent_run_id=family.run_id
                        ) SELECT COUNT(*) FROM execution_events JOIN family USING(run_id) WHERE type='TOOL_ITEM_STARTED'
                    """.trimIndent(), arrayOf(id.value)).use { count ->
                        if (count.moveToFirst()) tools += count.getLong(0)
                    }
                }
            }
            GoalUsage(rounds, tools, time, cost, unknown)
        }
    }

    private fun findIn(db: SupportSQLiteDatabase, id: RunId): ExecutionRunSnapshot? =
        NexoRunLedgerSchema.queryTable(db, "execution_runs", null, "run_id=?", arrayOf(id.value))
            .use { if (it.moveToFirst()) readRun(it) else null }

    override fun timeline(runId: RunId, afterSequence: Long, limit: Int): List<ExecutionCommit> {
        val db = readableDatabase
        val run = findIn(db, runId) ?: return emptyList()
        return NexoRunLedgerSchema.queryTable(
            db, "execution_events", null, "run_id=? AND sequence>?",
            arrayOf(runId.value, afterSequence.toString()), orderBy = "sequence ASC", limit = limit.coerceIn(1, 1000).toString(),
        ).use { rows ->
            buildList { while (rows.moveToNext()) add(readCommit(rows, run.request)) }
        }
    }

    override fun unfinished(): List<ExecutionRunSnapshot> = NexoRunLedgerSchema.queryTable(
        readableDatabase, "execution_runs", null,
        "state NOT IN ('SUCCEEDED','FAILED','CANCELLED','INTERRUPTED')", orderBy = "created_at ASC",
    ).use { rows ->
        buildList { while (rows.moveToNext()) add(readRun(rows)) }
    }

    fun unresolvedUserInputs(limit: Int = 32, before: UnresolvedUserInput? = null): List<UnresolvedUserInput> = NexoRunLedgerSchema.rawQuery(
        readableDatabase,
        """SELECT req.run_id, req.item_id, req.payload_ref, req.created_at, req.rowid
            FROM execution_events req
            WHERE req.type='USER_INPUT_REQUIRED'
              AND req.run_id IS NOT NULL AND req.run_id != ''
              AND req.item_id IS NOT NULL AND TRIM(req.item_id) != ''
              AND req.payload_ref IS NOT NULL AND TRIM(req.payload_ref) != ''
              AND (? IS NULL OR req.created_at < ? OR (req.created_at = ? AND req.rowid < ?))
              AND NOT EXISTS (
                SELECT 1 FROM execution_events resolved
                WHERE resolved.run_id=req.run_id AND resolved.item_id=req.item_id
                  AND resolved.type='USER_INPUT_RESOLVED')
            ORDER BY req.created_at DESC, req.rowid DESC
            LIMIT ?""".trimIndent(),
        arrayOf(before?.createdAt?.toString(), before?.createdAt?.toString(),
            before?.createdAt?.toString(), before?.rowId?.toString(), limit.coerceIn(1, 128).toString()),
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val runId = rows.getString(0); val itemId = rows.getString(1); val payloadRef = rows.getString(2)
                add(UnresolvedUserInput(runId.orEmpty(), itemId.orEmpty(), payloadRef.orEmpty(), rows.getLong(3), rows.getLong(4)))
            }
        }
    }

    override fun items(runId: RunId): List<ExecutionItem> = NexoRunLedgerSchema.queryTable(
        readableDatabase, "execution_items", null, "run_id=?", arrayOf(runId.value), orderBy = "started_at,item_id",
    ).use { rows ->
        buildList { while (rows.moveToNext()) add(NexoExecutionProjection.read(rows)) }
    }

    fun item(itemId: ItemId): ExecutionItem? = NexoRunLedgerSchema.queryTable(
        readableDatabase, "execution_items", null, "item_id=?", arrayOf(itemId.value), limit = "2",
    ).use { rows ->
        if (!rows.moveToFirst()) return@use null
        val item = NexoExecutionProjection.read(rows)
        check(!rows.moveToNext()) { "EXECUTION_ITEM_AMBIGUOUS" }
        item
    }

    fun itemEvents(runId: RunId, itemId: ItemId): List<ExecutionCommit> {
        val run = find(runId) ?: return emptyList()
        return NexoRunLedgerSchema.queryTable(
            readableDatabase, "execution_events", null, "run_id=? AND item_id=?",
            arrayOf(runId.value, itemId.value), orderBy = "sequence ASC", limit = "100",
        ).use { rows -> buildList { while (rows.moveToNext()) add(readCommit(rows, run.request)) } }
    }

    override fun saveCheckpoint(runId: RunId, throughSequence: Long, payload: String, now: Long): ExecutionCheckpoint {
        require(payload.length <= MAX_CHECKPOINT_CHARS && now >= 0) { "CHECKPOINT_TOO_LARGE_OR_INVALID" }
        val checksum = hash(payload)
        val db = writableDatabase
        return transaction(db) {
            val run = findIn(db, runId) ?: error("RUN_NOT_FOUND")
            require(throughSequence >= 0 && throughSequence <= run.lastSequence) { "CHECKPOINT_CURSOR_NOT_COMMITTED" }
            require(run.checkpointSequence?.let { throughSequence >= it } != false) { "CHECKPOINT_CURSOR_REGRESSION" }
            check(run.state !in terminalStates) { "RUN_ALREADY_TERMINAL" }
            // Do not rely on a particular SQLite connection's foreign_keys setting.
            db.delete("execution_checkpoint_chunks", "run_id=?", arrayOf(runId.value))
            db.delete("execution_checkpoints", "run_id=?", arrayOf(runId.value))
            NexoRunLedgerSchema.insertOrThrow(db, "execution_checkpoints", ContentValues().apply {
                put("run_id", runId.value); put("through_sequence", throughSequence); put("sha256", checksum)
                put("created_at", now); put("payload_chars", payload.length)
            })
            var offset = 0; var index = 0
            while (offset < payload.length) {
                var end = minOf(payload.length, offset + CHECKPOINT_CHUNK_CHARS)
                if (end < payload.length && Character.isHighSurrogate(payload[end - 1]) && Character.isLowSurrogate(payload[end])) end--
                val chunk = payload.substring(offset, end)
                NexoRunLedgerSchema.insertOrThrow(db, "execution_checkpoint_chunks", ContentValues().apply {
                    put("run_id", runId.value); put("chunk_index", index++); put("body", chunk)
                })
                offset = end
            }
            check(NexoRunLedgerSchema.update(db, "execution_runs", ContentValues().apply {
                put("checkpoint_sequence", throughSequence)
            }, "run_id=?", arrayOf(runId.value)) == 1) { "CHECKPOINT_CURSOR_NOT_UPDATED" }
            ExecutionCheckpoint(runId, throughSequence, checksum, now, payload)
        }
    }

    override fun checkpoint(runId: RunId): ExecutionCheckpoint? {
        val db = readableDatabase
        return transaction(db) {
            NexoRunLedgerSchema.queryTable(db, "execution_checkpoints", null, "run_id=?", arrayOf(runId.value)).use { row ->
                if (!row.moveToFirst()) return@transaction null
                val expectedChars = row.number("payload_chars")
                check(expectedChars in 0L..MAX_CHECKPOINT_CHARS.toLong()) { "CHECKPOINT_SIZE_CORRUPT" }
                val payload = StringBuilder(expectedChars.toInt())
                var next = 0
                NexoRunLedgerSchema.queryTable(
                    db, "execution_checkpoint_chunks", null, "run_id=?", arrayOf(runId.value), orderBy = "chunk_index ASC",
                ).use { chunks ->
                    while (chunks.moveToNext()) {
                        check(chunks.number("chunk_index") == next++.toLong()) { "CHECKPOINT_CHUNK_MISSING" }
                        val chunk = chunks.text("body").orEmpty()
                        check(payload.length.toLong() + chunk.length <= expectedChars) { "CHECKPOINT_SIZE_CORRUPT" }
                        payload.append(chunk)
                    }
                }
                val encoded = payload.toString()
                check(encoded.length.toLong() == expectedChars && hash(encoded) == row.text("sha256")) { "CHECKPOINT_HASH_MISMATCH" }
                ExecutionCheckpoint(runId, row.number("through_sequence"), row.text("sha256")!!, row.number("created_at"), encoded)
            }
        }
    }

    fun recent(limit: Int = 20): List<ExecutionRunSnapshot> = NexoRunLedgerSchema.queryTable(
        readableDatabase, "execution_runs", null, orderBy = "updated_at DESC", limit = limit.coerceIn(1, 200).toString(),
    ).use { rows ->
        buildList { while (rows.moveToNext()) add(readRun(rows)) }
    }

    /** Invoke off the main thread from the host's idle maintenance scheduler. */
    fun pruneExpiredCheckpoints(
        now: Long = System.currentTimeMillis(),
        maxDatabaseBytes: Long = 128L * 1024 * 1024,
    ): Int = CheckpointRetention(checks).prune(writableDatabase, now, maxDatabaseBytes)

    /** A busy database is left for the next idle maintenance pass. */
    fun checkpointWalIfIdle(): Boolean {
        val db = writableDatabase
        if (db.hasActiveLedgerWork()) return false
        return db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
            check(cursor.moveToFirst()) { "WAL_CHECKPOINT_NO_RESULT" }
            cursor.getInt(0) == 0
        }
    }

    /** Aggregate metadata only. Never read checkpoint bodies or expose the database path. */
    fun storageUsage(): Map<String, Long> {
        val db = readableDatabase
        val (allocated, free) = db.ledgerPageBytes()
        val wal = db.path?.let { java.io.File(it + "-wal").length() } ?: 0L
        return db.query(
            "SELECT COUNT(*),COALESCE(SUM(payload_chars),0) FROM execution_checkpoints",
        ).use { row ->
            check(row.moveToFirst()) { "MISSING_CHECKPOINT_STAT" }
            mapOf(
                "allocatedBytes" to allocated,
                "freeBytes" to free,
                "walBytes" to wal,
                "checkpoints" to row.getLong(0),
                "checkpointChars" to row.getLong(1),
            )
        }
    }

    /** Archived data is intentionally separate from checkpoint(), which is used for recovery. */
    fun checkpointSummary(runId: RunId): String? = NexoRunLedgerSchema.rawQuery(
        readableDatabase, "SELECT summary_json FROM execution_checkpoint_summaries WHERE run_id=?", arrayOf(runId.value),
    ).use { rows -> if (rows.moveToFirst()) rows.getString(0) else null }

    fun checkpointForBackup() {
        NexoRunLedgerSchema.rawQuery(writableDatabase, "PRAGMA wal_checkpoint(FULL)").use { cursor ->
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) { "Execution ledger has pending writes" }
        }
    }

    fun recordCount(): Int = NexoRunLedgerSchema.rawQuery(
        readableDatabase,
        "SELECT (SELECT COUNT(*) FROM execution_runs)+(SELECT COUNT(*) FROM execution_events)+(SELECT COUNT(*) FROM execution_items)+(SELECT COUNT(*) FROM execution_checkpoints)+(SELECT COUNT(*) FROM execution_model_requests)",
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    override fun reserveModelRequest(request: ModelBudgetRequest, now: Long): ModelBudgetRecord = transaction(writableDatabase) { db ->
        modelBudgetLedger.reserve(db, request, now)
    }

    override fun settleModelRequest(runId: RunId, settlement: ModelBudgetSettlement, now: Long): ModelBudgetRecord = transaction(writableDatabase) { db ->
        modelBudgetLedger.settle(db, runId, settlement, now)
    }

    override fun modelBudgetTotals(runId: RunId): ModelBudgetTotals = transaction(readableDatabase) { db ->
        modelBudgetLedger.totals(db, runId)
    }

    override fun modelBudgetRequests(runId: RunId): List<ModelBudgetRecord> = modelBudgetLedger.requests(readableDatabase, runId)

    private fun <T> transaction(db: SupportSQLiteDatabase, block: (SupportSQLiteDatabase) -> T): T =
        NexoRunLedgerSchema.inTransaction(db) { block(db) }

    companion object {
        private const val GOAL_EDIT_EFFECT_REVIEW_REQUIRED = "GOAL_EDIT_EFFECT_REVIEW_REQUIRED"
        private const val CHECKPOINT_CHUNK_CHARS = 32 * 1024
        private const val MAX_CHECKPOINT_CHARS = 64 * 1024 * 1024
        val terminalStates = setOf(RunState.SUCCEEDED, RunState.FAILED, RunState.CANCELLED, RunState.INTERRUPTED)

        private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        internal fun validTransition(before: RunState, after: RunState): Boolean = before == after || when (before) {
            RunState.CREATED -> after in setOf(RunState.ADMITTED, RunState.FAILED, RunState.CANCELLED, RunState.INTERRUPTED)
            RunState.ADMITTED -> after in setOf(RunState.RUNNING, RunState.WAITING_FOR_APPROVAL, RunState.FAILED, RunState.CANCELLED, RunState.INTERRUPTED)
            RunState.RUNNING -> after in setOf(RunState.WAITING_USER, RunState.WAITING_AUTH, RunState.WAITING_FOR_APPROVAL, RunState.WAITING_EVENT, RunState.PAUSED, RunState.VERIFYING) || after in terminalStates
            RunState.WAITING_USER, RunState.WAITING_AUTH, RunState.WAITING_FOR_APPROVAL, RunState.WAITING_EVENT, RunState.PAUSED -> after in setOf(
                RunState.RUNNING, RunState.WAITING_USER, RunState.WAITING_AUTH, RunState.WAITING_FOR_APPROVAL, RunState.WAITING_EVENT, RunState.PAUSED, RunState.VERIFYING,
            ) || after in terminalStates
            RunState.VERIFYING -> after in setOf(RunState.WAITING_USER, RunState.WAITING_AUTH, RunState.WAITING_FOR_APPROVAL, RunState.WAITING_EVENT, RunState.PAUSED) || after in terminalStates
            else -> false
        }
    }
}
