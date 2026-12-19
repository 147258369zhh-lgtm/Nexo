plugins {
    alias(libs.plugins.android.library)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.workflow"
    compileSdk = 37
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
}

dependencies {
    api(project(":agent-automation"))
    implementation(project(":agent-voice"))
    api(project(":agent-run"))
    api(project(":agent-model"))
    implementation(libs.androidx.core)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
