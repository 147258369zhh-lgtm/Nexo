package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.plugin2.GitHubPluginProject
import io.github.mangi.nexo.agent.plugin2.Plugin2ManifestParser
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.skill.GitHubSkillInspection
import io.github.mangi.nexo.agent.skill.GitHubSkillRepository
import io.github.mangi.nexo.agent.skill.GitHubSkillSourceException
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

class GitHubPluginInspection(
    private val context: Context,
    private val preparedGitHubPlugins: ConcurrentHashMap<String, GitHubPluginProject>,
    private val isClosed: () -> Boolean,
) {
    fun inspect(
        source: PublicGitHubSkillSource,
        repository: GitHubSkillRepository,
        inspection: GitHubSkillInspection,
        preparePlugin: Boolean,
    ): JSONArray {
        val plugins = JSONArray()
        for (candidate in inspection.pluginManifests) {
            val item = JSONObject().put("path", candidate.directory).put("manifest_blob", candidate.blobSha)
            val selected = candidate.directory == (inspection.prefix ?: ".") ||
                (inspection.pluginManifests.size == 1 && !inspection.pluginManifestsTruncated)
            if (selected) {
                try {
                    val text = source.readPluginManifest(repository, candidate)
                    require(Plugin2ManifestParser.safeJsonDepth(text, 32))
                    val manifest = Plugin2ManifestParser.parse(text)
                    item.put("status", "nexo_plugin_manifest").put("id", manifest.id).put("version", manifest.version)
                    if (preparePlugin && candidate.directory == (repository.path ?: ".")) {
                        item.put("preparation", "failed")
                        try {
                            val project = GitHubPluginProject.prepare(
                                context,
                                source,
                                repository,
                                inspection.commitSha,
                                candidate,
                                manifest,
                            )
                            preparedGitHubPlugins[project.token] = project
                            if (isClosed()) {
                                preparedGitHubPlugins.remove(project.token)?.close()
                                throw AgentRunCancelledException()
                            }
                            item.put("prepared_project", project.token).put("source", project.sourceUrl)
                                .put("preparation", "validated").put("permissions", JSONArray(manifest.permissionSummaryLines()))
                        } catch (failure: GitHubSkillSourceException) {
                            if (failure.code == "GITHUB_REQUEST_CANCELLED") throw failure
                            item.put("error", failure.code)
                        } catch (_: IllegalArgumentException) {
                            item.put("error", "PLUGIN_PROJECT_VALIDATION_FAILED")
                        } catch (_: java.io.IOException) {
                            item.put("error", "PLUGIN_ARCHIVE_UNAVAILABLE")
                        }
                    }
                } catch (failure: GitHubSkillSourceException) {
                    if (failure.code == "GITHUB_REQUEST_CANCELLED") throw failure
                    item.put("status", "manifest_unavailable").put("error", failure.code)
                } catch (_: JSONException) {
                    item.put("status", "unrecognized_manifest")
                } catch (_: IllegalArgumentException) {
                    item.put("status", "unrecognized_manifest")
                }
            } else item.put("status", "inspect_path_for_manifest")
            plugins.put(item)
        }
        return plugins
    }
}
