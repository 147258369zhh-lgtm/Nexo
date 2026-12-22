import java.security.MessageDigest
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.type.ArtifactTypeDefinition

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val releaseStoreFile = System.getenv("NEXO_RELEASE_STORE_FILE")
val releaseStorePassword = System.getenv("NEXO_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = System.getenv("NEXO_RELEASE_KEY_ALIAS")
val releaseKeyPassword = System.getenv("NEXO_RELEASE_KEY_PASSWORD")
val hasReleaseSigning = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword
).all { !it.isNullOrBlank() }

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

// CI 对非发版构建传入提交号，按 SemVer 构建元数据追加为 +<sha>，不影响版本先后；本地与发版构建不传
val buildMetadata = providers.gradleProperty("nexo.buildMetadata").orNull?.takeIf { it.isNotBlank() }
require(buildMetadata == null || buildMetadata.matches(Regex("[0-9A-Za-z.-]+"))) {
    "nexo.buildMetadata 只能包含字母、数字、点和连字符"
}
val buildMetadataSuffix = buildMetadata?.let { "+$it" }.orEmpty()
// Public registration identifiers only. Application secrets belong to the HTTPS broker.
val workBuddyBrokerOrigin = providers.gradleProperty("nexo.workBuddyBrokerOrigin").orNull.orEmpty()
require(workBuddyBrokerOrigin.isBlank() || workBuddyBrokerOrigin.matches(Regex("https://[A-Za-z0-9.-]{1,253}")))
val outlookClientId = providers.gradleProperty("nexo.outlookClientId").orNull.orEmpty()
require(outlookClientId.isBlank() || outlookClientId.matches(Regex("[A-Fa-f0-9-]{36}")))
val githubClientId = providers.gradleProperty("nexo.githubClientId").orNull.orEmpty()
require(githubClientId.isBlank() || githubClientId.matches(Regex("[A-Za-z0-9_]{1,100}")))
val drive115AppId = providers.gradleProperty("nexo.drive115AppId").orNull.orEmpty()
require(drive115AppId.isBlank() || drive115AppId.matches(Regex("[0-9]{1,20}")))


// Package the signed, read-only native worker, never an executable copied into app files.
val magpieWork = layout.buildDirectory.dir("embeddedMagpieCache")
val magpieJni = layout.buildDirectory.dir("generated/embeddedMagpie/jniLibs")
val magpieAssets = layout.buildDirectory.dir("generated/embeddedMagpie/assets")
val magpieGo = providers.environmentVariable("NEXO_MAGPIE_GO")
val magpieCache = providers.environmentVariable("NEXO_MAGPIE_BUILD_CACHE")
val buildEmbeddedMagpie = tasks.register<Exec>("buildEmbeddedMagpie") {
    group = "build"
    description = "Builds the pinned Magpie ARM64 worker and its dependency notices."
    val script = rootProject.file("scripts/build_embedded_magpie.py")
    inputs.file(script)
    inputs.dir(rootProject.file("native/embedded-magpie"))
    inputs.property("goOverride", magpieGo.orElse(""))
    outputs.dirs(magpieJni, magpieAssets)
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(
        python, script.absolutePath,
        "--work", magpieCache.orNull ?: magpieWork.get().asFile.absolutePath,
        "--jni", magpieJni.get().asFile.absolutePath,
        "--assets", magpieAssets.get().asFile.absolutePath,
    ) + (magpieGo.orNull?.let { listOf("--go", it) } ?: emptyList()))
}

val tsnetJni = layout.buildDirectory.dir("generated/embeddedTsnet/jniLibs")
val tsnetAssets = layout.buildDirectory.dir("generated/embeddedTsnet/assets")
val buildEmbeddedTsnet = tasks.register<Exec>("buildEmbeddedTsnet") {
    group = "build"
    description = "Builds the embedded Tailscale (tsnet) ARM64 daemon and its dependency notices."
    val script = rootProject.file("scripts/build_embedded_tsnet.py")
    inputs.file(script)
    inputs.dir(rootProject.file("native/embedded-tsnet"))
    inputs.property("goOverride", magpieGo.orElse(""))
    outputs.dirs(tsnetJni, tsnetAssets)
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(
        python, script.absolutePath,
        "--work", magpieCache.orNull ?: magpieWork.get().asFile.absolutePath,
        "--jni", tsnetJni.get().asFile.absolutePath,
        "--assets", tsnetAssets.get().asFile.absolutePath,
    ) + (magpieGo.orNull?.let { listOf("--go", it) } ?: emptyList()))
}

val adbJni = layout.buildDirectory.dir("generated/embeddedAdb/jniLibs")
val adbAssets = layout.buildDirectory.dir("generated/embeddedAdb/assets")
val buildEmbeddedAdb = tasks.register<Exec>("buildEmbeddedAdb") {
    group = "build"
    description = "Builds the integrated static ARM64 ADB client and its license notices."
    val script = rootProject.file("scripts/build_embedded_adb.py")
    inputs.file(script)
    inputs.dir(rootProject.file("native/embedded-adb"))
    inputs.property("goOverride", magpieGo.orElse(""))
    outputs.dirs(adbJni, adbAssets)
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(
        python, script.absolutePath,
        "--work", magpieCache.orNull ?: magpieWork.get().asFile.absolutePath,
        "--jni", adbJni.get().asFile.absolutePath,
        "--assets", adbAssets.get().asFile.absolutePath,
    ) + (magpieGo.orNull?.let { listOf("--go", it) } ?: emptyList()))
}

// The three pinned Go workers share a toolchain cache. Serialize their builds so a clean
// parallel Gradle invocation cannot race while downloading or extracting the same Go release.
buildEmbeddedTsnet.configure { dependsOn(buildEmbeddedMagpie) }
buildEmbeddedAdb.configure { dependsOn(buildEmbeddedTsnet) }

val testEmbeddedMagpieHost = tasks.register<Exec>("testEmbeddedMagpieHost") {
    group = "verification"
    description = "Runs host tests for Nexo's embedded Magpie bridge and provider integrations."
    dependsOn(buildEmbeddedMagpie)
    val script = rootProject.file("scripts/build_embedded_magpie.py")
    inputs.file(script)
    inputs.dir(rootProject.file("native/embedded-magpie"))
    inputs.property("goOverride", magpieGo.orElse(""))
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(
        python, script.absolutePath,
        "--work", magpieCache.orNull ?: magpieWork.get().asFile.absolutePath,
        "--jni", magpieJni.get().asFile.absolutePath,
        "--assets", magpieAssets.get().asFile.absolutePath,
        "--host-test",
    ) + (magpieGo.orNull?.let { listOf("--go", it) } ?: emptyList()))
}

val testEmbeddedTsnetHost = tasks.register<Exec>("testEmbeddedTsnetHost") {
    group = "verification"
    description = "Runs host tests for the embedded Tailscale tsnet worker."
    dependsOn(buildEmbeddedTsnet)
    val script = rootProject.file("scripts/build_embedded_tsnet.py")
    inputs.file(script)
    inputs.dir(rootProject.file("native/embedded-tsnet"))
    inputs.property("goOverride", magpieGo.orElse(""))
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(
        python, script.absolutePath,
        "--work", magpieCache.orNull ?: magpieWork.get().asFile.absolutePath,
        "--jni", tsnetJni.get().asFile.absolutePath,
        "--assets", tsnetAssets.get().asFile.absolutePath,
        "--host-test",
    ) + (magpieGo.orNull?.let { listOf("--go", it) } ?: emptyList()))
}

val testEmbeddedAdbHost = tasks.register<Exec>("testEmbeddedAdbHost") {
    group = "verification"
    description = "Runs host tests for the embedded static ADB client."
    dependsOn(buildEmbeddedAdb)
    val script = rootProject.file("scripts/build_embedded_adb.py")
    inputs.file(script)
    inputs.dir(rootProject.file("native/embedded-adb"))
    inputs.property("goOverride", magpieGo.orElse(""))
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(
        python, script.absolutePath,
        "--work", magpieCache.orNull ?: magpieWork.get().asFile.absolutePath,
        "--jni", adbJni.get().asFile.absolutePath,
        "--assets", adbAssets.get().asFile.absolutePath,
        "--host-test",
    ) + (magpieGo.orNull?.let { listOf("--go", it) } ?: emptyList()))
}

// Android source sets consume the directory paths, not the producer of a FileCollection.
tasks.configureEach {
    if ((name.startsWith("merge") && (name.endsWith("Assets") || name.endsWith("JniLibFolders"))) ||
        name.contains("lint", ignoreCase = true)
    ) {
        dependsOn(buildEmbeddedMagpie, buildEmbeddedTsnet, buildEmbeddedAdb)
    }
}

android {
    sourceSets.getByName("main").apply {
        jniLibs.directories.add(magpieJni.get().asFile.path)
        assets.directories.add(magpieAssets.get().asFile.path)
        jniLibs.directories.add(tsnetJni.get().asFile.path)
        assets.directories.add(tsnetAssets.get().asFile.path)
        jniLibs.directories.add(adbJni.get().asFile.path)
        assets.directories.add(adbAssets.get().asFile.path)
    }
    namespace = "io.github.mangi.nexo"
    compileSdk = 37
    compileSdkMinor = 2
    ndkVersion = libs.versions.ndk.get()

    defaultConfig {
        // 独立的 Nexo 安装身份；不覆盖其他版本的数据或权限。
        applicationId = "io.github.zhh_lgtm.nexo"
        minSdk = 33
        targetSdk = 37
        versionCode = 2026122109
        versionName = "1.0.2.4"
        testInstrumentationRunner = "io.github.mangi.nexo.agent.plugin2.QuickJsInstallProbe"
        buildConfigField("String", "WORKBUDDY_BROKER_ORIGIN", "\"$workBuddyBrokerOrigin\"")
        buildConfigField("String", "OUTLOOK_CLIENT_ID", "\"$outlookClientId\"")
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"$githubClientId\"")
        buildConfigField("String", "DRIVE_115_APP_ID", "\"$drive115AppId\"")


        ndk {
            // 同时过滤本地与依赖 AAR 的原生库，确保 APK 仅包含 ARM64。
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(requireNotNull(releaseStoreFile))
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            // 版本名带构建类型标记，设置页与 APK 文件名据此区分 Debug 包
            versionNameSuffix = "-debug" + buildMetadataSuffix
            isMinifyEnabled = false
            isPseudoLocalesEnabled = true
            // Android Studio Live Edit uses the debug variant. Sign that variant with
            // the production key when available so it can update an installed release
            // in place instead of asking the user to erase app data after a signature mismatch.
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.findByName("release")
            }
        }
        release {
            versionNameSuffix = buildMetadataSuffix
            signingConfig = signingConfigs.findByName("release")
            // ColorOS 会依据 pkgFlags 中的 DEBUGGABLE 将侧载无障碍服务判为风险。
            // release 必须始终关闭调试标志，不能依赖 AGP 的默认值。
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("performance") {
            initWith(getByName("release"))
            // 后续同签名的 Nexo 性能版可以原地更新。
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            versionNameSuffix = "-smooth" + buildMetadataSuffix
            isDebuggable = false
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }

    androidResources {
        localeFilters += listOf("en", "b+zh+Hans", "b+zh+Hant")
    }

    packaging {
        dex {
            useLegacyPackaging = true
        }
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libproot_exec.so", "**/libproot_loader.so", "**/libnexo_pty.so", "**/libnexo_magpie_exec.so", "**/libnexo_adb_exec.so")
        }
        resources {
            // 合并 Xposed 模块声明，避免 release 裁剪后模块入口失效
            merges += "META-INF/xposed/*"
            merges += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
            // 仅排除会引发打包冲突的签名/版本元数据，避免误伤 Compose 资源
            excludes += "META-INF/*.kotlin_module"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
        // versionCode 采用日期编码，已发布值只能递增；上限 2100000000 足够覆盖到 2099 年。
        disable += "HighAppVersionCode"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric 在高版本 JDK 下需要访问内部 API，参数只作用于测试 JVM。
        unitTests.all {
            // Robolectric sandboxes and native resources accumulate across test classes.
            // Recycle workers to let the complete suite finish under a bounded heap.
            it.forkEvery = 50
            it.maxHeapSize = "2g"
            it.jvmArgs(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/java.io=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.security=ALL-UNNAMED",
                "--add-opens=java.base/java.text=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
                "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
                "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
                "--enable-native-access=ALL-UNNAMED",
            )
        }
    }
}

val verifyRaTeXRuntime = tasks.register("verifyRaTeXRuntime") {
    group = "verification"
    description = "Verifies the RaTeX AAR resolved by each application variant."
}

androidComponents {
    onVariants { variant ->
        variant.hostTests.values.forEach { test ->
            test.sources.kotlin?.addStaticSourceDirectory(rootProject.file("test-support/notebook/kotlin").path)
            test.sources.kotlin?.addStaticSourceDirectory(rootProject.file("test-support/provider-auth/kotlin").path)
        }
        val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val ratexRuntime = variant.runtimeConfiguration.incoming.artifactView {
            attributes.attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
            componentFilter { component ->
                component is ModuleComponentIdentifier &&
                    component.group == "io.github.erweixin" && component.module == "ratex-android"
            }
        }.files
        val verifyVariantRaTeX = registerAarSha256Check(
            "verify${variantName}RaTeXRuntime", ratexRuntime,
            "1b2b314e1c12b378a3ff1eeff788a4ef4afe94b744f862a3694783ab34cb2270",
        )
        verifyRaTeXRuntime.configure { dependsOn(verifyVariantRaTeX) }
        tasks.matching { it.name == "pre${variantName}Build" }.configureEach { dependsOn(verifyVariantRaTeX) }
        // 文件名只取 versionName：构建类型标记与 CI 构建元数据都由 versionNameSuffix 带出
        variant.outputs.forEach { output ->
            output.outputFileName.set(output.versionName.map { "Nexo-v$it.apk" })
        }
    }
}

dependencies {
    implementation(project(":kernel-api"))
    implementation(project(":application-api"))
    implementation(project(":run-metrics"))
    implementation(project(":metrics-store"))
    implementation(project(":media-store"))
    implementation(project(":core-store"))
    implementation(project(":agent-runtime-host"))
    implementation(project(":system-hooks"))
    implementation(project(":data-database"))
    implementation(project(":core-runtime"))
    implementation(project(":backup-store"))
    implementation(project(":agent-automation"))
    implementation(project(":ui-metrics"))
    implementation(project(":ui-settings"))
    implementation(project(":ui-browser"))
    implementation(project(":ui-foundation"))
    implementation(project(":ui-plugins"))
    implementation(project(":ui-chat"))
    implementation(project(":ui-markdown"))
    implementation(project(":ui-providers"))
    implementation(project(":ui-automation"))
    implementation(project(":ui-terminal"))
    implementation(project(":ui-capabilities"))
    implementation(project(":agent-memory"))
    implementation(project(":agent-voice"))
    implementation(project(":agent-voice-android"))
    implementation(project(":agent-workspace"))
    implementation(project(":agent-run"))
    implementation(project(":agent-approval"))
    implementation(project(":tool-permissions"))
    implementation(project(":agent-android"))
    implementation(project(":agent-browser"))
    implementation(project(":agent-model"))
    implementation(project(":agent-gateway"))
    implementation(project(":agent-workflow"))
    implementation(project(":agent-subagent"))
    implementation(project(":agent-local-model"))
    implementation(project(":agent-settings"))
    implementation(project(":agent-knowledge"))
    implementation(project(":agent-control"))
    implementation(project(":agent-meeting"))
    implementation(project(":agent-capability"))
    implementation(project(":agent-runtime-core"))
    implementation(project(":agent-skill"))
    implementation(project(":agent-plugin2"))
    implementation(project(":agent-a2a"))
    implementation(project(":agent-mcp"))
    implementation(project(":agent-device"))
    implementation(project(":agent-terminal"))
    implementation(project(":agent-web"))
    implementation(project(":agent-context"))
    implementation(project(":agent-connector"))
    implementation(project(":agent-accessibility"))
    implementation(project(":agent-network"))
    implementation(project(":agent-media"))
    implementation(project(":agent-projects"))
    implementation(project(":agent-roleplay"))
    implementation(project(":a2a-store"))
    implementation(project(":agent-phone"))
    implementation(project(":agent-cloud"))
    implementation(project(":agent-learning"))
    implementation(project(":agent-tasks"))
    implementation(project(":agent-virtualdisplay"))
    implementation(project(":agent-cli"))
    implementation(project(":plugin-runtime"))
    coreLibraryDesugaring(libs.desugar.jdk.libs.nio)
    implementation(libs.jsoup)
    implementation(libs.commons.compress)
    implementation(libs.xz)
    compileOnly(libs.libxposed.api)
    // UI 侧 RemotePreferences 写入桥：通过 XposedService 将配置提交到 LSPosed 数据库；
    // Hook 侧用 XposedInterface.getRemotePreferences 读取当前进程持有的配置缓存。
    implementation(libs.libxposed.service)
    implementation(libs.miuix.ui)
    implementation(libs.miuix.material)
    implementation(libs.miuix.blur)
    implementation(libs.miuix.nav)
    implementation(libs.miuix.preference)
    implementation(libs.androidx.navigationevent)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.activity.compose)
    implementation(libs.androidx.core)
    implementation(libs.androidx.webkit)
    // 只使用 GFM 解析器；聊天渲染层由 ui/markdown 自建，按块冻结并接入逐字显现。
    implementation(libs.intellij.markdown)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui.compose)
    // Native SVG drawing and RaTeX layout rendered on Canvas; no per-message WebView.
    implementation("com.caverock:androidsvg-aar:1.4")
    implementation(libs.ratex.android)
    implementation(libs.hidden.api.bypass)
    // Native QR capture/decoding; no Google services or additional browser engine.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.4")

    // DataStore：Provider / Model 结构化 JSON 与当前选中 ID 等键值
    implementation(libs.datastore.preferences)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.androidx.work.runtime)

    // Google LiteRT-LM for .litertlm. The separately vendored llama.cpp arm64 runtime handles
    // GGUF through a dedicated adapter and is never routed through LiteRT-LM.
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1")
    // Qualcomm dispatch is kept in the APK, while the licensed QNN runtime is installed on demand
    // into app storage. This keeps the LiteRT-LM/NPU ABI paired and avoids redistributing QNN.
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.3.2")

    // OkHttp：替代 HttpURLConnection，支持 SSE
    implementation(libs.okhttp)
    testImplementation(libs.nimbus.jose.jwt)
    implementation(libs.okhttp.sse)
    implementation(libs.conscrypt.android)

    // Kotlinx Serialization：Provider 设置与运行时配置 JSON
    implementation(libs.kotlinx.serialization.json)

    // Coroutines：显式引入，避免依赖传递版本不确定
    implementation(libs.kotlinx.coroutines.android)
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    // Bundled offline Chinese+Latin OCR (zero Play Services / zero cloud dependency).
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.sun.mail:android-mail:1.6.8")
    implementation("com.sun.mail:android-activation:1.6.8")
    implementation(libs.kotlinx.collections.immutable)

    testImplementation(libs.libxposed.api)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.conscrypt.openjdk.uber)
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}

// AGP 9.4 fingerprints merged host-test assets by contents. Catalog paths are part
// of the AssetManager contract, including renames that keep the exact same bytes.
tasks.matching { it.name.startsWith("package") && it.name.endsWith("UnitTestForUnitTest") }.configureEach {
    inputs.dir(layout.projectDirectory.dir("src/main/assets/catalog"))
        .withPropertyName("catalogAssetPaths")
        .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
}

val sherpaVerifiedArtifact = configurations.detachedConfiguration(
    dependencies.create("com.k2fsa.sherpa:sherpa-onnx:2.0.4@aar"),
)
val verifySherpaRuntime = registerAarSha256Check(
    "verifySherpaRuntime", sherpaVerifiedArtifact,
    "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc",
)
tasks.named("preBuild") { dependsOn(verifySherpaRuntime) }

fun registerAarSha256Check(taskName: String, artifactFiles: FileCollection, expected: String) =
    tasks.register(taskName) {
        group = "verification"
        inputs.files(artifactFiles)
        inputs.property("expectedSha256", expected)
        doLast {
            // Read through task inputs so the action does not capture a Gradle Configuration.
            val artifact = inputs.files.singleFile
            val digest = MessageDigest.getInstance("SHA-256")
            artifact.inputStream().buffered().use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            check(actual == expected) { "${artifact.name} SHA-256 mismatch: $actual" }
        }
    }

apply(from = rootProject.file("gradle/bundled-sqlite-tests.gradle.kts"))
