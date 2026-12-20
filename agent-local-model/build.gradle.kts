plugins {
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.library)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.localmodel"
    compileSdk = 37
    defaultConfig { minSdk = 33 }
    buildFeatures {
        aidl = true
    }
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
    implementation(project(":agent-runtime-core"))
    implementation(project(":core-runtime"))
    implementation(libs.kotlinx.serialization.json)
    implementation(project(":agent-network"))
    implementation(project(":agent-run"))
    implementation(project(":agent-model"))
    implementation(libs.androidx.core)
    implementation(libs.androidx.work.runtime)
    api("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.json)
}
