# Releasing UserSend

APKs are built automatically by GitHub Actions; no local Android Studio is
needed to cut a release.

## Workflows

- **Android CI** (`.github/workflows/ci.yml`) runs on pushes to `main`/`master`,
  pull requests and manual dispatches. It runs `:app:testDebugUnitTest`, builds
  the debug APK and an unsigned release build (to catch R8/ProGuard issues),
  uploads the debug APK as `UserSend-debug-apk` and the test reports.
- **Android Release** (`.github/workflows/android-release.yml`) runs when a tag
  like `v0.5.0` is pushed (and on manual dispatch). It:
  1. reads `versionName`/`versionCode` from `app/build.gradle.kts`,
  2. fails if the tag is not `v<versionName>` (tag pushes only),
  3. runs the unit tests and builds a signed release APK using the repository
     signing secrets,
  4. copies the APK to `UserSend-<versionName>.apk`, writes a `.sha256` file and
     verifies the signature with `apksigner`,
  5. uploads APK + checksum as workflow artifacts (30 days), and
  6. for tag pushes, publishes a GitHub Release with the APK + checksum and
     generated release notes.

  Manual dispatches only produce the signed artifact; they do not create a
  GitHub Release.

Both workflows use JDK 21, Android SDK platform 37.0 (`compileSdk = 37`),
build-tools 37.0.0 and the repository's Gradle wrapper (`gradle-9.9.4`).

## Required secrets

Add these in **Settings → Secrets and variables → Actions**:

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | Base64 of the release `.jks`: `base64 -w0 signing/release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password (`storePassword`) |
| `ANDROID_KEY_ALIAS` | Key alias |
| `ANDROID_KEY_PASSWORD` | Key password |

Generate a new keystore once and keep it safe (losing it means future APKs
cannot update installed copies):

```bash
keytool -genkeypair -v -keystore signing/release.jks -alias usersend \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 signing/release.jks
```

`signing/` and `keystore.properties` are gitignored. The release workflow writes
them only on the ephemeral runner, then deletes them in an `always()` cleanup
step.

## Cutting a release

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts` and update the
   changelog (Settings → Changelog / `README.md`).
2. Commit and push to `main`; make sure **Android CI** is green.
3. Tag and push:

   ```bash
   git tag v0.5.0
   git push origin v0.5.0
   ```

4. Watch the **Android Release** workflow. The tag **must** match
   `v<versionName>`; a mismatch fails before building. Release assets are
   `UserSend-<versionName>.apk` and `UserSend-<versionName>.apk.sha256`.
5. For a manual test build, run the workflow with **Run workflow** on a branch
   or tag — it uses the same signing secrets and uploads the artifact without
   creating a public release.

## Local release build

```bash
# keystore.properties and signing/release.jks are gitignored
./gradlew :app:testDebugUnitTest :app:assembleRelease
# → app/build/outputs/apk/release/app-release.apk
```
