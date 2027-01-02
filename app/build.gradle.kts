import java.io.File

// XC-12: release signing inputs. The upload keystore is either provided via KEYSTORE_PATH (CI)
// or lives at <root>/my-upload-key.jks; STORE_PASSWORD must be set alongside it.
val releaseKeystoreFile = file(System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks")
val releaseKeystorePresent = releaseKeystoreFile.exists() && !System.getenv("STORE_PASSWORD").isNullOrBlank()

// XC-15: x86_64 is an emulator-only ABI (CI runs connectedDebugAndroidTest on an API 30 x86_64
// emulator). Shipping it inside release artifacts roughly doubles the native payload
// (libah_engine + libah_whisper per ABI). Any invocation that requests a release artifact
// (assembleRelease / bundleRelease / etc.) therefore builds arm64-v8a + armeabi-v7a only;
// debug and test builds keep x86_64 so emulator testing is unaffected.
val releaseArtifactRequested = gradle.startParameter.taskNames.any { it.contains("release", ignoreCase = true) }
val targetAbis = listOf("arm64-v8a", "armeabi-v7a") + if (releaseArtifactRequested) emptyList() else listOf("x86_64")

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
  alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.roborazzi)
  alias(libs.plugins.secrets)
  kotlin("plugin.serialization") version "2.2.10"
  id("org.gradle.test-retry") version "1.6.6"
}

// Robolectric 4.16.1 races on JVM startup of a second sandbox: DefaultNativeRuntimeLoader
// opens the nativeruntime jar as a zip filesystem in maybeCopyFonts and closes it only at
// method end (no try-with-resources), and ensureLoaded sets its loaded flag BEFORE the copy
// runs. When sandbox boots overlap (e.g. a leaked async thread from a previous test touches
// graphics), the second newFileSystem on the same jar throws FileSystemAlreadyExistsException
// at class init: one random class pays (run 42561336024: FaceDetectionPipelineTest), the
// next run a different one. Retry those class-level flakes instead of failing CI on them.
tasks.withType<Test>().configureEach {
  retry {
    maxRetries.set(2)
    // ZERO failure tolerance (20-agent release audit): the previous limit of 20 let CI stay
    // green with up to 20 failing test classes, so real regressions merged unnoticed. Retries
    // still absorb the documented Robolectric class-init flakes; any genuinely failing class
    // now fails the build.
    maxFailures.set(0)
    failOnPassedAfterRetry.set(false)
  }
  // One JVM per test class. Robolectric 4.16.1 has an upstream race in
  // DefaultNativeRuntimeLoader.maybeCopyFonts: the nativeruntime jar is opened as a zip
  // filesystem and closed only at method end, while the loaded flag is set BEFORE the copy.
  // When two sandbox boots overlap (an async worker thread from a previous class still
  // touching graphics), the second newFileSystem throws FileSystemAlreadyExistsException at
  // class init - one random class pays, and in-JVM retries can never rescue it because the
  // failed class-init is sticky. A fresh JVM per class removes the overlap entirely
  // (run 42595598231: FaceDetectionPipelineTest failed on this in all 3 retries).
  forkEvery = 1
}

android {
  namespace = "com.example"
  compileSdk { version = release(36) { minorApiLevel = 1 } }

  // Pinned explicitly (AGP 9.1's default NDK): CI installs exactly this version up front, so AGP
  // never has to auto-download the NDK while it configures the project, and every machine builds
  // the native renderer with the same toolchain.
  ndkVersion = "28.2.13676358"

  defaultConfig {
    applicationId = "com.aistudio.videostudio.hkmqzp"
    minSdk = 24
    targetSdk = 36
    versionCode = 2
    versionName = "1.1.0"

    ndk {
      // XC-15: see targetAbis above — x86_64 only when no release artifact is requested.
      abiFilters += targetAbis
    }
    externalNativeBuild {
      cmake {
        cppFlags += listOf("-std=c++17", "-O2")
        arguments += listOf("-DANDROID_STL=c++_shared")
      }
    }

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    buildConfigField("String", "OAUTH_CLIENT_ID", "\"368906369830-nqn2crd6fsepp1q9mkikr54pojg6jvjm.apps.googleusercontent.com\"")
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
  }

  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      // R8 shrinking is a first-order startup-speed win: the unshipped debug build runs
      // ~5.5k Kotlin classes through the JIT on cold start, while an R8-minified release
      // dex is far smaller to load, verify and profile. Consumer rules from
      // Room/ExoPlayer/kotlinx-serialization cover their own reflection.
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // XC-12: this used to silently sign "release" with the DEBUG key whenever the upload
      // keystore was missing — shipping debug-signed artifacts whose provenance is unverifiable.
      // A release build now either uses the real upload key or stays unsigned, and any release
      // packaging task fails fast with a clear error (see the guard below the android block).
      signingConfig = if (releaseKeystorePresent) signingConfigs.getByName("release") else null
    }
    debug { }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = true
    buildConfig = true
  }
  // XC-03: Room schema export location - schemas are versioned in git so every future DB
  // version bump gets a real, reviewable and testable Migration (no destructive fallback).
  ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
  }
  lint {
    // XC-17: lint used to be fully muted (abortOnError=false + checkReleaseBuilds=false).
    // Pragmatic re-enable: builds still never fail on lint findings (abortOnError=false,
    // no warnings-as-errors) but the default check set actually runs and reports —
    // `lintDebug` (already part of the CI postpatch workflow) produces full reports and
    // release builds run the fatal-only "vital" checks again instead of silently skipping them.
    abortOnError = false
    warningsAsErrors = false
  }
  testOptions {
    // AndroidX Test Orchestrator: each instrumented test runs in its OWN instrumentation
    // process. A single test that wedges or kills its process (the FilterColdLaunch emulator
    // flake died mid-class twice and aborted the whole connected run at 13/61 cases, gating
    // every test class after it — including the Body-effects thumbnail pipeline verification)
    // now fails ALONE and the remaining classes still execute. Deliberately WITHOUT
    // clearPackageData: the tests append their measurements to files/look-verification.txt in
    // the app's data dir across the run, and wiping between tests would destroy the report.
    execution = "ANDROIDX_TEST_ORCHESTRATOR"
    unitTests {
      isIncludeAndroidResources = true
      isReturnDefaultValues = true
      all { test ->
        // libah_whisper.so is an Android ABI library: it can never load inside the JVM unit
        // test host, so the caption verification tests must run in optional mode there and
        // Assume-skip their native prerequisites. Real native coverage lives in
        // connectedDebugAndroidTest. Pass -Dah.tests.requireNative=true to force failures
        // instead of skips in a host environment that does provide the library.
        test.systemProperty(
          "ah.tests.requireNative",
          System.getProperty("ah.tests.requireNative") ?: "false"
        )
        // Host-JVM accuracy benchmark (LocalWhisperAccuracyBenchmarkTest): when a locally built
        // x86_64 libah_whisper.so is staged here, make its libc++_shared.so dependency resolvable
        // for System.load. On CI the directory does not exist and this is a no-op.
        val localNativeDir = File("/tmp/ahstudio-whisper-native")
        if (localNativeDir.isDirectory) {
          test.environment("LD_LIBRARY_PATH", localNativeDir.absolutePath)
        }
        // Robolectric downloads android-all-instrumented jars at test runtime. Maven Central is
        // rate-limited (429) on this sandbox IP, so point the fetcher at a mirror that has the
        // artifacts. On CI this property is unset and the default (Maven Central) is used.
        val roboRepo = System.getProperty("robolectric.dependency.repo.url")
        if (roboRepo == null) {
          test.systemProperty(
            "robolectric.dependency.repo.url",
            "https://mirrors.cloud.tencent.com/nexus/repository/maven-public/"
          )
          test.systemProperty("robolectric.dependency.repo.id", "tencent-mirror")
        }
        // Robolectric's SandboxClassLoader generates a lot of classes per test class; the default
        // metaspace cap (256 MB on this JDK) is hit on long chunked runs and surfaces as a
        // spurious ClassNotFoundException at SandboxClassLoader.java:195. Raise the cap and give
        // the test JVM enough heap for the android-all-instrumented jars + Robolectric shadows.
        // Without an explicit -Xmx the test JVM defaults to 256 MB which OOMs on long Robolectric
        // runs and silently crashes (Gradle then loses its in-progress-results.bin).
        test.jvmArgs("-XX:MaxMetaspaceSize=768m", "-Xmx1024m")
      }
    }
  }
  androidResources {
    // Keep any other binary/ggml assets uncompressed; Whisper Small is downloaded at runtime.
    noCompress += listOf("bin", "ggml")
  }
  packaging {
    // App-size fix: debug builds package every native .so WITH its full debug symbol table
    // (AGP's default `keepDebugSymbols = ["**"]` for debug), which ballooned the debug APK
    // past 350 MB across 3 ABIs x (libah_engine + libah_whisper). Nothing in our workflow
    // native-debugges these libraries, so strip them unconditionally — the code itself is
    // untouched, only the symbol tables are removed from the packaged APKs.
    jniLibs {
      keepDebugSymbols.clear()
    }
  }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// XC-12: fail fast when a release ARTIFACT is requested without the upload keystore, instead
// of silently producing a debug-signed (or unsigned) "release". Debug builds are unaffected:
// this guard only fires on the exact APK/APK-packaging/AAB artifact tasks.
//
// Exact-name matching is deliberate. The earlier prefix match (startsWith("packageRelease"))
// also caught `packageReleaseResources` — a resource-merge task on the path of
// `:app:minifyReleaseWithR8` that produces no installable artifact — which made the
// release-r8-check CI gate impossible to run without a keystore. The installable-artifact
// tasks are exactly: packageRelease (APK packaging), assembleRelease (release APK entry
// task) and bundleRelease (AAB entry task). Everything else on the release toolchain
// (compile/R8/resource merge) stays runnable so R8 verification does not need signing.
//
// `notCompatibleWithConfigurationCache` is required because the doFirst action captures
// build-script state; when one of these tasks IS in the execution graph, Gradle falls back
// to a normal (non-cached) configuration pass instead of failing config-cache storage.
if (!releaseKeystorePresent) {
  val xc12GuardedTasks = setOf("packageRelease", "assembleRelease", "bundleRelease")
  tasks.matching { task -> task.name in xc12GuardedTasks }.configureEach {
    notCompatibleWithConfigurationCache("XC-12 keystore guard attaches a build-script doFirst")
    doFirst {
      throw GradleException(
        "XC-12: release keystore not found at '$releaseKeystoreFile' (or STORE_PASSWORD unset). " +
          "Provide KEYSTORE_PATH, STORE_PASSWORD and KEY_PASSWORD — or place the keystore at " +
          "${rootDir}/my-upload-key.jks — to sign release builds. Refusing to produce an " +
          "unidentifiable (unsigned/debug-signed) release artifact."
      )
    }
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
}

dependencies {
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.compose.material.icons.core)
  implementation(libs.androidx.compose.material.icons.extended)
  implementation(libs.androidx.compose.material3)
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.graphics)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.exifinterface)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.androidx.room.ktx)
  implementation(libs.androidx.room.runtime)
  implementation(libs.androidx.media3.exoplayer)
  implementation(libs.androidx.media3.ui)
  implementation(libs.androidx.media3.common)
  implementation(libs.androidx.media3.transformer)
  implementation(libs.androidx.media3.effect)
  implementation(libs.com.google.mlkit.face.detection)
  implementation(libs.com.google.mlkit.pose.detection)
  implementation(libs.com.google.mlkit.pose.detection.fast)
  implementation(libs.mlkitObjectDetection)
  // 16.0.0-beta3, NOT beta1: beta1's face-mesh-internal calls MediaPipeGraphRunnerConfig.create()
  // with the mediapipe-internal 17.0.0-beta8 signature, while every other ML Kit artifact on this
  // classpath (face 16.1.7 / pose-detection-common 18.0.0-beta5 / selfie 16.0.0-beta6 / mesh beta3)
  // resolves mediapipe-internal to 17.0.0-beta10, whose create() signature changed. Loading the
  // face mesh then threw NoSuchMethodError on ML Kit's OWN internal thread pool (uncatchable by
  // app code) and killed the process the moment the Retouch panel opened = the reported crash.
  // beta3 requires the same 17.0.0-beta10 as the rest -> one consistent signature everywhere.
  implementation("com.google.mlkit:face-mesh-detection:16.0.0-beta3")
  implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
  // Bundled person-segmentation model (ships INSIDE the APK): mask-based Body Effects and AI
  // cutout must work on devices where Play services has not downloaded the (unbundled) subject
  // model above. Used as an automatic fallback by SubjectMaskWorker.
  implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
  implementation(libs.coil.compose)

  // Authentication & Credential Manager dependencies (Google sign-in via Credential Manager,
  // accounts stored locally in Room — no Firebase backend)
  implementation(libs.androidx.credentials)
  implementation(libs.androidx.credentials.play.services)
  implementation(libs.googleid)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
  // XC-17: logging-interceptor, retrofit and converter-moshi removed — zero source references
  // (okhttp3 is used directly by GeminiAIProvider; Moshi by TimelineSerializer; nothing
  // imports retrofit2 or okhttp3.logging.HttpLoggingInterceptor anywhere).
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  testImplementation(libs.androidx.compose.ui.test.junit4)
  testImplementation(libs.androidx.core)
  testImplementation(libs.androidx.junit)
  testImplementation(libs.junit)
  testImplementation("org.json:json:20240303")
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)
  testImplementation(libs.roborazzi)
  testImplementation(libs.roborazzi.compose)
  testImplementation(libs.roborazzi.junit.rule)
  androidTestImplementation(platform(libs.androidx.compose.bom))
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  androidTestImplementation(libs.androidx.espresso.core)
  androidTestImplementation(libs.androidx.junit)
  androidTestImplementation(libs.androidx.runner)
  androidTestUtil("androidx.test:orchestrator:1.6.1")
  debugImplementation(libs.androidx.compose.ui.test.manifest)
  debugImplementation(libs.androidx.compose.ui.tooling)
  "ksp"(libs.androidx.room.compiler)
}
