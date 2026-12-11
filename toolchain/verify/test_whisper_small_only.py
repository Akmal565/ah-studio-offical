"""Source-configuration regressions; these do not exercise Android or native inference."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
MAIN = ROOT / "app/src/main"

class SmallOnlyConfiguration(unittest.TestCase):
    def test_no_bundled_caption_weights_or_build_fetch(self):
        assets = MAIN / "assets/captions/models"
        self.assertFalse(any(p.suffix.lower() in {".bin", ".ggml"} for p in assets.glob("*")))
        gradle = (ROOT / "app/build.gradle.kts").read_text()
        self.assertNotIn("FetchWhisperModelTask", gradle)
        self.assertNotIn("VerifyReleaseWhisperModelTask", gradle)

    def test_only_small_is_registered_and_both_entry_points_wait(self):
        graph = (MAIN / "java/com/example/captions/android/CaptionsGraph.kt").read_text()
        self.assertIn("SpeechRecognitionProviderRegistry(listOf(smallWhisper))", graph)
        self.assertNotIn("offlineWhisper", graph)
        for name in ("java/com/example/ui/StudioViewModel.kt", "java/com/example/ai/AIToolsService.kt"):
            self.assertIn("graph.awaitSmallReady()", (MAIN / name).read_text())
        for name in ("java/com/example/ui/components/text/AutoCaptionsPanel.kt", "java/com/example/ui/screens/AISuiteScreen.kt"):
            source = (MAIN / name).read_text()
            self.assertIn("smallModelManager.ensureStarted()", source)
            self.assertIn("WhisperSmallDownloadCard(", source)

    def test_runtime_provider_has_no_bundled_path(self):
        provider = (MAIN / "java/com/example/captions/recognition/providers/OfflineWhisperSpeechEngine.kt").read_text()
        self.assertIn("override val id: String = SMALL_PROVIDER_ID", provider)
        self.assertIn("nativeInitFromFile(smallModelFile.absolutePath)", provider)
        self.assertNotIn("nativeInitFromAsset", provider)
        self.assertNotIn("BundledAsset", provider)

if __name__ == "__main__":
    unittest.main()
