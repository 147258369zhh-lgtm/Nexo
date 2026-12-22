package io.github.mangi.nexo.fork.tasks

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal object AgentAutomationTools {
    suspend fun execute(
        context: Context,
        args: JSONObject,
        writesAllowed: Boolean,
        dryRunEngine: AutomationDryRunEngine = AutomationDryRunEngine(context.applicationContext),
    ): String {
        val db = AgentTaskDatabase.get(context)
        val dao = db.agentTaskDao()
        val action = args.getString("action")
        if (action == "list") {
            return JSONObject().put("ok", true).put("tasks", JSONArray(dao.definitionsNow().map {
                val spec = runCatching { AutomationSpec.parse(it.policyJson) }.getOrNull()
                JSONObject().put("id", it.id).put("title", it.title).put("enabled", it.enabled).put("workflow", JSONObject(it.policyJson))
                    .put("delivery_mode", (spec?.deliveryMode ?: AutomationDeliveryMode.ALWAYS).wire)
                    .put("session_mode", (spec?.sessionMode ?: AutomationSessionMode.ISOLATED).wire)
                    .put("memo", it.memo)
            })).toString()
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
                AgentTaskWorkScheduler.dispatchReady(context, "manual-$run")
                JSONObject().put("ok", true).put("runId", run).toString()
            }
            "pause", "resume" -> {
                AutomationRepository(db).setEnabled(id, action == "resume")
                AgentTaskWorkScheduler.refreshNextDeadline(context)
                JSONObject().put("ok", true).toString()
            }
            "delete" -> {
                AutomationRepository(db).delete(id)
                AgentTaskWorkScheduler.refreshNextDeadline(context)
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
        val trace = checkNotNull(TaskExecutionTrace.build(context, targetRunId)) { "执行记录不存在" }
        return JSONObject()
            .put("ok", true)
            .put("trace", trace.toJson())
            .toString()
    }

    private suspend fun saveFromArgs(
        context: Context,
        db: AgentTaskDatabase,
        dao: AgentTaskDao,
        args: JSONObject,
        id: String,
    ): Triple<String, AutomationSpec, String> {
        val existing = if (id.isBlank()) null else checkNotNull(dao.definition(id)) { "任务不存在" }
        val existingSpec = existing?.let { runCatching { AutomationSpec.parse(it.policyJson) }.getOrNull() }
        val rawWorkflow = args.optJSONObject("workflow")?.let { JSONObject(it.toString()) } ?: JSONObject()
        val workflowJson = rawWorkflow.put("automationVersion", 1)
        val parsedSpec = AutomationSpec.parse(workflowJson.toString())
        val deliveryArg = args.optString("delivery_mode").trim().takeIf { it.isNotEmpty() && it != "null" }
        val sessionArg = args.optString("session_mode").trim().takeIf { it.isNotEmpty() && it != "null" }
        val deliveryMode = when {
            deliveryArg != null -> requireNotNull(AutomationDeliveryMode.fromWire(deliveryArg)) { "不支持的通知方式：$deliveryArg" }
            workflowJson.has("deliveryMode") && !workflowJson.isNull("deliveryMode") -> parsedSpec.deliveryMode
            else -> existingSpec?.deliveryMode ?: AutomationDeliveryMode.ALWAYS
        }
        val sessionMode = when {
            sessionArg != null -> requireNotNull(AutomationSessionMode.fromWire(sessionArg)) { "不支持的输出位置：$sessionArg" }
            workflowJson.has("sessionMode") && !workflowJson.isNull("sessionMode") -> parsedSpec.sessionMode
            else -> existingSpec?.sessionMode ?: AutomationSessionMode.ISOLATED
        }
        val spec = parsedSpec.copy(
            quietProgress = existingSpec?.quietProgress ?: false,
            deliveryMode = deliveryMode,
            sessionMode = sessionMode,
        )
        val event = args.optJSONObject("trigger")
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
                require(AutomationTriggers.hasUsageAccess(context)) { "请先授予使用情况访问权限" }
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
        val schedule = args.optJSONObject("schedule")?.let { j ->
            AgentScheduleRule(
                kind = AgentScheduleKind.valueOf(j.getString("kind")),
                startAt = j.getLong("startAt"),
                intervalMinutes = j.optLong("intervalMinutes").takeIf { it > 0 },
                localHour = j.optInt("hour"),
                localMinute = j.optInt("minute"),
                weekdaysMask = j.optInt("weekdaysMask", 127),
                timeZoneId = j.optString("timeZoneId", java.time.ZoneId.systemDefault().id),
                monthDay = j.optInt("monthDay", 1),
            )
        }
        require(trigger == null || schedule == null) { "请选择一种触发方式" }
        if (schedule?.kind == AgentScheduleKind.INTERVAL) require(schedule.intervalMinutes!! >= 15)
        val title = args.getString("title")
        val prompt = args.optString("prompt").ifBlank { title }
        val saved = AutomationRepository(db).save(existing, title, prompt, spec, trigger, schedule)
        AgentTaskWorkScheduler.refreshNextDeadline(context)
        AgentTaskWorkScheduler.checkNow(context)
        return Triple(saved, spec, prompt)
    }

    fun schema(): JSONObject = io.github.mangi.nexo.agent.model.AgentToolSchema.function(
        "automation_manage",
        "管理混合确定性+AI自动任务。action=list/dry_run/trace/save/create_and_test/run/pause/resume/delete；" +
            "list/dry_run/trace 为只读操作，无需 confirmed=true，且 dry_run 零副作用、0 Token 实时校验条件、步骤策略与唤醒等级。" +
            "save/create_and_test/run/pause/resume/delete 需先取得用户同意后传 confirmed=true；create_and_test 创建后立即试运行验收。" +
            "workflow 为 {steps:[],condition:{},timeoutSeconds:540,allowedTools:null}；steps 支持 AGENT/SKILL/WAIT/CONDITION/NOTIFY/CLI/CAPABILITY/PLUGIN2（后 6 种为 0 Token 确定性步骤，CLI 填 cliNamespace+cliAction，CAPABILITY 填 capabilityId+cliAction，PLUGIN2 填 pluginId+cliAction，参数放 actionArgsJson）。" +
            "condition 支持 charging/network/unlocked/headset/airplaneMode/minimumBattery/maximumBattery/location/wifiSsid/timeWindowStart/timeWindowEnd/weekdaysMask/payloadContains/skipOnUnmet/any/groups。" +
            "trigger 支持所有设备/文件/位置/任务链事件以及 NOTIFICATION_RECEIVED（source 为包名、* 或 JSON {packageName,titleContains,textContains}）与 HOOK_EVENT（source 为 moduleId 或 moduleId:eventType）。" +
            "schedule 为 {kind:ONCE/INTERVAL/DAILY/WEEKLY/MONTHLY,startAt,intervalMinutes,hour,minute,weekdaysMask,timeZoneId,monthDay}。" +
            "delivery_mode 控制纯 AI 任务跑完后的通知方式：always=每次都通知（默认）、on_change=仅在变化时通知、silent=静默归档不通知；" +
            "session_mode 控制结果保存位置：isolated=每次独立归档（默认）、dedicated=写入任务专属对话。只修改其中一项时另一项保持原值。" +
            "创建或修改完成后，用通俗中文告诉用户排期（下次执行时间）、通知方式和输出位置。",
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
                .put("runId", JSONObject().put("type", "string"))
                .put("title", JSONObject().put("type", "string"))
                .put("prompt", JSONObject().put("type", "string"))
                .put("workflow", JSONObject().put("type", "object"))
                .put("trigger", JSONObject().put("type", "object"))
                .put("triggerPayload", JSONObject().put("type", "object"))
                .put("schedule", JSONObject().put("type", "object"))
                .put(
                    "delivery_mode",
                    JSONObject().put("type", "string")
                        .put("enum", JSONArray(AutomationDeliveryMode.entries.map { it.wire }))
                        .put("description", "纯 AI 任务结果通知方式：always 每次通知；on_change 仅在变化时通知；silent 静默归档不通知。"),
                )
                .put(
                    "session_mode",
                    JSONObject().put("type", "string")
                        .put("enum", JSONArray(AutomationSessionMode.entries.map { it.wire }))
                        .put("description", "纯 AI 任务结果保存位置：isolated 每次独立归档；dedicated 写入任务专属对话。"),
                )
                .put("confirmed", JSONObject().put("type", "boolean")),
        ).put("required", JSONArray().put("action")),
    )
}
