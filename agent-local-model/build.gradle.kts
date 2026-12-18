plugins {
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
}

dependencies {
    api(project(":agent-model"))
    implementation(libs.androidx.core)
    api("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
