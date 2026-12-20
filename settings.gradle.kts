pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                ivy {
                    name = "sherpaOfficialReleases"
                    url = uri("https://github.com/k2-fsa/sherpa-onnx/releases/download")
                    patternLayout { artifact("v[revision]/[artifact]-[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("com.k2fsa.sherpa", "sherpa-onnx-static-link-onnxruntime") }
        }
    }
}

rootProject.name = "Nexo"
include(":app")
include(":kernel-api")
include(":application-api")
include(":plugin-runtime")
include(":run-metrics")
include(":metrics-store")
include(":media-store")
include(":core-store")
include(":agent-runtime-host")
include(":system-hooks")
include(":data-database")
include(":core-runtime")
include(":backup-store")
include(":agent-automation")
include(":agent-memory")
include(":agent-voice")
include(":agent-voice-android")
include(":agent-workspace")
include(":agent-run")
include(":agent-approval")
include(":tool-permissions")
include(":agent-android")
include(":agent-browser")
include(":agent-model")
include(":agent-gateway")
include(":agent-workflow")
include(":agent-subagent")
include(":agent-local-model")
include(":agent-settings")
include(":agent-knowledge")
include(":agent-control")
include(":agent-meeting")
include(":agent-capability")
include(":agent-runtime-core")
include(":agent-skill")
include(":agent-plugin2")
include(":agent-a2a")
include(":agent-mcp")
include(":agent-device")
include(":agent-terminal")
include(":agent-web")
include(":agent-context")
include(":agent-connector")
include(":agent-accessibility")
include(":agent-network")
include(":agent-media")
include(":agent-projects")
include(":agent-roleplay")
include(":a2a-store")
include(":agent-notebook")
include(":agent-phone")
include(":agent-cloud")
include(":agent-learning")
include(":agent-tasks")
include(":agent-virtualdisplay")
include(":agent-cli")
include(":ui-metrics")
include(":ui-foundation")
include(":ui-plugins")
include(":ui-chat")
include(":ui-markdown")
include(":ui-providers")
include(":ui-automation")
include(":ui-terminal")
include(":ui-capabilities")
