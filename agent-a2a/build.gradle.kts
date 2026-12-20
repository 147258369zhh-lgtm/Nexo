plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.a2a"
    compileSdk = 37
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
}

dependencies {
    api(project(":a2a-store"))
    api(project(":agent-runtime-core"))
    implementation(project(":agent-network"))
    implementation(project(":agent-model"))
    implementation(project(":agent-approval"))
    implementation(libs.androidx.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
