package com.example

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the ML Kit version alignment that keeps the face mesh loadable.
 *
 * THE CRASH THIS PINS (device logcat, 5 identical user reports "panel open -> app crash"):
 * `java.lang.NoSuchMethodError: No static method create(MlKitContext, String, String, List,
 * Map, Map) -> MediaPipeGraphRunnerConfig` thrown from
 * `com.google.mlkit.vision.facemesh.internal.zze.load` on ML Kit's OWN `MlKitThreadPool` -
 * uncatchable by app code, fatal to the process the instant the Retouch panel runs its first
 * face-mesh detection.
 *
 * The mechanism: every bundled ML Kit artifact must agree on one `mediapipe-internal` version,
 * because Gradle resolves the newest one and `MediaPipeGraphRunnerConfig.create(...)` changed
 * its signature between mediapipe-internal 17.0.0-beta8 and 17.0.0-beta10.
 *  - face-detection 16.1.7, pose-detection-common 18.0.0-beta5, segmentation-selfie
 *    16.0.0-beta6 and face-mesh-detection 16.0.0-beta3 all require 17.0.0-beta10;
 *  - face-mesh-detection 16.0.0-beta1 requires 17.0.0-beta8 -> its compiled call site no longer
 *    matches the resolved class -> NoSuchMethodError at model load.
 *
 * The same conflict was fought before on the pose side (see the pose-detection 18.0.0-beta5
 * comment in gradle/libs.versions.toml). This test makes the face-mesh side permanent.
 */
class MlKitFaceMeshVersionGuardTest {

  private val bannedVersions = setOf("16.0.0-beta1", "16.0.0-beta2")
  private val minimumSafeVersion = "16.0.0-beta3"

  /** JUnit's Assert.fail returns void, so it cannot serve as an elvis narrowing branch. */
  private fun fatal(message: String): Nothing = throw AssertionError(message)

  private fun resolveModuleGradleFile(): File? {
    listOf(File("app/build.gradle.kts"), File("build.gradle.kts"))
      .firstOrNull { it.isFile }
      ?.let { return it }
    // Robolectric/CI working directories vary: walk upwards as a fallback.
    var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
    repeat(5) {
      val candidate = File(dir, "app/build.gradle.kts")
      if (candidate.isFile) return candidate
      dir = dir.parentFile ?: return null
    }
    return null
  }

  @Test
  fun faceMeshDetectionIsTheMediapipeInternalAlignedVersion() {
    val gradle = resolveModuleGradleFile() ?: fatal(
      "app/build.gradle.kts not reachable from the test working directory"
    )
    val text = gradle.readText()
    val line = text.lineSequence()
      .firstOrNull { it.contains("com.google.mlkit:face-mesh-detection") }
      ?: fatal("face-mesh-detection dependency declaration is missing from ${gradle.path}")

    bannedVersions.forEach { banned ->
      assertTrue(
        "$gradle.path pins face-mesh-detection:$banned - that version calls the mediapipe-internal " +
          "17.0.0-beta8 MediaPipeGraphRunnerConfig.create(...) signature while the rest of the ML Kit " +
          "classpath resolves 17.0.0-beta10, so face-mesh model load throws NoSuchMethodError on ML " +
          "Kit's internal thread pool and the process dies the moment the Retouch panel opens. " +
          "Use $minimumSafeVersion or newer (see the comment next to the dependency).",
        !line.contains(":$banned\""),
      )
    }
    val declared = Regex("face-mesh-detection:([^\"]+)\"").find(line)?.groupValues?.get(1)
      ?: fatal("cannot parse the declared face-mesh-detection version from: $line")
    val rank = declared.split('.').let { parts ->
      val patchBeta = parts.getOrNull(2)?.split('-') ?: emptyList()
      Triple(
        parts.getOrNull(0)?.toIntOrNull() ?: -1,
        parts.getOrNull(1)?.toIntOrNull() ?: -1,
        when {
          patchBeta.size >= 2 -> patchBeta[1].removePrefix("beta").toIntOrNull() ?: -1
          else -> Int.MAX_VALUE
        }
      )
    }
    val safeRank = minimumSafeVersion.split('.').let { parts ->
      val patchBeta = parts[2].split('-')
      Triple(parts[0].toInt(), parts[1].toInt(), patchBeta[1].removePrefix("beta").toInt())
    }
    val atLeastSafe = rank.first > safeRank.first ||
      (rank.first == safeRank.first && (rank.second > safeRank.second ||
        (rank.second == safeRank.second && rank.third >= safeRank.third)))
    assertTrue(
      "face-mesh-detection $declared predates the mediapipe-internal 17.0.0-beta10 alignment " +
        "(minimum safe: $minimumSafeVersion) - see MlKitFaceMeshVersionGuardTest for the crash mechanism",
      atLeastSafe,
    )
  }
}
