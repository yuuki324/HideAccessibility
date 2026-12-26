// AGP 9.x has Kotlin support built in, so `org.jetbrains.kotlin.android` is intentionally
// NOT applied here — AGP 9 fails the build if it is:
//   "The 'org.jetbrains.kotlin.android' plugin is no longer required for Kotlin support
//    since AGP 9.0."
plugins {
    alias(libs.plugins.android.application)
}

// Version comes from git instead of being typed by hand, so a release cannot be tagged
// v1.1.0 while the APK still reports 1.0.0:
//
//   versionName = nearest tag ("v1.0.0" -> "1.0.0"); a commit past the tag appends the
//                 describe suffix, e.g. "1.0.0-3-gabc1234"
//   versionCode = number of commits in the branch -- monotonic as long as history is not
//                 rewritten, and always increasing between releases
//
// Both fall back to a fixed value when git is unavailable (source archive, CI checkout
// without tags). Override either with -Phideaccessibility.versionName=... / .versionCode=...
fun gitOutput(vararg args: String): String? = try {
    val process = ProcessBuilder(listOf("git") + args)
        .redirectErrorStream(true)
        .start()
    val text = process.inputStream.bufferedReader().use { it.readText() }.trim()
    process.waitFor()
    text.ifBlank { null }
} catch (_: Exception) {
    null
}

// `git describe --tags --always` returns the bare commit hash when no tag is reachable in
// the history it can see -- exactly what a default `actions/checkout` shallow clone looks
// like. A hash is not a version, so that case falls back to the default rather than
// shipping "56e1b87" as the version name. The workflows now fetch full history and tags
// (fetch-depth: 0, fetch-tags: true), so this is a backstop, not the primary fix.
val describeOutput = gitOutput("describe", "--tags", "--always")
val describeIsCommitHash = describeOutput?.matches(Regex("^[0-9a-f]{7,40}(-dirty)?$")) == true

val gitVersionName: String = providers.gradleProperty("hideaccessibility.versionName").orNull
    ?: describeOutput
        ?.removePrefix("v")
        ?.takeIf { it.isNotBlank() && !describeIsCommitHash }
    ?: "1.0.0"

val gitVersionCode: Int = providers.gradleProperty("hideaccessibility.versionCode").orNull?.toIntOrNull()
    ?: gitOutput("rev-list", "--count", "HEAD")?.toIntOrNull()
    ?: 1

android {
    namespace = "app.hide.accessibility"

    // libxposed 102.0.0 declares minCompileSdk=37 in its AAR metadata, so compiling
    // against anything lower fails in :app:checkReleaseAarMetadata.
    compileSdk = 37

    defaultConfig {
        applicationId = "app.hide.accessibility"
        minSdk = 27

        // targetSdk stays at 34 on purpose: it opts the app into new runtime behaviour and
        // affects how it is treated on newer devices. The module only runs inside
        // system_server and its UI is plain framework views, so raising compileSdk alone is
        // enough to satisfy the dependency.
        targetSdk = 34
        versionCode = gitVersionCode
        versionName = gitVersionName

        // API 102 module metadata lives in app/src/main/resources/META-INF/xposed/
        // (java_init.list, module.prop, scope.list) and is packaged as-is.
    }

    // Release signing is deliberately optional and keeps the keystore OUT of the repository:
    // the Android debug key is public (its password is literally "android"), so anyone who
    // has it can publish an update that installs over yours.
    //
    // Local machine (put these three lines in ~/.gradle/gradle.properties, never in git):
    //     hideaccessibility.storeFile=/absolute/path/to/hideaccessibility-release.jks
    //     hideaccessibility.storePassword=<your password>
    //     hideaccessibility.keyAlias=hideaccessibility
    //
    // `file(...)` resolves a relative path against the app module directory, so a keystore
    // sitting next to the project folder can also be given as ../hideaccessibility-release.jks
    //
    // With them present, `assembleRelease` produces a properly signed APK. Without them --
    // e.g. on CI, which holds no secrets -- the release build is simply left unsigned, so
    // the task still succeeds for build verification. An unsigned APK cannot be installed;
    // that is intentional, so a test artifact is never mistaken for a release.
    val releaseKeystore = providers.gradleProperty("hideaccessibility.storeFile").orNull
    val releaseKeystoreFile = releaseKeystore?.let { file(it) }
    if (releaseKeystoreFile != null && releaseKeystoreFile.exists()) {
        signingConfigs {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = providers.gradleProperty("hideaccessibility.storePassword").orNull
                keyAlias = providers.gradleProperty("hideaccessibility.keyAlias").orNull
                keyPassword = providers.gradleProperty("hideaccessibility.storePassword").orNull
            }
        }
    }

    buildTypes {
        release {
            // 开启 R8 全量代码优化、混淆与无用资源压缩：
            // 1. 剔除未使用的 kotlin-stdlib 与元数据，大幅降低 APK 体积及 LSPosed SharedMemory 常驻内存占用；
            // 2. 执行方法内联、常量传播与去虚化，降低 system_server 热路径开销；
            // 3. 混淆内部钩子类名并通过 -adaptresourcefilecontents 同步改写 java_init.list，收敛静态特征。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed only when the keystore above is configured.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/*.version",
            "META-INF/version-control-info.textproto",
            "kotlin/**",
            "kotlin-tooling-metadata.json",
            "DebugProbesKt.bin",
        )
    }
}

// No top-level `kotlin { }` block: that extension belongs to the Kotlin Gradle Plugin
// (KGP), and under AGP 9 the project does not apply KGP at all. Kotlin compilation is
// configured through AGP's built-in support instead.

dependencies {
    // compileOnly, NOT implementation: the framework injects the libxposed API classes into
    // the module's class loader at runtime. If they are packaged into the APK, LSPosed
    // refuses to load the module outright:
    //
    //     E/LSPosedFramework: The Xposed API classes are compiled into the module's APK
    //     E/LSPosedFramework:   Cannot load module: app.hide.accessibility
    //     E/LSPosedFramework:   This may cause strange issues and must be fixed by the module developer.
    //
    // The failure is silent from the UI's point of view -- the module looks enabled, but
    // nothing is ever hooked.
    compileOnly(libs.libxposed.api)

    // The service side is different: XposedProvider is declared in the manifest and
    // XposedServiceHelper runs in the module's own process (see utils/Activation.kt), so
    // these classes must be present in the APK.
    implementation(libs.libxposed.service)
}
