plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

java { toolchain { languageVersion = JavaLanguageVersion.of(25) } }

android {
    namespace = "io.github.zhh_lgtm.nexo.ui.foundation"
    compileSdk = 37
    compileSdkMinor = 2
    defaultConfig { minSdk = 33 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
}

dependencies {
    api(project(":application-api"))
    implementation(libs.miuix.ui)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.material)
    implementation(libs.miuix.symbol)
    implementation(libs.androidx.lifecycle.runtime.compose)
    testImplementation(libs.junit)
}
