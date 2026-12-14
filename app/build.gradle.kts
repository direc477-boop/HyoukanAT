import mihon.buildlogic.Config
import mihon.buildlogic.getBuildTime
import mihon.buildlogic.getCommitCount
import mihon.buildlogic.getGitSha

plugins {
    id("mihon.android.application")
    id("mihon.android.application.compose")

    kotlin("plugin.parcelize")
    kotlin("plugin.serialization")
    alias(libs.plugins.aboutLibraries)
    alias(libs.plugins.metro)
}

if (Config.includeTelemetry) {
    pluginManager.apply {
        apply(libs.plugins.google.services.get().pluginId)
        apply(libs.plugins.firebase.crashlytics.get().pluginId)
    }
}

android {
    namespace = "eu.kanade.tachiyomi"
    testBuildType = providers.gradleProperty("testBuildType").getOrElse("debug")

    defaultConfig {
        applicationId = "app.houri"

        // These need to be updated for every new release that should be automatically pushed
        versionCode = 218
        versionName = "1.25.3"

        val useLastCommitTime = !(providers.gradleProperty("useLiveBuildTime").orNull?.toBoolean() ?: false)
        buildConfigField("String", "COMMIT_COUNT", "\"${getCommitCount()}\"")
        buildConfigField("String", "COMMIT_SHA", "\"${getGitSha()}\"")
        buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLastCommitTime = useLastCommitTime)}\"")
        buildConfigField("boolean", "TELEMETRY_INCLUDED", "${Config.includeTelemetry}")
        buildConfigField("boolean", "UPDATER_ENABLED", "${Config.enableUpdater}")
        // TachiyomiAT: Enable staged Paddle OCR batching across all build types (debug, preview, release, benchmark).
        buildConfigField("boolean", "PADDLE_BATCHING_STAGED", "true")
        buildConfigField("int", "PADDLE_BATCHING_REQUESTED_BATCH", "4")
        // KMK --> Overridable with -PmalClientId=..., so a fork can authenticate with its own
        // MyAnimeList application instead of the bundled one (issue #72).
        buildConfigField("String", "MAL_CLIENT_ID", "\"${Config.malClientId}\"")
        buildConfigField("String", "GOOGLE_DRIVE_REDIRECT", "\"${Config.googleDriveRedirect}\"")
        // KMK <--

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    androidResources {
        noCompress += listOf("tflite", "gz")
        val excludeModels = providers.gradleProperty("models.exclude").orNull?.toBoolean()
            ?: providers.gradleProperty("models.skip").orNull?.toBoolean()
            ?: false
        if (excludeModels) {
            ignoreAssetsPattern = "models:!.svn:!.git:.*:!CVS"
        }
    }

    buildTypes {
        val debug by getting {
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-${getCommitCount()}"
            isPseudoLocalesEnabled = true
        }
        val release by getting {
            isMinifyEnabled = Config.enableCodeShrink
            isShrinkResources = Config.enableCodeShrink

            proguardFiles("proguard-android-optimize.txt", "proguard-rules.pro")

            buildConfigField("String", "BUILD_TIME", "\"${getBuildTime(useLastCommitTime = true)}\"")
        }

        val commonMatchingFallbacks = listOf(release.name)

        create("releaseTest") {
            initWith(release)

            applicationIdSuffix = ".rt"
            isMinifyEnabled = false
            isShrinkResources = false

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("foss") {
            initWith(release)

            applicationIdSuffix = ".foss"

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
        create("preview") {
            initWith(release)

            applicationIdSuffix = ".beta"

            versionNameSuffix = debug.versionNameSuffix
            signingConfig = debug.signingConfig

            if (providers.gradleProperty("testBuildType").orNull == "preview") {
                proguardFile("proguard-preview-androidtest.pro")
            }

            matchingFallbacks.addAll(commonMatchingFallbacks)

            buildConfigField(
                "String",
                "BUILD_TIME",
                "\"${getBuildTime(useLastCommitTime = !(providers.gradleProperty("useLiveBuildTime").orNull?.toBoolean() ?: false))}\"",
            )
        }
        create("benchmark") {
            initWith(release)

            isDebuggable = false
            isProfileable = true
            versionNameSuffix = "${debug.versionNameSuffix}-benchmark"
            applicationIdSuffix = ".benchmark"

            signingConfig = debug.signingConfig

            matchingFallbacks.addAll(commonMatchingFallbacks)
        }
    }

    sourceSets {
        getByName("preview").res.srcDirs("src/beta/res")
        getByName("benchmark").res.srcDirs("src/debug/res")
    }

    splits {
        abi {
            isEnable = true
            // Universal APK packages all 4 ABIs (≈120MB native libs) and, with legacy packaging,
            // compresses them serially — hangs at 99% for 40m+ (packageMtl/NomtlDebug). Debug
            // install uses per-ABI splits; release universal is produced via bundle if needed.
            isUniversalApk = false
            reset()
            val requestedAbis = providers.gradleProperty("abi").orNull
                ?.split(",")
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                .orEmpty()
            if (requestedAbis.isNotEmpty()) {
                include(*requestedAbis.toTypedArray())
            } else {
                include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            }
        }
    }

    androidResources {
        if (providers.gradleProperty("includeFumeto").orNull?.toBoolean() != true) {
            ignoreAssetsPatterns += "fumeto"
        }
    }

    packaging {
        dex {
            useLegacyPackaging = false
        }
        jniLibs {
            // TachiyomiAT: Qualcomm QNN HTP loads .so skels from nativeLibraryDir on disk.
            useLegacyPackaging = true
            keepDebugSymbols += listOf(
                "libandroidx.graphics.path",
                "libarchive-jni",
                "libconscrypt_jni",
                "libimagedecoder",
                "libquickjs",
                "libsqlite3x",
            )
                .map { "**/$it.so" }
            pickFirsts += setOf(
                "**/libQnnHtp.so",
                "**/libQnnHtpPrepare.so",
                "**/libQnnSystem.so",
                "**/libQnnGpu.so",
                "**/libQnnDsp.so",
                "**/libQnnHtpV*Stub.so",
                "**/libQnnHtpV*Skel.so",
            )
        }
        resources {
            excludes += setOf(
                "kotlin-tooling-metadata.json",
                "LICENSE.txt",
                "META-INF/**/*.properties",
                "META-INF/**/LICENSE.txt",
                "META-INF/*.properties",
                "META-INF/*.version",
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/NOTICE",
                "META-INF/README.md",
                // webgpu + brotli + yuku bring duplicate AL2.0 / LGPL files that trip IncrementalSplitter
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.kotlin_module",
                "META-INF/com/android/build/gradle/aar-metadata.properties",
                "assets/models/ocr/paddle-v6-small/inference.json",
            )
            // pickFirst for any remaining duplicates (IncrementalSplitter otherwise fails without legacy mode)
            pickFirsts += setOf(
                "**/libc++_shared.so",
                "**/libwebgpu.so",
                "**/libjxl.so",
                "**/*.so",
                "META-INF/**",
            )
        }
    }

    dependenciesInfo {
        includeInApk = Config.includeDependencyInfo
        includeInBundle = Config.includeDependencyInfo
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        aidl = true

        // Disable some unused things
        renderScript = false
        shaders = false
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.animation.graphics.ExperimentalAnimationGraphicsApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=coil3.annotation.ExperimentalCoilApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
            "-opt-in=kotlinx.coroutines.InternalCoroutinesApi",
            "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
        )
    }
}

// KMK -->
// MaterialKolor 5.x transitively requires JetBrains Compose Material3
// 1.11.0-alphas, which resolve to androidx.compose.material3 1.5.0-alphas and
// override the Compose BOM through highest-version-wins. Those alphas are not
// binary compatible with the BOM's foundation build (AbstractMethodError on
// CustomStyle.applyStyle inside TextFieldDefaults), crashing minified builds
// on any screen with a text field. Force the BOM-tested pairing until
// MaterialKolor aligns with stable androidx material3 again.
configurations.all {
    resolutionStrategy {
        force("androidx.compose.material3:material3:1.4.0")
        force("androidx.compose.material3:material3-android:1.4.0")
        force("com.qualcomm.qti:qnn-runtime:2.52.0")
    }
    // KMK --> One image decoder in this APK. The old com.github.tachiyomiorg decoder arrives
    // transitively (the subsampling view depends on it, among others) and its libimagedecoder.so
    // is the same soname as upstream's ca.mpreg one, so mergeNativeLibs fails. Excluded centrally
    // so a future dependency cannot reintroduce it by accident.
    exclude(group = "com.github.tachiyomiorg", module = "image-decoder")
}
// KMK <--

dependencies {
    implementation(projects.i18n)
    implementation(projects.i18nAt)
    // KMK -->
    implementation(projects.i18nKmk)
    // KMK <--
    // SY -->
    implementation(projects.i18nSy)
    // SY <--
    implementation(projects.core.archive)
    implementation(projects.core.common)
    implementation(projects.core.concurrency)
    implementation(projects.coreMetadata)
    implementation(projects.sourceApi)
    implementation(projects.sourceLocal)
    implementation(projects.data)
    implementation(projects.domain)
    implementation(projects.presentationCore)
    implementation(projects.presentationWidget)
    implementation(projects.telemetry)

    // TachiyomiAT
    implementation(libs.mlkit.text)
    implementation(libs.mlkit.text.japanese)
    implementation(libs.mlkit.text.korean)
    implementation(libs.mlkit.text.chinese)
    implementation(libs.mlkit.text.translate)
    implementation(libs.onnxruntime.android)
    implementation(libs.litert)
    implementation(libs.litert.gpu)
    implementation(libs.litert.npu.qualcomm)
    implementation(libs.litert.npu.mediatek)
    implementation(libs.qnn.runtime)
    implementation(libs.jtokkit)
    implementation(libs.opencv)

    // Compose
    implementation(compose.activity)
    implementation(compose.foundation)
    implementation(compose.material3.core)
    implementation(compose.material.icons)
    implementation(compose.animation)
    implementation(compose.animation.graphics)
    debugImplementation(compose.ui.tooling)
    implementation(compose.ui.tooling.preview)
    implementation(compose.ui.util)

    implementation(androidx.interpolator)

    implementation(androidx.paging.runtime)
    implementation(androidx.paging.compose)

    implementation(libs.bundles.sqlite)
    // SY -->
    implementation(sylibs.sqlcipher)
    // SY <--

    implementation(kotlinx.reflect)
    implementation(kotlinx.immutables)

    implementation(platform(kotlinx.coroutines.bom))
    implementation(kotlinx.bundles.coroutines)

    // AndroidX libraries
    implementation(androidx.annotation)
    implementation(androidx.appcompat)
    implementation(androidx.biometricktx)
    implementation(androidx.constraintlayout)
    implementation(androidx.corektx)
    implementation(androidx.splashscreen)
    implementation(androidx.recyclerview)
    implementation(androidx.viewpager)
    implementation(androidx.profileinstaller)

    implementation(androidx.bundles.lifecycle)

    // Job scheduling
    implementation(androidx.workmanager)

    // RxJava
    implementation(libs.rxjava)

    // Networking
    implementation(libs.bundles.okhttp)
    implementation(libs.okio)
    implementation(libs.conscrypt.android) // TLS 1.3 support for Android < 10

    // Data serialization (JSON, protobuf, xml)
    implementation(kotlinx.bundles.serialization)

    // HTML parser
    implementation(libs.jsoup)

    // Disk
    implementation(libs.disklrucache)
    implementation(libs.unifile)

    // Preferences
    implementation(libs.preferencektx)

    // Dependency injection
    implementation(libs.injekt)
    implementation(projects.core.metro)
    implementation(libs.metro.runtime)
    implementation(libs.metrox.viewmodel)
    implementation(libs.metrox.viewmodel.compose)

    // Image loading
    implementation(platform(libs.coil.bom))
    implementation(libs.bundles.coil)
    implementation(libs.subsamplingscaleimageview) {
        // KMK --> Its transitive com.github.tachiyomiorg:image-decoder is gone from this app: that
        // AAR ships libimagedecoder.so, the same soname as upstream's ca.mpreg decoder, and two
        // copies fail mergeNativeLibs. The library itself decodes through BitmapRegionDecoder.
        exclude(module = "image-decoder")
    }

    // Mihon -->
    implementation("ca.mpreg:webgpuviewer:0.0.0")
    implementation("androidx.webgpu:webgpu:1.0.0-dev05")
    implementation(libs.imagedecoder)
    implementation(libs.kim)
    // Mihon <--

    // UI libraries
    implementation(libs.material)
    implementation(libs.flexibleAdapter)
    implementation(libs.photoview)
    implementation(libs.directionalviewpager) {
        exclude(group = "androidx.viewpager", module = "viewpager")
    }
    implementation(libs.richeditor.compose)
    implementation(libs.aboutLibraries.compose)
    implementation(projects.core.navigation)
    implementation(projects.core.viewmodel)
    implementation(androidx.bundles.navigation3)
    implementation(androidx.lifecycle.viewmodelNavigation3)
    implementation(libs.compose.materialmotion)
    implementation(libs.swipe)
    implementation(libs.compose.webview)
    implementation(libs.compose.grid)
    implementation(libs.reorderable)
    implementation(libs.bundles.markdown)
    implementation(libs.materialKolor)

    // KMK -->
    implementation(libs.palette.ktx)
    implementation(libs.haze)
    implementation(compose.colorpicker)
    implementation(projects.flagkit)
    // KMK <--

    // Logging
    implementation(libs.timber)
    implementation(libs.logcat)

    // Shizuku
    implementation(libs.bundles.shizuku)

    // String similarity
    implementation(libs.stringSimilarity)

    // Tests
    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)
    androidTestImplementation(androidx.test.ext)
    androidTestImplementation("androidx.test:runner:1.6.2")

    // For detecting memory leaks; see https://square.github.io/leakcanary/
    // debugImplementation(libs.leakcanary.android)
    implementation(libs.leakcanary.plumber)

    testImplementation(kotlinx.coroutines.test)

    // SY -->
    // Better logging (EH)
    implementation(sylibs.xlog)

    // RatingBar (SY)
    implementation(sylibs.ratingbar)
    implementation(sylibs.composeRatingbar)

    // Google drive
    implementation(sylibs.google.api.services.drive)

    // ZXing Android Embedded
    implementation(sylibs.zxing.android.embedded)
}

val fetchModels by tasks.registering {
    group = "build setup"
    description = "Provisions or verifies every model asset in scripts/models.manifest."
    doLast {
        val script = rootProject.file("scripts/fetch_models.py")
        val interpreters = if (org.gradle.internal.os.OperatingSystem.current().isWindows) {
            listOf(listOf("uv", "run", "--python", "3.12", "python"), listOf("py", "-3"), listOf("python"), listOf("python3"))
        } else {
            listOf(listOf("python3"), listOf("python"))
        }
        val python = interpreters.firstOrNull { interpreter ->
            runCatching {
                providers.exec {
                    commandLine(interpreter + "--version")
                    isIgnoreExitValue = true
                }.result.get().exitValue == 0
            }.getOrDefault(false)
        } ?: throw GradleException(
            "Model provisioning needs Python 3 (or uv). Install it, then retry the APK build.",
        )
        val verifyOnly = providers.gradleProperty("models.skip").orNull
            ?.let { it.isEmpty() || it.toBoolean() }
            ?: false
        val skipLocalOnly = providers.gradleProperty("models.skipLocalOnly").orNull
            ?.let { it.isEmpty() || it.toBoolean() }
            ?: false
        val includeFumeto = providers.gradleProperty("includeFumeto").orNull?.toBoolean() == true
        val args = mutableListOf(script.absolutePath)
        if (verifyOnly) args += "--verify-only"
        if (skipLocalOnly) args += "--skip-local-only"
        if (!includeFumeto) args += listOf("--exclude-group", "fumeto")
        val execOutput = providers.exec {
            commandLine(python + args)
            workingDir(rootDir)
            isIgnoreExitValue = true
        }
        val exitValue = execOutput.result.get().exitValue
        val stdOut = execOutput.standardOutput.asText.get().trim()
        val stdErr = execOutput.standardError.asText.get().trim()
        if (stdOut.isNotEmpty()) logger.lifecycle(stdOut)
        if (stdErr.isNotEmpty()) logger.error(stdErr)
        if (exitValue != 0) {
            throw GradleException("fetch_models.py exited with code $exitValue\n$stdErr")
        }
    }
    onlyIf { providers.gradleProperty("models.exclude").orNull?.toBoolean() != true }
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(fetchModels)
    }
}

tasks.withType<Test>().configureEach {
    systemProperty(
        "translation.boundary.srcMainJava",
        project.layout.projectDirectory.dir("src/main/java").asFile.absolutePath,
    )
}

buildscript {
    dependencies {
        classpath(kotlinx.gradle)
    }
}
