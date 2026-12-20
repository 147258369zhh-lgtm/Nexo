plugins {
    alias(libs.plugins.android.library)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.virtualdisplay"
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
    implementation(project(":agent-device"))
    implementation(project(":agent-terminal"))
    implementation(project(":agent-accessibility"))
    implementation(project(":agent-run"))
    implementation(project(":kernel-api"))
    implementation(project(":core-runtime"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.hidden.api.bypass)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
