# Project Audit — 2026-10-20

Full audit + cleanup pass: fake/dummy data removal and CapCut-style playback
optimizations. Build: `:app:compileDebugKotlin` OK, full `:app:testDebugUnitTest`
suite green (regression guards added).

## Part 1 — Fake / dummy / mockup removal

Everything below shipped to users in `app/src/main` and described data that did
not exist. Removed or replaced with honest states:

| # | What | Where | Action |
|---|------|-------|--------|
| A1 | Sound FX library: 60 professional-sounding clips ("Mighty Lion Safari Roar") that were sine-wave synth WAVs generated at runtime | `SoundFxCatalog`, `SoundFxPanel.kt`, `SoundEffectsCatalog.kt`, `AudioEngine.getOrCreateSoundWavFile/playPreviewSfx` | Feature removed (tool entry, panel, catalog, synth). Legacy `internal://`/`demo://` URI guards kept for old saved projects |
| A2 | Creator stats: Followers = uses/4, XP floor of 150, fake Balance ($ = uses × $0.05), fake Redeem/History toasts, dead "In Review"/"Draft" tabs | `CreatorScreen.kt` | Removed fake stats & rewards card; XP/level now derived purely from real Firestore uses/views; tabs removed |
| A3 | Fake signed-out identity: "Pro Creator" / creator@ahvideostudio.com / avatar "P" | `UserSettings` defaults, `AccountScreen.kt` | Empty defaults; signed-out state shows "Not signed in" + sign-in prompt |
| A4 | "Account security verified" no-op toast | `AccountScreen.kt` | Row now shows real session state (Google Sign-In / local-only) |
| A5 | Storage floor: always ≥12 MB even when 0 | `AccountScreen.kt` | Real byte count shown |
| A6 | Built-in templates branded "Motion Studio @motionstudio" + 11 fabricated soundtrack clips (uri="") | `TemplatesCatalog.kt` | "AH Studio" attribution, empty handles, all fake audioClips stripped; "Trending" filter threshold fixed (was `uses > 200`, impossible for built-ins) |
| A7 | "Audio Inspector & License Check" claiming license verification that never existed + analyzing synthetic fallback waveforms | `CopyrightCheckPanel.kt` | Renamed "Audio Inspector" / "DSP Audio Analysis"; analysis now uses only real waveform data captured from the actual file |
| A8 | Hardcoded "All Engines Operating at 10/10 Peak Reliability" health report (dead code) | `EngineReliabilityManager.kt` | Deleted |
| A9 | Notification bell + screen with no data source (`addNotification` never called) | `NotificationRepository` | Now wired to a real event: export completion adds a notification (file name + size) |
| B2 | `RealOAuthPlatformDialog`: fabricated OAuth tokens (`oauth2_token_<ts>`), fake "OAuth Authorized" states (unreachable UI) | `AccountComponents.kt` | Deleted |
| B3 | 4 fake OAuth platform rows (YouTube/TikTok/Instagram/X) seeded into Room at every startup; manual token-connect API | `AuthManager.kt`, `StudioAccountManager.kt` | Seeding + connect API removed; the real Google→YouTube link flow kept |
| B4 | `isProSubscriber=true` default, `toggleProSubscription()` (no billing), `clearAppCache()` returning hardcoded 48.5 MB | `SettingsAndSubscription.kt` | Deleted |
| B5 | "Asset Store" tool: catalog never populated from any server (empty shell) | `AssetStoreToolPanel.kt`, `AssetDownloaderManager.kt`, `EditorToolsRepository.kt` | Deleted |
| B6 | `BadgeType.COMING_SOON` (unused "coming soon" badge) | `TimelineModels.kt` | Deleted |

Kept intentionally: test-only fakes (`app/src/test`, `androidTest`, `toolchain`),
`isPlaceholderCatalogUri`/`demo://`/`stock://` guards (protect old user projects),
`VideoThumbnailManager.generatePlaceholderBitmap` (legit loading fallback),
`MediaAndOverlayPanels` "Import My Library" (honest disabled state).

## Part 2 — Playback smoothness (CapCut-style)

| # | Problem | Fix |
|---|---------|-----|
| C2 | Every visible audio clip invalidated at display rate forever (`rememberInfiniteTransition` always on), allocated a full resample `FloatArray` + one `Brush.verticalGradient` per bar (~125/clip) per frame | Pulse animation now runs only while a playhead is inside the clip (`Animatable` gated); resampled amps cached per slot-count; gradient color lists prebuilt; ordinary bars draw solid; shared dash `PathEffect`s; single reused diamond `Path` |
| C3 | `TimelineRuler` took `currentPosMs` (recomposed whole ruler every playhead tick) and allocated two `android.graphics.Paint` per draw pass | `currentPosMs` param removed (was only an initial value); Paints hoisted to `remember(density)`; dead `scrubPreviewMs`/`isScrubbing` state removed |
| C1 | Playback position pipeline ran at display refresh rate (60–120 Hz): graph evaluate + overlay/audio player sync + playhead publish | `TimelineSyncManager` throttles downstream sync to ~30 Hz (project fps); master clock itself still ticks at full display rate so the player stays exact |
| H2 | Scrub ran the whole preview-sync pipeline twice per pointer-move (setPosition + scrubToTimeline both published) and issued an un-coalesced ExoPlayer seek per event | Duplicate publications deduped in the engine sync pipeline; inexact scrub seeks coalesced to ~30 ms (clip change seeks immediately); exact frame lock on release unchanged |
| H4 | Drag/trim pushed a full timeline undo snapshot + 4 StateFlow emissions per 15 ms delta (~30 snapshots/sec during a drag) | Drag/trim gestures now use the existing `beginContinuousAction`/`commitTransaction` transaction API → one undo step per gesture; "move all tracks" (no gesture hooks) uses coalesced history |
| M1 | Main-thread `analyzeWaveform` blocked behind background file-I/O via a shared `@Synchronized` monitor | Dedicated `cacheLock`; DSP runs lock-free, only cache touches are synchronized |

Already good (verified, not touched): export encoder path (zero-copy
Surface→MediaCodec, I-frame=1, drain backpressure), thumbnail cache tiers,
preview compositor threading, Choreographer-driven master clock, stable keys in
LazyLists, startup init ordering.

## Part 3 — Regression guards

`FakeAiToolsRemovedTest` extended: asserts the SFX synth catalog, `SOUND_FX`
panel, fake reliability manager, fake Pro/cache APIs and fake signed-out
identity stay removed, and that built-in templates never ship blank-uri
soundtracks. `TemplateSystemTest` updated to the honest template reality.
