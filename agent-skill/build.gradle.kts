plugins {
    alias(libs.plugins.android.library)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.skill"
    compileSdk = 37
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
}

dependencies {
    implementation(project(":agent-terminal"))
    implementation(project(":agent-learning"))
    implementation(project(":agent-runtime-core"))
    implementation(project(":core-runtime"))
    implementation(project(":agent-model"))
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
