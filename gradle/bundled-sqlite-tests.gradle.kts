// AndroidX's AAR contains Android ELF binaries. Robolectric requires the matching host JNI.
val sqliteVersion = extensions.getByType<VersionCatalogsExtension>().named("libs")
    .findVersion("sqliteBundled").get().requiredVersion
val hostSqlite = configurations.create("bundledSqliteHost") { isTransitive = false }
dependencies.add(hostSqlite.name, "androidx.sqlite:sqlite-bundled-jvm:$sqliteVersion@jar")
// Each Robolectric SDK owns a classloader. A fixed DLL path can only be loaded once per JVM.
// Prefer the version-matched JVM artifact for host tests only. Its loader extracts a fresh
// native library for each sandbox. Android packaging still resolves the Android AAR.
afterEvaluate {
    tasks.withType<Test>().configureEach {
        classpath = files(hostSqlite) + classpath
    }
}
