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

## Follow-up: persistent installation failure

The user reports Android 11–14 and an approximately 121 MB release APK, with no previous copy
installed. A later CI build (source `87568d2`) reported a successful APK verification step and
published a 120,908,521-byte release (asset ID 880154810, SHA-256
`528fbf824d0a4ee69ae75787cf87df8532b3763552c4d9502777d692fc7f663f`). Neither the
user's file hash nor exact Android/device model is known; a similar size cannot establish identity
or integrity. The rolling release may be replaced at any time. A manual run of the existing
segmentation diagnostic failed before building the debug APK; it did not test installation.

Added a manual, non-publishing workflow-dispatch path in `.github/workflows/main.yml` that
checks out the active branch, downloads the specified GitHub release asset and matches GitHub's
SHA-256, then runs `adb install` of those exact published bytes and checks package registration
on Android API 30 and 34 x86_64 emulators. `toolchain/verify/install_release_apk.sh` fails with an
annotated Android installer error instead of silently proceeding. The helper's three tests in
`toolchain/verify/test_install_release_apk.py` use a fake `adb`; they do not demonstrate actual
installation. These emulators cannot verify ARM devices, OEM installers, user-profile state,
physical-device storage, or a corrupted file on the phone. Until the actual phone's APK and
installer error are checked, the cause is unproven and an install fix cannot be asserted.

Actual follow-up runs: [49319274464](https://github.com/Akmal565/ah-studio-offical/actions/runs/49319274464)
and [49319985480](https://github.com/Akmal565/ah-studio-offical/actions/runs/49319985480)
downloaded release asset 880154810, matched GitHub's SHA-256 and installed it successfully on
Android API 30 and API 34 **x86_64** emulators. Run 49319985480 additionally checked ELF class
and machine headers for all ARM64, ARMv7, and x86_64 libraries; those checks passed. This still
is not a physical ARM install, OEM-installer, file-on-user-phone, or application launch test.
`toolchain/verify/verify_apk_elf.py` and `test_verify_apk_elf.py` implement and test that header
check (three synthetic tests passed). The user must provide the exact failing APK (or a matching
hash) and device/installer diagnostics to identify the remaining phone-specific failure.

## CI repair after merging main

The subsequent main-branch CI run 49315396811 stopped at unit-test compilation after PR #13:
`ChromaKeyBackgroundRegressionTest.kt` constructed a `VideoClip` without its required `name`.
The foreground test fixture now supplies that field; production timeline behavior is unchanged.
This was a separate build blocker, not evidence of the reported phone install failure. Local
Android/Gradle compilation is still unavailable; the GitHub CI run must verify the correction.
