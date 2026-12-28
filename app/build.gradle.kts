import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.detekt)
}

// === Version from git (go-around pattern, aligns with ocdroid) ===
// No hand-maintained version fields. Both values derived from git at config time:
//   versionName = <nearest-tag>-<short-hash>[-dirty]  (leading "v" stripped)
//     → always carries the commit anchor. release.sh / release-check.sh override
//     only the tag portion via -PreleaseVersion=<tag>; the hash always reflects HEAD.
//   versionCode = versionCodeBase + git rev-list --count HEAD  (monotonic int,
//     auto-increments per commit; strictly greater than every previously built code —
//     so installable as upgrade).
// Do NOT hand-edit versionCode/versionName; tag a release via scripts/release.sh.
fun gitOut(vararg args: String): String = try {
    val proc = ProcessBuilder("git", *args)
        .directory(rootProject.projectDir)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    val out = proc.inputStream.bufferedReader().readText().trim()
    proc.waitFor()
    out
} catch (e: Exception) { "" }

val releaseVersionOverride = providers.gradleProperty("releaseVersion").orNull?.trim()?.orEmpty()
val gitVersionName: String = run {
    val nearestTag = gitOut("describe", "--tags", "--abbrev=0").removePrefix("v")
    val tagPart = releaseVersionOverride?.takeIf { it.isNotEmpty() } ?: nearestTag
    val shortHash = gitOut("rev-parse", "--short", "HEAD")
    val dirty = if (gitOut("status", "--porcelain").isEmpty()) "" else "-dirty"
    when {
        tagPart.isEmpty() && shortHash.isEmpty() -> "dev"
        tagPart.isEmpty() -> "$shortHash$dirty"
        else -> "$tagPart-$shortHash$dirty"
    }
}
// 历史重置偏移（只增不减）：公开仓库的历史从 1 个提交重新计数，而旧历史已发出的 versionCode 最大到
// 1303（v13.7.1，见 DECISIONS.md ADR-046）。每个新 code = 基线 + 新历史提交数，恒大于任何已安装版本，
// 因此新包始终可作为升级安装。调整基线只能调大。
val versionCodeBase = 1303
val gitVersionCode: Int = versionCodeBase +
    (gitOut("rev-list", "--count", "HEAD").toIntOrNull()?.coerceAtLeast(1) ?: 1)

android {
    namespace = "cn.vectory.syncplayer"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    signingConfigs {
        create("release") {
            val props = Properties()
            val propsFile = rootProject.file("local.properties")
            if (propsFile.exists()) {
                props.load(propsFile.inputStream())
            }
            storeFile = file(props.getProperty("release.storeFile", "release.keystore"))
            storePassword = props.getProperty("release.storePassword", "")
            keyAlias = props.getProperty("release.keyAlias", "release")
            keyPassword = props.getProperty("release.keyPassword", "")
        }
    }

    defaultConfig {
        applicationId = "cn.vectory.syncplayer"
        minSdk = 34
        targetSdk = 35
        versionCode = gitVersionCode
        versionName = gitVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Launcher icon label is the stable app name "Sync Player".
        // Full git-derived version (e.g. "12.0.3-ae7f0bb") is shown on the About screen via BuildConfig.VERSION_NAME.
        // Uses manifestPlaceholders (AGP 9.x disables resValue by default); AndroidManifest.xml
        // references ${appName} instead of @string/app_name.
        manifestPlaceholders["appName"] = "Sync Player"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "META-INF/LICENSE.md"
            excludes += "META-INF/LICENSE-notice.md"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric-backed Compose layout tests (createComposeRule on the unit
        // side) need real resources for stringResource + native graphics for
        // text measurement.
        unitTests.isIncludeAndroidResources = true

        // 单测 fork 出的 JVM 把 java.io.tmpdir 指到 build/test-tmp/<taskName>，不再用系统 /tmp：
        // /tmp 是容量有限的 tmpfs，被占满时依赖 tmpdir 的测试（如 SyncDownloadPipelineRealStorageTest）
        // 会因 ENOSPC 误报失败，而 build/ 随 clean 一起清理。任务执行前只创建、不清空该目录；
        // 每个测试类/用例在其下自行创建唯一子目录并负责清理。
        val testTmpRoot = layout.buildDirectory.get().asFile
        val mainSourceRoot = layout.projectDirectory.dir("src/main/java").asFile
        val mainKotlinSources = fileTree(mainSourceRoot) { include("**/*.kt") }
        val mainKotlinSourcesDigest = providers.provider {
            val digest = MessageDigest.getInstance("SHA-256")
            if (mainSourceRoot.isDirectory) {
                mainSourceRoot.walkTopDown()
                    .filter { it.isFile && it.extension == "kt" }
                    .sortedBy { it.relativeTo(mainSourceRoot).invariantSeparatorsPath }
                    .forEach { file ->
                        val rel = file.relativeTo(mainSourceRoot).invariantSeparatorsPath.toByteArray(Charsets.UTF_8)
                        val bytes = file.readBytes()
                        digest.update(rel.size.toString().toByteArray(Charsets.UTF_8))
                        digest.update(':'.code.toByte())
                        digest.update(rel)
                        digest.update('\n'.code.toByte())
                        digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
                        digest.update(':'.code.toByte())
                        digest.update(bytes)
                        digest.update('\n'.code.toByte())
                    }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        unitTests.all {
            val testTmpDir = testTmpRoot.resolve("test-tmp/${it.name}")
            it.systemProperty("java.io.tmpdir", testTmpDir.absolutePath)
            // 颜色守卫（ColorTokenGuardTest）按绝对路径找生产源码根，不依赖测试进程的工作目录。
            it.systemProperty("cn.vectory.syncplayer.mainSourceRoot", mainSourceRoot.absolutePath)
            // 颜色守卫读取 Kotlin 原文；用相对路径敏感的文件输入跟踪源码内容。
            it.inputs.files(mainKotlinSources)
                .withPropertyName("colorTokenGuardMainSources")
                .withPathSensitivity(PathSensitivity.RELATIVE)
            // Gradle FileTree/VFS 应用 Ant 默认排除（如 CVS/）；附加与守卫同源的 walkTopDown 摘要补齐全部 .kt 指纹。
            it.inputs.property("colorTokenGuardMainSourcesDigest", mainKotlinSourcesDigest)
            it.doFirst {
                check(testTmpDir.isDirectory || testTmpDir.mkdirs()) { "Cannot create test tmpdir: $testTmpDir" }
                check(testTmpDir.canWrite()) { "Test tmpdir is not writable: $testTmpDir" }
            }
        }
    }

    sourceSets {
        // Room exported schemas as androidTest assets — required by
        // MigrationTestHelper (createDatabase/runMigrationsAndValidate).
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
        getByName("test").resources.directories.add("schemas")
    }

    // Lint gate blocks on errors. Debt paid off in the CI scaffold round
    // (LocalContextGetResourceValueCall → stringResource, Range → getColumnIndexOrThrow,
    // UnsafeOptIn → @OptIn). warningsAsErrors=false keeps warnings informational
    // (aligns with ocdroid).
    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

// Only release APKs trade a little install-time work for smaller DEX entries.
// Keep debug packaging unchanged; the release keep check extracts DEX before inspection.
androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.dex.useLegacyPackaging.set(true)
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// detekt 静态扫描（门禁由 scripts/check.sh 调用 `./gradlew :app:detektDebug :app:detektDebugUnitTest`）。
// - 配置：config/detekt/detekt.yml（只写覆盖项，其余走 detekt 默认配置）
// - 基线：app/detekt-baseline-debug.xml（src/main）+ app/detekt-baseline-debugUnitTest.xml（src/test），只豁免存量债务；
//   新增违规必须失败。刷新：./gradlew :app:detektBaselineDebug :app:detektBaselineDebugUnitTest（评审 diff 后再提交，
//   禁止全库自动格式化）。不要提交 app/detekt-baseline.xml（plain 任务的 light 模式产物，见 detekt.yml 头部说明）。
// - 门禁用**带类型解析**的按编译目标任务（detektDebug = src/main，detektDebugUnitTest = src/test，不含 androidTest）：
//   LongParameterList、UnusedImport 等规则标注了 RequiresAnalysisApi，不带 classpath 的 `./gradlew detekt`
//   会把它们静默跳过，不能当门禁。插件会从 Kotlin 编译目标自动取 classpath / JDK，无需手工拼接。
detekt {
    toolVersion = libs.versions.detekt.get()
    config.setFrom(files("$rootDir/config/detekt/detekt.yml"))
    buildUponDefaultConfig = true
    parallel = true
    // 按编译目标任务的基线路径 = 该文件名 + 编译目标名（detekt-baseline-debug.xml / detekt-baseline-debugUnitTest.xml）
    baseline = file("$projectDir/detekt-baseline.xml")
}

// 报告落 app/build/reports/detekt/（html 供浏览，markdown 便于在编辑器/终端直接看）
tasks.withType<dev.detekt.gradle.Detekt>().configureEach {
    reports {
        html.required = true
        markdown.required = true
    }
}

// detektDebug / detektBaselineDebug 的类型解析 classpath 读取 KSP 产物（app/build/generated/ksp/debug/classes），但插件
// 没有声明这个任务依赖；Gradle 9 的任务校验会把它判成 "Property has implicit dependency" 并让 kspDebugKotlin 失败。
// *UnitTest 的同名任务同样缺依赖（classpath 含 generated/ksp/debugUnitTest/classes）：单独跑门禁不受影响（那次调用里
// 没有 kspDebugUnitTestKotlin），但 `compileDebugUnitTestKotlin` 与 `detektDebugUnitTest` 同一次调用就会校验失败。
listOf(
    "detektDebug" to "kspDebugKotlin",
    "detektBaselineDebug" to "kspDebugKotlin",
    "detektDebugUnitTest" to "kspDebugUnitTestKotlin",
    "detektBaselineDebugUnitTest" to "kspDebugUnitTestKotlin",
).forEach { (detektTask, kspTask) ->
    tasks.matching { it.name == detektTask }.configureEach { dependsOn(kspTask) }
}

dependencies {
    // AndroidX Core
    implementation(libs.core.ktx)

    // Lifecycle
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.process)

    // Activity
    implementation(libs.activity.compose)

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.foundation)
    debugImplementation(libs.compose.ui.tooling)

    // Navigation
    implementation(libs.navigation.compose)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    constraints {
        // Hilt 生成的 Java 代码由 javac 处理，元数据读取器需要支持当前 Kotlin 版本。
        annotationProcessor("org.jetbrains.kotlin:kotlin-metadata-jvm:${libs.versions.kotlin.get()}")
    }
    implementation(libs.hilt.navigation.compose)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Media3 / ExoPlayer
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.common)

    // SMB
    implementation(libs.jcifs.ng)

    // BouncyCastle (MD4 provider for jcifs-ng NTLM auth)
    implementation(libs.bouncycastle.provider)
    // bcutil 显式钉到同版本：sshj 传递引入 bcutil 1.84，与 bcprov 1.87 存在
    // 重复类（如 IANAObjectIdentifiers），release 变体 checkReleaseDuplicateClasses
    // 会失败——所有 BC 构件必须同版对齐。
    implementation(libs.bouncycastle.util)
    // bcpkix 同样钉到同版本（sshj 0.41.2 传递引入 1.84；与 bcutil 不同，它没有
    // 重复类——钉版本是为了三个 BC 构件保持单一版本）。对 sshj 二进制兼容：sshj
    // 只在加密 PEM/PuTTY 私钥路径用到 bcpkix，其引用的成员在 1.87 中签名未变。
    implementation(libs.bouncycastle.pkix)

    // SFTP
    implementation(libs.sshj)

    // Security (encrypted preferences)
    implementation(libs.security.crypto)

    // Coroutines
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    // DataStore
    implementation(libs.datastore.preferences)

    // Coil image loading (Compose integration)
    implementation(libs.coil.compose)

    // Biometric authentication for app lock
    implementation(libs.biometric)
    implementation(libs.appcompat)

    // EXIF metadata extraction for image files
    implementation(libs.exifinterface)

    // Unit Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.room.testing)
    // Compose layout tests on the JVM (Robolectric): real resources + native
    // graphics text metrics, so width assertions are meaningful.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)

    // Android Instrumentation Testing
    androidTestImplementation(libs.room.testing)

    // Android Instrumentation Testing
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.hilt.android.testing)
    kspAndroidTest(libs.hilt.compiler)
    androidTestImplementation(libs.mockk.android)

    // The ComponentActivity test manifest must be merged into the target debug APK,
    // not the separate instrumentation APK, so ActivityScenario launches in-app.
    debugImplementation(libs.compose.ui.test.manifest)
}
