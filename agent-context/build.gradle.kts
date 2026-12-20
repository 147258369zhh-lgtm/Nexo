plugins {
    alias(libs.plugins.android.library)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.context"
    compileSdk = 37
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
    testOptions {
        unitTests.all {
            it.jvmArgs("--enable-native-access=ALL-UNNAMED")
        }
    }
}

dependencies {
    implementation(project(":agent-roleplay"))
    implementation(project(":agent-memory"))
    implementation(project(":agent-model"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.commons.compress)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
