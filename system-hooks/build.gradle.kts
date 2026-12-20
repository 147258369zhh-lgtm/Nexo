plugins {
    alias(libs.plugins.android.library)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.mangi.nexo.system.hooks"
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
    api(project(":kernel-api"))
    implementation(project(":agent-runtime-core"))
    implementation(project(":agent-android"))
    implementation(project(":core-runtime"))
    implementation(project(":agent-model"))
    implementation(project(":agent-accessibility"))
    implementation(project(":agent-phone"))
    implementation(project(":agent-virtualdisplay"))
    implementation(libs.androidx.core)
    implementation(libs.kotlinx.coroutines.core)
    compileOnly(libs.libxposed.api)
    api(libs.libxposed.service)
    implementation(libs.dexkit)
    testImplementation(libs.libxposed.api)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.json)
}
