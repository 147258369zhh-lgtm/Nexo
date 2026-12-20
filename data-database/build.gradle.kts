plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.mangi.nexo.data.database"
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

ksp {
    arg("room.schemaLocation", layout.buildDirectory.dir("roomSchemas").get().asFile.path)
}

dependencies {
    implementation(project(":agent-roleplay"))
    implementation(project(":a2a-store"))
    implementation(project(":agent-projects"))
    implementation(project(":media-store"))
    implementation(project(":agent-run"))
    implementation(project(":kernel-api"))
    implementation(project(":core-store"))
    implementation(project(":metrics-store"))
    implementation(project(":agent-automation"))
    implementation(project(":agent-learning"))
    implementation(project(":agent-skill"))
    implementation(project(":core-runtime"))
    implementation(project(":agent-knowledge"))
    implementation(project(":agent-runtime-core"))
    implementation(project(":agent-workflow"))
    api(libs.room.runtime)
    implementation(libs.sqlite.bundled)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}

apply(from = rootProject.file("gradle/bundled-sqlite-tests.gradle.kts"))
