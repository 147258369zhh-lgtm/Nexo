plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.control"
    compileSdk = 37
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                "--enable-native-access=ALL-UNNAMED",
            )
        }
    }
}

dependencies {
    implementation(project(":agent-media"))
    implementation(libs.kotlinx.serialization.json)
    implementation(project(":agent-settings"))
    implementation(project(":agent-learning"))
    implementation(project(":agent-subagent"))
    implementation(project(":agent-local-model"))
    api(project(":application-api"))
    api(project(":agent-runtime-core"))
    api(project(":agent-capability"))
    api(project(":agent-connector"))
    implementation(project(":agent-run"))
    implementation(project(":agent-a2a"))
    testImplementation(libs.robolectric)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
