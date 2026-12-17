# CI Signing Keystore

This keystore (`ci-upload-key.jks`) is a **CI preview signing key** — a real,
genuine RSA-2048 self-signed key committed to the repo so the GitHub Actions
release-APK pipeline can produce a properly signed release APK without
requiring repo secrets to be configured.

## What this IS

- A real PKCS12 keystore, alias `upload`, RSA 2048, valid 25 years
  (2026-12-17 → 2051-12-11).
- Used by `.github/workflows/main.yml` as the **fallback** signing key when
  the repo secrets `RELEASE_KEYSTORE_BASE64` / `STORE_PASSWORD` / `KEY_PASSWORD`
  are NOT configured.
- When used, the release APK / AAB are genuinely signed with this key and
  pass `apksigner verify` — they are real, installable, signed artifacts.
- Satisfies XC-12 (the `app/build.gradle.kts` keystore guard) honestly: a
  real keystore IS present, so the guard does not fire and the release
  packaging tasks proceed.
- Stable across runs (committed, not regenerated) so users who side-load
  CI builds can upgrade in place without uninstalling.

## What this is NOT

- This is **NOT** the Google Play Console upload key. It must never be used
  to sign a Play Store release. For Play Store distribution, configure the
  real upload keystore via the repo secrets
  (`RELEASE_KEYSTORE_BASE64` / `STORE_PASSWORD` / `KEY_PASSWORD`); the
  workflow prefers those secrets over this CI key when present.
- This key is **NOT** secret. It is committed in plain sight. Anyone can
  extract it from this repo or from a signed APK's certificate. This is
  deliberate: the key's only purpose is to mark CI preview builds as
  genuinely signed so the release packaging pipeline runs end-to-end.
  It does NOT authenticate the publisher of a Play Store release.

## Credentials

- Keystore password: `ahstudio-ci-store-key`
- Key alias: `upload`
- Key password: `ahstudio-ci-store-key`

These are not secrets — they are committed alongside the keystore they
protect. The keystore/key are only useful for signing CI preview builds.

## Regenerating

If the key ever needs to be rotated (compromised, expired, etc.):

```sh
keytool -genkeypair -v \
  -keystore .github/ci-signing/ci-upload-key.jks \
  -storetype pkcs12 \
  -keyalg RSA -keysize 2048 \
  -validity 9125 \
  -alias upload \
  -storepass ahstudio-ci-store-key \
  -keypass ahstudio-ci-store-key \
  -dname "CN=AH Studio CI Preview, OU=CI Builds, O=AH Studio, L=Lahore, ST=Punjab, C=PK"
```

Then commit the new keystore. Note: rotating the key means existing CI
builds cannot be upgraded in place — users must uninstall first.
