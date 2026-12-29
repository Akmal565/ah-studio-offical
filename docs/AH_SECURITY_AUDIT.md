# AH SECURITY AUDIT — AH Video Studio (2026-12-29, Agent 14 + mission fixes)

## 1. Remediated in this mission

### SEC-01 (P1, FIXED AND VERIFIED) — Token-bearing prefs store left the device via backup / device transfer
- `AISecurityConfig` persists the user-entered AI runtime token / backend URL in plaintext prefs
  (`ah_ai_security_config.xml`). The XC-11 backup rules excluded the Room DB and
  `ah_local_auth.xml` but NOT this file, so the token silently left the device via Android cloud
  backup and D2D transfer.
- **Fix:** `<exclude domain="sharedpref" path="ah_ai_security_config.xml" />` added to
  `backup_rules.xml` and to BOTH sections (`cloud-backup`, `device-transfer`) of
  `data_extraction_rules.xml`.
- **Residual (RECOMMENDATION):** move the token to EncryptedSharedPreferences / DataStore +
  Keystore in a later hardening pass.

### SEC-02 (P2, FIXED AND VERIFIED) — FileProvider path gap → Share crash for legacy fallback exports
- The API 24-28 permission-denied fallback writes exports to
  `getExternalFilesDir(Movies)/VideoStudio` (external-FILES), but `file_paths.xml` only mapped
  cache/files/external paths → `FileProvider.getUriForFile` threw `IllegalArgumentException` and
  the Share handler in `ExportedVideosScreen` was unguarded.
- **Fix:** `<external-files-path name="app_movies_fallback" path="Movies/VideoStudio/" />` added;
  share wrapped in `runCatching` with an honest toast (same pattern `FloatingExportProgress`
  already used).

## 2. Verified clean

| Item | Result |
|---|---|
| API keys/secrets in sources/gradle/BuildConfig | Clean — only the placeholder `MY_GEMINI_API_KEY`; OAUTH_CLIENT_ID is a public identifier |
| `local.properties`, `.env` | Gitignored; `.env.example` contains only the public client id |
| google-services.json / Firebase backend | N/A — no Firebase backend exists; "FirebaseTemplateManager" is fully local |
| Release signing | Passwords only via env vars (`STORE_PASSWORD`/`KEY_PASSWORD`); XC-12 guard refuses unsigned/debug-signed release artifacts |
| CI workflows | Secrets referenced by name only; no `pull_request_target`; fork PRs receive no secrets |
| Network | All endpoints HTTPS; no cleartext config; no WebView in the app |
| Model downloads | Size + SHA-256 + GGML magic verification before adoption |
| Analytics/crash upload | None — crash logs stay in `filesDir/last_crash.txt`, shared only on explicit user action |
| Exported components | Only `MainActivity` (launcher) and `FileProvider` (exported=false, read-only per-intent grants); FGS exported=false with correct per-API type handling |
| Permissions | Photo-Picker-only media access (no storage permissions declared); RECORD_AUDIO requested in context with honest denial handling; FGS type permissions declared per API |
| Dependency risk | OkHttp 4.10 (one minor behind — low-risk upgrade noted); no Chucker/LeakCanary; debug-only deps limited to Compose tooling |

## 3. Reported, intentionally not fixed in this mission (RECOMMENDATION)

| ID | Severity | Finding | Recommendation |
|---|---|---|---|
| SEC-03 | P2 | `POST_NOTIFICATIONS` declared but never requested — on API 33+ the export progress notification + Cancel action is suppressed without a prompt | Request in context before the first export (Export Settings sheet), degrade honestly when denied |
| SEC-04 | P2 | Google ID token persisted plaintext in Room (`UserAccountEntity.idToken`); `refreshToken`/`accessToken` columns exist with no writer (dead sensitive columns) | Stop persisting the idToken (verify server-side); drop dead columns in the next schema version; or encrypt via Keystore-wrapped key |
| SEC-05 | P2 | Committed CI preview keystore with documented passwords (`ci-upload-key.jks`) — in-place update risk for side-loaded CI builds; Play distribution unaffected (real upload key via repo secrets) | ApplicationId suffix / versionName marker for CI-preview artifacts, or a separate CI key |
| SEC-06 | P2 | Local password KDF = salted SHA-256 × 4096 iterations | PBKDF2-HmacSHA256 ≥ 600k iterations or Keystore-wrapped encryption |
| SEC-07 | P3 | Gemini API key appended as URL query parameter (standard Gemini pattern; never logged) | Prefer the `x-goog-api-key` header path that already exists |
| SEC-08 | P3 | Crafted timeline JSON can reference arbitrary `file://` paths (no project-import surface exists today; templates are local-only) | Add a canonical-path allowlist (the `FontManager.deleteImportedFont` pattern) before any "share project" feature ships |
| SEC-09 | P3 | `cache-path path="."` exposes the entire cacheDir through FileProvider (grants are per-intent read-only) | Narrow to `exports/` and `camera/` |
| SEC-10 | P3 | `WRITE_EXTERNAL_STORAGE` (maxSdk 28) declared but never requested — every legacy export takes the honest app-storage fallback | Request it in context or drop the declaration |

## 4. Honest limitation

Firebase Auth/Storage rules, GitHub secret values and the Play keystore are not auditable from
the repository; the audit notes this explicitly rather than assuming safety.
