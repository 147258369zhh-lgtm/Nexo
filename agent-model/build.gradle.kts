plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.agent.model"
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

androidComponents {
    onVariants { variant ->
        variant.hostTests.values.forEach { test ->
            test.sources.kotlin?.addStaticSourceDirectory(rootProject.file("test-support/provider-auth/kotlin").path)
        }
    }
}

dependencies {
    implementation(libs.nimbus.jose.jwt)
    implementation(project(":agent-network"))
    api(project(":agent-run"))
    // Local-model contracts live below the application shell so future runtime extraction does
    // not need to depend on app/data implementation classes.
    api(project(":application-api"))
    api(project(":run-metrics"))
    api(project(":core-store"))
    api(project(":agent-approval"))
    api(libs.kotlinx.coroutines.core)
    api(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.robolectric)
}

// core-store still exports core-runtime's platform adapters. Model code must use the
// injected permission check. Keep those adapters available to their owners at runtime.
configurations.matching { it.name.endsWith("CompileClasspath") }.configureEach {
    exclude(module = "agent-android")
}
