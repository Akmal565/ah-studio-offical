package com.ahstudio.captions.model

/**
 * Catalogue of downloadable Whisper Small GGML quantizations, mirroring the web prototype's
 * `MODELS` adapter catalogue. Each entry is one interchangeable on-device model that the same
 * native `whisper.cpp` engine can load; integrity is enforced by size + SHA-256 + GGML header
 * validation before any download is installed.
 *
 * Provenance:
 * - `q5_1` is the official `ggerganov/whisper.cpp` release file (commit-pinned, MIT licence).
 * - `q4_0` was produced from the official `ggml-small.bin` (SHA-256
 *   `1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b`) with the matching
 *   whisper.cpp v1.6.2 `quantize` tool; it is hosted as a release asset of this repository so
 *   the download does not depend on third-party mirrors. MIT licence applies to the model.
 */
data class WhisperModelVariant(
  /** Quantization tag, also used by the GGML header validator (`q4_0` -> ftype%1000 == 2). */
  val quantTag: String,
  val displayName: String,
  val fileName: String,
  val url: String,
  val bytes: Long,
  val sha256: String,
  val blurb: String,
)

object WhisperModelCatalog {

  /**
   * Lightest verifiable multilingual Whisper Small (~145 MB). Default for fresh installs:
   * roughly 25% smaller than Q5_1, so the one-time setup download finishes much faster on
   * metered/weak connections.
   */
  val SMALL_Q4_0 = WhisperModelVariant(
    quantTag = "q4_0",
    displayName = "Whisper Small Q4_0 (multilingual)",
    fileName = "ggml-small-q4_0.bin",
    url = "https://github.com/Akmal565/ah-studio-offical/releases/download/whisper-models-v1/ggml-small-q4_0.bin",
    bytes = 145_458_015L,
    sha256 = "f6099c17a4305c6d173ef90ab6f15150dcbb85332b7831313bf36a378d7c5a85",
    blurb = "Lightest verified Whisper Small (~145 MB). Fastest setup download.",
  )

  /** Official whisper.cpp Q5_1 quantization (~190 MB). Highest-quality Small variant. */
  val SMALL_Q5_1 = WhisperModelVariant(
    quantTag = "q5_1",
    displayName = "Whisper Small Q5_1 (multilingual)",
    fileName = "ggml-small-q5_1.bin",
    url = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/ggml-small-q5_1.bin",
    bytes = 190_085_487L,
    sha256 = "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb",
    blurb = "Official whisper.cpp quantization (~190 MB). Best Small accuracy.",
  )

  /** Fresh installs download this variant when no valid model is present on disk. */
  val DEFAULT: WhisperModelVariant = SMALL_Q4_0

  val ALL: List<WhisperModelVariant> = listOf(SMALL_Q4_0, SMALL_Q5_1)

  /**
   * Pure resolver used by [WhisperSmallModelManager]: the first catalogue entry whose file on
   * disk passes full verification becomes the active model; existing verified installs are
   * never re-downloaded. [isAcceptable] performs size + SHA-256 + GGML header validation.
   */
  fun <T> resolveInstalled(
    variants: List<WhisperModelVariant>,
    fileFor: (WhisperModelVariant) -> T?,
    isAcceptable: (T, WhisperModelVariant) -> Boolean,
  ): WhisperModelVariant? = variants.firstOrNull { variant ->
    val file = fileFor(variant)
    file != null && isAcceptable(file, variant)
  }
}
