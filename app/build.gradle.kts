import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

object BundledWhisperModelSpec {
  const val MODEL_FILE_NAME = "ggml-tiny-q5_1.bin"
  const val RELATIVE_ASSET_PATH = "captions/models/$MODEL_FILE_NAME"
  const val EXPECTED_BYTES = 32_152_673L
  const val EXPECTED_SHA256 = "798b1aa609b93763b7bcffec46b1ecad4fb87a0bcc2a4f0934554476b9207d9e"
  const val MIN_MULTILINGUAL_VOCAB = 51_865

  fun sha256Hex(file: java.io.File): String {
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(64 * 1024)
    file.inputStream().buffered().use { input ->
      while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        md.update(buf, 0, n)
      }
    }
    return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
  }

  fun validateMultilingualGgmlModel(
    file: java.io.File,
    expectedSha256: String = EXPECTED_SHA256,
    expectedBytes: Long = EXPECTED_BYTES
  ): String? {
    if (!file.isFile) {
      return "Missing multilingual Whisper GGML model at ${file.absolutePath}"
    }
    if (expectedBytes > 0L && file.length() != expectedBytes) {
      return "Whisper model ${file.name} size mismatch: expected $expectedBytes bytes, got ${file.length()} bytes"
    }
    if (file.length() < 10_000_000L) {
      return "Whisper model ${file.name} is truncated (${file.length()} bytes < 10 MB)"
    }
    val header = ByteArray(48)
    val read = file.inputStream().use { it.read(header) }
    if (read < 48) {
      return "Whisper model ${file.name} header is truncated ($read bytes)"
    }
    val bb = ByteBuffer.wrap(header, 0, 48).order(ByteOrder.LITTLE_ENDIAN)
    val magic = bb.int
    val nVocab = bb.int
    if (magic != 0x67676d6c) {
      return "Whisper model ${file.name} has invalid GGML magic 0x${Integer.toHexString(magic)} (expected 0x67676d6c)"
    }
    if (nVocab < MIN_MULTILINGUAL_VOCAB) {
      return "Whisper model ${file.name} is NOT multilingual (n_vocab=$nVocab; expected >= $MIN_MULTILINGUAL_VOCAB)"
    }
    if (expectedSha256.isNotBlank()) {
      val actualSha = sha256Hex(file)
      if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
        return "Whisper model ${file.name} SHA-256 mismatch: expected $expectedSha256, got $actualSha"
      }
    }
    return null
  }
}

abstract class FetchWhisperModelTask : DefaultTask() {
  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @get:Internal
  abstract val cacheFile: RegularFileProperty

  @get:Internal
  abstract val manualModelDir: DirectoryProperty

  @get:Input
  abstract val skipDownload: Property<Boolean>

  @get:Input
  abstract val expectedSha256: Property<String>

  @get:Input
  abstract val expectedSizeBytes: Property<Long>

  @TaskAction
  fun fetch() {
    val outRoot = outputDir.get().asFile
    outRoot.mkdirs()
    val destFile = outRoot.resolve(BundledWhisperModelSpec.RELATIVE_ASSET_PATH)
    destFile.parentFile.mkdirs()

    val shaTarget = expectedSha256.getOrElse(BundledWhisperModelSpec.EXPECTED_SHA256)
    val bytesTarget = expectedSizeBytes.getOrElse(BundledWhisperModelSpec.EXPECTED_BYTES)

    val manualDir = manualModelDir.orNull?.asFile
    val bundledPrimary = manualDir?.resolve(BundledWhisperModelSpec.MODEL_FILE_NAME)
    if (bundledPrimary != null && bundledPrimary.isFile) {
      val err = BundledWhisperModelSpec.validateMultilingualGgmlModel(bundledPrimary, shaTarget, bytesTarget)
      if (err != null) {
        throw GradleException("Invalid bundled Whisper model in src/main/assets: $err")
      }
      // Bundled asset already exists under src/main/assets/captions/models/ggml-tiny-q5_1.bin;
      // remove duplicate generated copy so mergeAssets never sees two identical paths.
      if (destFile.exists()) destFile.delete()
      return
    }

    val cached = cacheFile.get().asFile
    cached.parentFile.mkdirs()

    if ((BundledWhisperModelSpec.validateMultilingualGgmlModel(cached, shaTarget, bytesTarget) != null) &&
      !skipDownload.getOrElse(false)
    ) {
      val urls = listOf(
        "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin"
      )
      val tmpFile = cached.resolveSibling("${cached.name}.part")
      for (rawUrl in urls) {
        try {
          logger.lifecycle("Fetching offline Whisper caption model from $rawUrl ...")
          val conn = (URI.create(rawUrl).toURL().openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 90_000
            setRequestProperty("User-Agent", "AHStudio-Gradle-ModelFetcher/1.0")
          }
          val status = conn.responseCode
          if (status in 200..299) {
            conn.inputStream.use { input ->
              tmpFile.outputStream().use { output -> input.copyTo(output) }
            }
            val checkErr = BundledWhisperModelSpec.validateMultilingualGgmlModel(tmpFile, shaTarget, bytesTarget)
            if (checkErr == null) {
              tmpFile.copyTo(cached, overwrite = true)
              tmpFile.delete()
              logger.lifecycle("Verified & cached offline Whisper model (${cached.length()} bytes) at ${cached.absolutePath}")
              break
            } else {
              logger.warn("Rejected downloaded Whisper model from $rawUrl: $checkErr")
            }
          }
          if (tmpFile.exists()) tmpFile.delete()
        } catch (e: Exception) {
          if (tmpFile.exists()) tmpFile.delete()
          logger.warn("Whisper model mirror unavailable ($rawUrl): ${e.message}")
        }
      }
    }

    val cacheErr = BundledWhisperModelSpec.validateMultilingualGgmlModel(cached, shaTarget, bytesTarget)
    if (cacheErr == null) {
      if (!destFile.isFile || destFile.length() != cached.length()) {
        cached.copyTo(destFile, overwrite = true)
      }
    } else {
      logger.warn(
        "Offline Whisper model binary not present in src/main/assets or cache ($cacheErr). Debug builds may continue; Release builds will fail."
      )
    }
  }
}

/**
 * Mandatory Release gate: fails any Release APK / AAB build (`merge*ReleaseAssets`,
 * `package*Release`, `bundle*Release`, `assemble*Release`) if the verified multilingual
 * GGML Whisper model (`ggml-tiny-q5_1.bin`) is missing, truncated, corrupted, or English-only.
 */
abstract class VerifyReleaseWhisperModelTask : DefaultTask() {
  @get:Internal
  abstract val manualModelDir: DirectoryProperty

  @get:Internal
  abstract val generatedAssetDir: DirectoryProperty

  @get:Input
  abstract val expectedSha256: Property<String>

  @get:Input
  abstract val expectedSizeBytes: Property<Long>

  @TaskAction
  fun verifyReleaseModel() {
    val shaTarget = expectedSha256.getOrElse(BundledWhisperModelSpec.EXPECTED_SHA256)
    val bytesTarget = expectedSizeBytes.getOrElse(BundledWhisperModelSpec.EXPECTED_BYTES)

    val manualCandidate = manualModelDir.orNull?.asFile?.resolve(BundledWhisperModelSpec.MODEL_FILE_NAME)
    val generatedCandidate = generatedAssetDir.orNull?.asFile?.resolve(BundledWhisperModelSpec.RELATIVE_ASSET_PATH)
    val activeFile = when {
      manualCandidate != null && manualCandidate.isFile -> manualCandidate
      generatedCandidate != null && generatedCandidate.isFile -> generatedCandidate
      else -> throw GradleException(
        "Release build aborted: multilingual Whisper GGML model (${BundledWhisperModelSpec.RELATIVE_ASSET_PATH}) is missing from APK/AAB assets!"
      )
    }
    val validationError = BundledWhisperModelSpec.validateMultilingualGgmlModel(activeFile, shaTarget, bytesTarget)
    if (validationError != null) {
      throw GradleException("Release build aborted: $validationError")
    }
    logger.lifecycle(
      "Verified Release multilingual Whisper model: ${activeFile.name} (${activeFile.length()} bytes, SHA-256=$shaTarget)"
    )
  }
}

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
    maxFailures.set(20)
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
    versionCode = 1
    versionName = "1.0"

    ndk {
      abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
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
      val releaseKeystore = file(System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks")
      signingConfig = if (releaseKeystore.exists() && System.getenv("STORE_PASSWORD") != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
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
  lint {
    abortOnError = false
    checkReleaseBuilds = false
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
        // CI sets this so a missing android-all jar fails the test JVM immediately. Without it
        // Robolectric downloads from Maven Central during the test and a 429/stall holds the
        // step until the job timeout cancels the whole workflow.
        if (System.getenv("ROBOLECTRIC_OFFLINE") == "true") {
          test.systemProperty("robolectric.offline", "true")
        }
        // Host-JVM accuracy benchmark (LocalWhisperAccuracyBenchmarkTest): when a locally built
        // x86_64 libah_whisper.so is staged here, make its libc++_shared.so dependency resolvable
        // for System.load. On CI the directory does not exist and this is a no-op.
        val localNativeDir = File("/tmp/ahstudio-whisper-native")
        if (localNativeDir.isDirectory) {
          test.environment("LD_LIBRARY_PATH", localNativeDir.absolutePath)
        }
      }
    }
  }
  androidResources {
    // Keep Whisper GGML weights uncompressed inside the APK so AAssetManager can stream-map
    // `assets/captions/models/*.bin` directly without a 31 MB runtime disk copy.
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

val whisperModelCacheFile: java.io.File =
  gradle.gradleUserHomeDir.resolve("caches/ahstudio-whisper/ggml-tiny-q5_1.bin")

val configuredWhisperSha256 = providers.gradleProperty("whisperModelSha256")
  .orElse(BundledWhisperModelSpec.EXPECTED_SHA256)
val configuredWhisperBytes = providers.gradleProperty("whisperModelBytes")
  .map { it.toLong() }
  .orElse(BundledWhisperModelSpec.EXPECTED_BYTES)

val ensureWhisperModel = tasks.register<FetchWhisperModelTask>("ensureWhisperModel") {
  outputDir.set(layout.buildDirectory.dir("generated/whisperAssets"))
  cacheFile.set(whisperModelCacheFile)
  manualModelDir.set(layout.projectDirectory.dir("src/main/assets/captions/models"))
  expectedSha256.set(configuredWhisperSha256)
  expectedSizeBytes.set(configuredWhisperBytes)
  skipDownload.set(
    providers.gradleProperty("skipWhisperModelDownload")
      .map { it.equals("true", ignoreCase = true) }
      .orElse(false)
  )
}

val verifyReleaseWhisperModel = tasks.register<VerifyReleaseWhisperModelTask>("verifyReleaseWhisperModel") {
  dependsOn(ensureWhisperModel)
  manualModelDir.set(layout.projectDirectory.dir("src/main/assets/captions/models"))
  generatedAssetDir.set(layout.buildDirectory.dir("generated/whisperAssets"))
  expectedSha256.set(configuredWhisperSha256)
  expectedSizeBytes.set(configuredWhisperBytes)
}

tasks.configureEach {
  val taskName = name
  val isReleasePackagingTask = taskName.contains("Release", ignoreCase = true) && (
    taskName.startsWith("merge") ||
      taskName.startsWith("package") ||
      taskName.startsWith("bundle") ||
      taskName.startsWith("assemble")
    )
  if (isReleasePackagingTask && taskName != "verifyReleaseWhisperModel") {
    dependsOn(verifyReleaseWhisperModel)
  }
}

androidComponents {
  onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(
      ensureWhisperModel,
      FetchWhisperModelTask::outputDir
    )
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
  implementation(libs.converter.moshi)

  // Authentication & Credential Manager dependencies (Google sign-in via Credential Manager,
  // accounts stored locally in Room — no Firebase backend)
  implementation(libs.androidx.credentials)
  implementation(libs.androidx.credentials.play.services)
  implementation(libs.googleid)
  implementation(libs.androidx.datastore.preferences)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.coroutines.core)
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
  implementation(libs.logging.interceptor)
  implementation(libs.moshi.kotlin)
  implementation(libs.okhttp)
  implementation(libs.retrofit)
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
