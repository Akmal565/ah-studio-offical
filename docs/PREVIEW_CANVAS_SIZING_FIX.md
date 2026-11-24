# Preview smaller than normal / first clip looks zoomed out — root cause, fix, verification

Report: *"editor mein video chhoti nazar aati hai / first clip normal se chhota lagta hai, preview
mein black bars hain — lekin export sahi hai"* (the first clip looks smaller than its normal size in
the editor preview, with black area around it, while the exported file is correct).

The export being correct and only the preview being wrong is the signature of a **preview layout**
bug: both paths render the same composition, so a difference between them can only come from the
size of the rect the preview renders *into*.

## 1. Root cause

`EditorScreen.VideoPreviewSurface` sized the project canvas with:

```kotlin
// EditorScreen.kt:2241 (before the fix)
Card(
  modifier = modifier.aspectRatio(aspectRatio.ratio, matchHeightConstraintsFirst = true) ...
```

`Modifier.aspectRatio()` resolves its size by matching **one** incoming constraint and deriving the
other axis from the ratio (`AspectRatioNode.findSize()`). `matchHeightConstraintsFirst = true` tries
`maxHeight` **before** `maxWidth`, so the canvas width became `height × ratio` — and the height came
from the caller's `fillMaxHeight(0.98f)` at line 743, i.e. it was already forced.

For a 16:9 project inside a portrait editor that width is far wider than the editor:

| Project ratio | Available preview area | Canvas the old chain produced | Result |
| --- | --- | --- | --- |
| 16:9 | 393 × 465 dp | **811 × 456 dp** | 2.1× wider than the screen |
| 4:3 | 393 × 465 dp | 608 × 456 dp | 1.5× wider |
| 21:9 | 393 × 465 dp | **1064 × 456 dp** | 2.7× wider |
| 1:1 | 393 × 465 dp | 456 × 456 dp | wider |
| 9:16 | 393 × 465 dp | 256 × 456 dp | narrower than necessary |
| 4:5 | 393 × 465 dp | 365 × 456 dp | slightly narrower |

`findSize()` never returns a size that violates the constraints it was *given*, but the width-bound
attempts can never win once the height is forced, so the modifier falls through to its
`enforceConstraints = false` branch: the content is measured at the oversized size and only the
**reported** size is coerced in `layout()`. The extra width is then clipped by the parent, and the
user sees a narrow centre slice of the frame instead of the whole composition. The player TextureView
fills that too-wide canvas and contain-fits the video into it, so a 16:9 clip inside a 16:9 project —
which needs no scaling at all — reads as a zoomed-out, off-centre picture.

The two frame overlays had the same chain (`fillMaxHeight(0.98f)` + `aspectRatio`, lines 764/787),
one of them with `matchHeightConstraintsFirst = true` and one without, so they did not even agree
with each other or with the canvas.

## 2. Fix — one rule, three call sites, plus the player matrix

`PreviewFit` (`app/src/main/java/com/example/domain/model/PreviewFit.kt`) is the single geometry
source, pure Kotlin so it runs on the JVM harness:

| Function | Rule |
| --- | --- |
| `containSize(areaW, areaH, aspect)` | largest box of `aspect` that fits the area: `min(areaW, areaH × aspect)` wide |
| `fitAxes(contentW, contentH, boxW, boxH)` | contain fit as per-axis scales (letterbox / pillarbox) |
| `fitScale(contentW, contentH, boxW, boxH)` | uniform FIT scale (1f = fills one axis) |
| `displaySize(width, height, rotation)` | rotation-applied display size (90/270 swap axes) |
| `containsProjectCanvas(...)` | the property "the whole frame, at the largest size the area allows" |

`Modifier.previewCanvasSize(ratio)` (EditorScreen) applies `containSize` in a `Modifier.layout` and
measures the content at exactly that size, so the canvas can never be wider than the preview area and
is never smaller than the area allows. It is used by:

* the preview canvas `Card` (was `aspectRatio(..., matchHeightConstraintsFirst = true)`),
* the background-removal brush overlay (was `fillMaxHeight(0.98f).aspectRatio(ratio)`),
* the motion-tracking overlay (was `fillMaxHeight(0.98f).aspectRatio(ratio, matchHeightConstraintsFirst = true)`).

All three must share one rect: the brush paints normalised coordinates straight onto the composited
frame, so a canvas and an overlay of different sizes would put the brush off the pixels it edits.

`applyTextureViewAspectFit` (the player layer's `TextureView` matrix) now calls `PreviewFit.fitAxes`
instead of inlining its own copy of the same arithmetic. It is the same contain fit the GPU
compositor applies to the main layer (`screenFitX/Y` in `GpuCompositionRenderer`), so the player
path, the compositor path and the tests cannot drift apart.

## 3. Verification

* `toolchain/verify/verify_preview_canvas.py` — source contract + numeric simulation:
  * no `aspectRatio(..., matchHeightConstraintsFirst = true)` remains in the editor,
  * the canvas and both overlays use `.previewCanvasSize(ratio)`,
  * the modifier delegates to `PreviewFit.containSize`, the player matrix to `PreviewFit.fitAxes`,
  * `PreviewFit` imports no Android/Compose types and the test is wired into
    `run_logic_tests.sh` (SOURCES + runner list),
  * a transcription of Compose's `findSize()` reproduces the overflowing old canvas for every aspect
    wider than the area's own aspect, and proves the contain rule always fits **and** always touches
    one area edge (so the preview cannot silently shrink again). `--show-bug` prints the table above.
  * Wired into `.github/workflows/main.yml` before Gradle, so a regression is reported in seconds.
* `app/src/test/java/com/example/domain/model/PreviewFitTest.kt` — 14 tests, executed with the real
  `kotlinc` + `TestRunner` (no Gradle needed): contain size per aspect ratio in a portrait phone, a
  tablet and a landscape phone; the old 827×465 layout is explicitly rejected; clip FIT for 720p /
  1080p / 4K sources; 90/270 rotation display sizes; degenerate (zero, NaN) inputs.
* Existing guards still pass: `verify_render_contract.py` (52 checks),
  `verify_export_orientation.py` (132 checks).

## 4. What this does NOT change

The composition itself. A 16:9 clip inside a 9:16 project is still letterboxed inside the canvas
(100% × 32% of the frame) — that is correct composition behaviour, not a preview bug, and the
project's own aspect ratio decides it. This fix only makes the canvas the right size.
