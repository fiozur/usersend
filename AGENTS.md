# UserSend — agent notes

Android LAN file sharing (single module `:app`, Kotlin + Compose, no backend).
Deep docs: `README.md`, `docs/ARCHITECTURE.md` (endpoints/security), `docs/RELEASING.md` (release flow).

## Build & test

- Versions live in `gradle/libs.versions.toml` (AGP 9.5.2, Kotlin 2.4.21, Compose BOM 2026.09.00). `compileSdk/targetSdk 37`, `minSdk 26`, Java 17 source/target, JDK 21 in CI.
- `./gradlew :app:testDebugUnitTest` — all tests (JUnit4 + Robolectric `@Config(sdk=[36])`, despite compileSdk 37; `FtpServerTest` is pure JVM sockets).
- Single test: `./gradlew :app:testDebugUnitTest --tests "dev.fiozxr.usersend.PolicyAndServerTest"`
- `./gradlew :app:assembleDebug :app:assembleRelease` — CI runs tests + both APKs; debug APK is the artifact.
- This dev machine has **no JDK/Android SDK** (`java` missing). Don't burn time installing: push to `origin` and verify with `gh run watch <id> --repo fiozur/usersend --exit-status`. No lint/ktlint task exists — don't invent one.
- SDK gotcha (hard-earned): the sdkmanager package is `platforms;android-37.0`, **not** `android-37`; `android-actions/setup-android` must be **v4** (v3 cmdline tools fail on API 37). Workflows use JDK 21 + `build-tools;37.0.0`.
- `gradle.properties` pins `android.builtInKotlin=false` + `android.newDsl=false` (AGP 9 classic setup) and configuration-cache. Don't "modernize" these without a full CI run.

## Releases (don't improvise)

- Signing secrets are GitHub repo secrets on `fiozur/usersend`: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`. Local `signing/release.jks` + `keystore.properties` are gitignored — never commit, print, or copy their contents into logs/docs.
- Release = bump **both** `versionCode` and `versionName` in `app/build.gradle.kts`, push `main`, then tag `v<versionName>` and push the tag. The release workflow hard-fails if tag ≠ `v<versionName>`. Manual workflow dispatch only uploads an artifact (no GitHub Release).
- Remotes: `origin` = `fiozur/usersend` (push here), `upstream` = `fiozxr/UserSend`. Branch is `main`.

## Architecture wiring (non-obvious)

- `UsersendApplication.onAppForeground` auto-starts `ShareService` whenever `MainActivity` starts and HTTP isn't running — there is no start/stop button on Home. Minimising/locking the screen does **not** stop sharing.
- One `dataSync` foreground service hosts **everything**: NanoHTTPD web server (default port 5511), NSD/mDNS advertisement, and the optional FTP server (2121). In `ShareService.onStartCommand`, `startForegroundNow()` must stay **first** — the server start blocks, and Android requires prompt foreground entry. It also holds Wi-Fi/wake locks; FTP-enabled state is persisted (`ftp_enabled` in the `usersend_settings` prefs, same file as `SettingsStore`) so a sticky restart revives FTP.
- Approvals have **two paths to keep in sync**: in-app dialog (`App()` in `MainActivity.kt`) and notification actions routed through `ShareService` (`ACTION_TRANSFER_APPROVE/DECLINE`, `ACTION_FTP_APPROVE/DECLINE`). Both resolve the same latch (`IncomingTransfers` / `FtpAuth`); notification IDs come from `Notifs` helpers — reuse them, don't hardcode.
- Web uploads: body is spooled to a temp file, parsed, then — unless Quick Save auto-accepts (`ServerPolicy.allowUpload`) or the browser session was already accepted this run — it waits for phone Accept before anything is written. Accepted files land in `TransferStore.receivedDir` (`getExternalFilesDir()/uploads`); photos/videos also copy to the gallery via `GallerySaver`.
- NanoHTTPD warning (`HttpServer.serve`): read the body for exactly `Content-Length`; **never close `session.inputStream`** (it closes the socket). Unread bodies must be drained or the connection closed, or keep-alive framing corrupts the next request.
- FTP (`FtpServer.kt`): read-only, passive-only. `FtpSession.handle()` returns `true` = **stop the session**. Kotlin prohibits enums inside an inner class — `ListMode` lives on the outer class; keep it there. Paths are canonicalised inside the served root (`StorageRoot`: shared storage only with all-files access, else app external files dir).

## Testing quirks

- Tests bind real sockets on ephemeral ports (`EXTRA_PORT 0` / port `0`) and reset the `ServerRuntime` singleton + `usersend_settings` prefs between cases — follow the existing setup patterns in `ServerFeatureTest`/`AppComponentsTest` rather than inventing new fixtures.
- Approval flows block the HTTP worker thread (`IncomingTransfers.requestApproval`, `FtpAuth.requestApproval`). Tests must run the request on a background thread, wait for `pendingRequests`, then accept/decline — see `PolicyAndServerTest` (keep `webUploadApprovalTimeoutMs` short in test policies or the suite hangs).
- Challenge codes rotate after every attempt (web pairing and FTP): always re-read `auth.currentChallenge.answer` immediately before submitting, and pick a *guaranteed-wrong* number (not a fixed `000`).
