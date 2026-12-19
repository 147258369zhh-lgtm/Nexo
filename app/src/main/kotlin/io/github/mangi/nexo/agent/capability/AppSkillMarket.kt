package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.skill.SkillPrerequisiteStatus
import io.github.mangi.nexo.agent.skill.SkillReadinessInspector
import io.github.mangi.nexo.agent.skill.SkillRuntime
import io.github.mangi.nexo.agent.skill.SkillVersionService
import okhttp3.OkHttpClient

internal fun SkillMarketService(
    context: Context,
    baseClient: OkHttpClient = AgentHttpClient.client,
    dependencyInstallObserver: (String?) -> Unit = {},
): SkillMarketService {
    val app = context.applicationContext
    return SkillMarketService(
        context = app,
        baseClient = baseClient,
        index = SkillRuntime.createIndexService(app),
        installer = SkillRuntime.createPackageInstaller(app),
        provenanceStore = SkillRuntime.createProvenanceStore(app),
        backupCurrent = { SkillVersionService(app).backupCurrent(it) },
        captureMissingRequirements = {
            val environment = SkillReadinessInspector.capture(app)
            val inspect: (List<String>) -> List<String> = { requirements ->
                SkillReadinessInspector.inspect(requirements, environment)
                    .filter { it.status == SkillPrerequisiteStatus.BLOCKED }
                    .map { it.requirement }
            }
            inspect
        },
        dependencyInstallObserver = dependencyInstallObserver,
    )
}
