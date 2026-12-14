# Release APK installation diagnosis

The reported Android installer message is “App not installed as package appears to be invalid.”
The user said no earlier copy is installed and they used `AhStudio-release.apk`; phone model,
Android version, exact downloaded bytes, and installer logs are unknown. This message by itself
does not establish whether the cause is a truncated download, package format/signature, Android
version, device ABI, installer restrictions, another user/work profile, storage, or something
else. Do not delete application data without a backup.

At investigation time, GitHub's rolling `ci-builds` release reported an `AhStudio-release.apk`
of 120,908,521 bytes and SHA-256 `1ec5e599cd55b34d6a78f28adb9a80d0648b8b0a3c7fbbd101d54210458c1ef1`.
The release is replaced by later builds; always compare against the current release metadata.
The sandbox could not download the actual asset because its GitHub release-assets CDN connection
failed, so the APK and its on-phone installation were not inspected. Android API 24 (Android 7)
is the configured minimum and the build declares ARM64, ARMv7 and x86_64; that is configuration,
not evidence of compatibility with a specific phone. `AAB` is not directly installable as an APK.

## Changes

- `.github/workflows/main.yml`: before publishing, run the verifier and its tests; publish the
  release APK's SHA-256 as a separate `.sha256` asset and include size/hash in release notes.
- `toolchain/verify/verify_release_apk.py`: inspect the ZIP and CRCs, expected entries and native
  libraries; use Android SDK `aapt`, `zipalign`, and `apksigner` to check package ID, min SDK,
  ABI metadata, test-only manifest flag, alignment and cryptographic signatures. The verifier
  validates the built APK, not the user's download or physical device.
- `toolchain/verify/test_verify_release_apk.py`: tests using synthetic ZIPs and mocked build tools.
- This report.

## Test results and limitations

- Python tests: six passed, including malformed ZIP, missing library, duplicate entry, fake signing
  failure, manifest test-only flag and wrong metadata. These tests do **not** execute real Android
  tools or validate a real signature. `git diff --check` passed.
- No Android SDK/build-tools, emulator or physical phone available locally. Gradle wrapper access
  to services.gradle.org was blocked in earlier work. The new gate must run in GitHub Actions
  before its operation on a real APK is known. It cannot detect every installation restriction,
  ELF page-size compatibility or corruption introduced after download. The existing CI release
  currently available was generated before this verifier was introduced.
- The project falls back to the runner's debug keystore when release signing is not configured.
  Such keys can change between clean runners, preventing updates to an already installed app.
  The new checks confirm an APK is signed, not that the signer is stable or suitable for public
  distribution. Configure a securely stored, stable release key through the CI environment
  before relying on upgrade compatibility; never share keystores or passwords in chat.

## Next diagnostic steps

Check Settings → About phone → Android version; re-download the current `.apk` to completion and
compare its byte count/hash with the release metadata. If it still fails, obtain the exact APK
and installer screenshot or, with a computer and USB debugging, the result of `adb install <apk>`
(the `INSTALL_*` code is more useful than a generic message). Consider other Android user/work
profiles. Verify available storage and install-from-this-source permission. Do not assume a
fix or advise deleting the existing app and data without diagnosing and backing up first.
