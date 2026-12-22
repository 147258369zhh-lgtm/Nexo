package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject

class AutomationDispatch<Operation>(
    val refreshNextDeadline: suspend (Context) -> Unit,
    val checkNow: (Context) -> Operation,
    val dispatchReady: (Context, String) -> Operation,
)

class AutomationToolHandler(
    private val storage: (Context) -> AutomationEventStore,
    private val dispatch: AutomationDispatch<*>,
    private val preview: (Context) -> AutomationDryRunEngine,
    private val traceHistory: TaskExecutionHistory<*>,
    private val hasUsageAccess: (Context) -> Boolean,
    private val functionSchema: (String, String, JSONObject) -> JSONObject,
) {
    suspend fun execute(
        context: Context,
        args: JSONObject,
        writesAllowed: Boolean,
        dryRunEngine: AutomationDryRunEngine = preview(context.applicationContext),
    ): String {
        val db = storage(context)
        val dao = db.tasks
        val action = args.getString("action")
        if (action == "list") {
            return db.owner.withTransaction {
                val schedules = dao.schedulesNow().groupBy { it.definitionId }
                val triggers = db.triggers.all().groupBy { it.definitionId }
                val requestedId = args.optString("id")
                val tasks = if (requestedId.isBlank()) dao.definitionsNow() else listOfNotNull(dao.definition(requestedId))
                JSONObject().put("ok", true).put("tasks", JSONArray(tasks.map { definition ->
                    val spec = runCatching { AutomationSpec.parse(definition.policyJson) }.getOrNull()
                    val rules = schedules[definition.id].orEmpty().map { it.editableJson() }
                    val events = triggers[definition.id].orEmpty().sortedBy { it.id }.map { it.editableJson() }
                    JSONObject().put("id", definition.id).put("title", definition.title).put("enabled", definition.enabled)
                        .put("updatedAt", definition.updatedAt).put("runKind", definition.runKind.name)
                        .put("targetId", definition.targetId).put("prompt", definition.promptTemplate)
                        .put("workflow", JSONObject(definition.policyJson))
                        .put("delivery_mode", (spec?.deliveryMode ?: AutomationDeliveryMode.ALWAYS).wire)
                        .put("session_mode", (spec?.sessionMode ?: AutomationSessionMode.ISOLATED).wire)
                        .put("memo", definition.memo)
                        .put("schedule", rules.singleOrNull() ?: JSONObject.NULL).put("schedules", JSONArray(rules))
                        .put("trigger", events.singleOrNull() ?: JSONObject.NULL).put("triggers", JSONArray(events))
                })).toString()
            }
        }
        if (action == "dry_run") {
            return executeDryRun(dao, args, dryRunEngine)
        }
        if (action == "trace") {
            return executeTrace(context, dao, args)
        }
        require(writesAllowed) { "后台任务不能再创建、修改或手动触发自动任务；请使用已配置的任务链" }
        require(args.optBoolean("confirmed")) { "需先取得用户对任务内容与触发条件的明确同意" }
        val id = args.optString("id")
        return when (action) {
            "save" -> {
                val saved = saveFromArgs(context, db, dao, args, id)
                JSONObject().put("ok", true).put("id", saved.first).toString()
            }
            "create_and_test" -> {
                val (savedId, spec, prompt) = saveFromArgs(context, db, dao, args, id)
                val triggerPayload = args.optJSONObject("triggerPayload") ?: JSONObject()
                val report = dryRunEngine.dryRun(spec, prompt, triggerPayload)
                JSONObject()
                    .put("ok", true)
                    .put("id", savedId)
                    .put("dryRun", report.toJson())
                    .toString()
            }
            "run" -> {
                require(dao.activeCount(id) == 0) { "该任务已有运行" }
                val run = AgentTaskRepository(dao).runNow(id)
                require(run != null) { "任务不存在或已暂停" }
                dispatch.dispatchReady(context, "manual-$run")
                JSONObject().put("ok", true).put("runId", run).toString()
            }
            "pause", "resume" -> {
                db.repository().setEnabled(id, action == "resume")
                dispatch.refreshNextDeadline(context)
                JSONObject().put("ok", true).toString()
            }
            "delete" -> {
                db.repository().delete(id)
                dispatch.refreshNextDeadline(context)
                JSONObject().put("ok", true).toString()
            }
            else -> error("不支持的自动任务操作")
        }
    }

    private suspend fun executeDryRun(
        dao: AgentTaskDao,
        args: JSONObject,
        dryRunEngine: AutomationDryRunEngine,
    ): String {
        val id = args.optString("id").trim()
        val workflowObj = args.optJSONObject("workflow")
        val (spec, prompt) = when {
            workflowObj != null -> {
                val parsed = AutomationSpec.parse(JSONObject(workflowObj.toString()).put("automationVersion", 1).toString())
                parsed to args.optString("prompt")
            }
            id.isNotEmpty() -> {
                val def = checkNotNull(dao.definition(id)) { "任务不存在" }
                AutomationSpec.parse(def.policyJson) to def.promptTemplate
            }
            else -> error("dry_run 需要提供 id 或 workflow")
        }
        val triggerPayload = args.optJSONObject("triggerPayload") ?: JSONObject()
        val report = dryRunEngine.dryRun(spec, prompt, triggerPayload)
        return report.toJson().toString()
    }

    private suspend fun executeTrace(
        context: Context,
        dao: AgentTaskDao,
        args: JSONObject,
    ): String {
        val explicitRunId = args.optString("runId").trim()
        val targetRunId = if (explicitRunId.isNotEmpty()) {
            explicitRunId
        } else {
            val defId = args.optString("id").trim()
            require(defId.isNotEmpty()) { "trace 需要提供 runId 或任务 id" }
            dao.runsForDefinition(defId).maxByOrNull { it.createdAt }?.id
                ?: error("该任务暂无执行记录")
        }
        val trace = checkNotNull(traceHistory.build(context, targetRunId)) { "执行记录不存在" }
        return JSONObject()
            .put("ok", true)
            .put("trace", trace.toJson())
            .toString()
    }

    private suspend fun saveFromArgs(
        context: Context,
        db: AutomationEventStore,
        dao: AgentTaskDao,
        args: JSONObject,
        id: String,
    ): Triple<String, AutomationSpec, String> {
        val existing = if (id.isBlank()) null else checkNotNull(dao.definition(id)) { "任务不存在" }
        if (existing != null && args.has("expectedUpdatedAt")) {
            require(existing.updatedAt == args.getLong("expectedUpdatedAt")) { "任务已变化，请重新读取" }
        }
        val previousSpec = existing?.let { AutomationSpec.parse(it.policyJson) }
        val workflow = args.optionalObject("workflow")
        val parsedSpec = when {
            workflow == null -> requireNotNull(previousSpec) { "新任务需要 workflow" }
            existing != null && workflow.toString() == JSONObject(existing.policyJson).toString() -> requireNotNull(previousSpec)
            else -> {
                val raw = previousSpec?.let { JSONObject(it.json()) } ?: JSONObject().put("automationVersion", 1)
                workflow.keys().forEach { key -> raw.put(key, workflow.get(key)) }
                AutomationSpec.parse(raw.toString()).copy(quietProgress = previousSpec?.quietProgress ?: false)
            }
        }
        val deliveryArg = args.optString("delivery_mode").trim().takeIf { it.isNotEmpty() && it != "null" }
        val sessionArg = args.optString("session_mode").trim().takeIf { it.isNotEmpty() && it != "null" }
        val spec = parsedSpec.copy(
            deliveryMode = deliveryArg?.let {
                requireNotNull(AutomationDeliveryMode.fromWire(it)) { "不支持的通知方式：$it" }
            } ?: parsedSpec.deliveryMode,
            sessionMode = sessionArg?.let {
                requireNotNull(AutomationSessionMode.fromWire(it)) { "不支持的输出位置：$it" }
            } ?: parsedSpec.sessionMode,
        )
        val event = args.optionalObject("trigger")
        val trigger = event?.let { j ->
            val type = AutomationTrigger.valueOf(j.getString("type"))
            val source = j.optString("source")
            if (type in setOf(AutomationTrigger.FILE_CHANGED, AutomationTrigger.FILE_CREATED)) {
                require(context.contentResolver.persistedUriPermissions.any { it.uri.toString() == source && it.isReadPermission }) {
                    "请先在自动任务页授权该监控目录"
                }
            }
            AutomationTriggerConfig.validate(type, source)
            if (type == AutomationTrigger.APP_OPENED) {
                require(hasUsageAccess(context)) { "请先授予使用情况访问权限" }
                require(
                    runCatching {
                        context.packageManager.getApplicationInfo(
                            source,
                            android.content.pm.PackageManager.ApplicationInfoFlags.of(0L),
                        )
                    }.isSuccess,
                ) { "目标应用未安装" }
            }
            AutomationTriggerEntity("", "", type.name, source, j.optString("extension"), j.optInt("cooldownSeconds", 900))
        }
        val title = if (existing != null && !args.has("title")) existing.title else args.getString("title")
        val prompt = args.optString("prompt").takeUnless { it.isBlank() || args.isNull("prompt") }
            ?: existing?.promptTemplate ?: title
        val requestedSchedule = args.optionalObject("schedule")
        val clearSchedule = args.opt("clearSchedule") == true
        val clearTriggers = args.opt("clearTriggers") == true
        require(!clearSchedule || requestedSchedule == null) { "不能同时设置和删除计划" }
        require(!clearTriggers || trigger == null) { "不能同时设置和删除触发条件" }
        val saved = db.owner.withTransaction {
            val oldRules = if (existing == null) emptyList() else dao.schedulesNow().filter { it.definitionId == id }
            val prior = oldRules.firstOrNull()
            val oldTriggers = if (existing == null) emptyList() else db.triggers.forDefinition(id)
            val events = when {
                clearTriggers -> emptyList()
                trigger == null -> oldTriggers
                else -> {
                    require(oldTriggers.size <= 1) { "组合触发条件请在自动任务页编辑" }
                    listOf(trigger.copy(enabled = oldTriggers.firstOrNull()?.enabled ?: true))
                }
            }
            val schedule = when {
                clearSchedule -> null
                requestedSchedule == null -> prior?.toRule()
                else -> {
                    require(oldRules.size <= 1) { "多条计划请在自动任务页编辑" }
                    requestedSchedule.scheduleRule(prior).also {
                        if (it.kind == AgentScheduleKind.INTERVAL && it != prior?.toRule()) require(it.intervalMinutes!! >= 15)
                    }
                }
            }
            val missed = requestedSchedule?.optionalString("missedRunPolicy")?.let { MissedRunPolicy.valueOf(it) }
                ?: prior?.missedRunPolicy ?: MissedRunPolicy.ASK_USER
            db.repository().save(
                existing, title, prompt, spec, events.firstOrNull(), schedule,
                existing?.runKind ?: AgentTaskRunKind.CHAT, existing?.targetId ?: "default", missed,
                additionalTriggers = events.drop(1),
            )
        }
        dispatch.refreshNextDeadline(context)
        dispatch.checkNow(context)
        return Triple(saved, spec, prompt)
    }

    private fun JSONObject.optionalObject(key: String): JSONObject? =
        if (isNull(key)) null else getJSONObject(key)

    private fun JSONObject.optionalString(key: String): String? =
        if (isNull(key)) null else getString(key)

    private fun AgentTaskScheduleEntity.editableJson() = JSONObject()
        .put("kind", kind.name).put("startAt", startAt).put("endAt", endAt ?: JSONObject.NULL)
        .put("intervalMinutes", intervalMinutes ?: JSONObject.NULL).put("hour", localHour ?: JSONObject.NULL)
        .put("minute", localMinute ?: JSONObject.NULL).put("weekdaysMask", weekdaysMask ?: JSONObject.NULL)
        .put("timeZoneId", timeZoneId).put("monthDay", monthDay ?: JSONObject.NULL)
        .put("calendar", JSONObject(calendarJson)).put("missedRunPolicy", missedRunPolicy.name)
        .put("paused", paused).put("nextRunAt", nextRunAt ?: JSONObject.NULL)

    private fun AutomationTriggerEntity.editableJson() = JSONObject()
        .put("type", type).put("source", source).put("extension", extension)
        .put("cooldownSeconds", cooldownSeconds).put("enabled", enabled)

    private fun JSONObject.scheduleRule(previous: AgentTaskScheduleEntity?): AgentScheduleRule {
        val kind = optionalString("kind")?.let(AgentScheduleKind::valueOf) ?: requireNotNull(previous).kind
        val sameKind = previous?.takeIf { it.kind == kind }
        fun number(key: String, prior: Int?): Int? = if (isNull(key)) prior else getInt(key)
        return AgentScheduleRule(
            kind = kind,
            startAt = if (isNull("startAt")) requireNotNull(sameKind).startAt else getLong("startAt"),
            endAt = if (isNull("endAt")) sameKind?.endAt else getLong("endAt"),
            intervalMinutes = if (isNull("intervalMinutes")) sameKind?.intervalMinutes else getLong("intervalMinutes"),
            localHour = number("hour", sameKind?.localHour),
            localMinute = number("minute", sameKind?.localMinute),
            weekdaysMask = number("weekdaysMask", sameKind?.weekdaysMask ?: 127.takeIf { kind == AgentScheduleKind.WEEKLY }),
            timeZoneId = optionalString("timeZoneId") ?: previous?.timeZoneId ?: java.time.ZoneId.systemDefault().id,
            monthDay = number("monthDay", sameKind?.monthDay ?: 1.takeIf { kind == AgentScheduleKind.MONTHLY }),
            calendar = optionalObject("calendar")?.let { AgentScheduleCalendar.fromJson(it.toString()) }
                ?: sameKind?.toRule()?.calendar ?: AgentScheduleCalendar(),
        )
    }

    fun schema(): JSONObject = functionSchema(
        "automation_manage",
        "管理混合确定性+AI自动任务。action=list/dry_run/trace/save/create_and_test/run/pause/resume/delete；" +
            "list/dry_run/trace 为只读操作，无需 confirmed=true，且 dry_run 零副作用、0 Token 实时校验条件、步骤策略与唤醒等级。" +
            "save/create_and_test/run/pause/resume/delete 需先取得用户同意后传 confirmed=true；create_and_test 创建后立即试运行验收。" +
            "list 可按 id 读取。save 带 id 仅更新指定字段，可传 expectedUpdatedAt 核对版本。改名只传 id、title 和确认。删除计划或所有事件须明确传 clearSchedule 或 clearTriggers 为 true。" +
            "workflow 为 {steps:[],condition:{},timeoutSeconds:540,allowedTools:null}；steps 支持 AGENT/SKILL/WAIT/CONDITION/NOTIFY/CLI/CAPABILITY/PLUGIN2（后 6 种为 0 Token 确定性步骤，CLI 填 cliNamespace+cliAction，CAPABILITY 填 capabilityId+cliAction，PLUGIN2 填 pluginId+cliAction，参数放 actionArgsJson）。" +
            "condition 支持 charging/network/unlocked/headset/airplaneMode/minimumBattery/maximumBattery/location/wifiSsid/timeWindowStart/timeWindowEnd/weekdaysMask/payloadContains/skipOnUnmet/any/groups。" +
            "trigger 支持所有设备/文件/位置/任务链事件以及 NOTIFICATION_RECEIVED（source 为包名、* 或 JSON {packageName,titleContains,textContains}）与 HOOK_EVENT（source 为 moduleId 或 moduleId:eventType）。" +
            "schedule 为 {kind:ONCE/INTERVAL/DAILY/WEEKLY/MONTHLY,startAt,intervalMinutes,hour,minute,weekdaysMask,timeZoneId,monthDay}。" +
            "delivery_mode 控制纯 AI 任务通知方式，always 每次通知，on_change 变化时通知，silent 静默归档。" +
            "session_mode 控制结果保存位置，isolated 独立归档，dedicated 写入任务专属对话。只修改其中一项时另一项保持原值。" +
            "创建或修改完成后，用通俗中文告诉用户排期、通知方式和输出位置。",
        JSONObject().put(
            "type",
            "object",
        ).put(
            "properties",
            JSONObject()
                .put(
                    "action",
                    JSONObject().put(
                        "type",
                        "string",
                    ).put(
                        "enum",
                        JSONArray(listOf("list", "dry_run", "trace", "save", "create_and_test", "run", "pause", "resume", "delete")),
                    ),
                )
                .put("id", JSONObject().put("type", "string"))
                .put("expectedUpdatedAt", JSONObject().put("type", "integer"))
                .put("clearSchedule", JSONObject().put("type", "boolean"))
                .put("clearTriggers", JSONObject().put("type", "boolean"))
                .put("runId", JSONObject().put("type", "string"))
                .put("title", JSONObject().put("type", "string"))
                .put("prompt", JSONObject().put("type", "string"))
                .put("workflow", JSONObject().put("type", "object"))
                .put("trigger", JSONObject().put("type", "object"))
                .put("triggerPayload", JSONObject().put("type", "object"))
                .put("schedule", JSONObject().put("type", "object"))
                .put("delivery_mode", JSONObject().put("type", "string")
                    .put("enum", JSONArray(AutomationDeliveryMode.entries.map { it.wire })))
                .put("session_mode", JSONObject().put("type", "string")
                    .put("enum", JSONArray(AutomationSessionMode.entries.map { it.wire })))
                .put("confirmed", JSONObject().put("type", "boolean")),
        ).put("required", JSONArray().put("action")),
    )
}
