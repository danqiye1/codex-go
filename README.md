# Codex Go

A native mobile client for a self-hosted Codex app-server. Kotlin Multiplatform shares the protocol, conversation state, persistence contract, and recovery logic. Android uses Jetpack Compose; iOS uses SwiftUI.

## Install on Android

Download the APK from [GitHub Releases](https://github.com/danqiye1/codex-go/releases), transfer it to your Android phone, and open it to install. The signed release build requires Android 8.0 or later and a `wss://` app-server endpoint with a trusted TLS certificate. Follow your phone's installation prompts for apps downloaded outside Google Play.

If you installed an earlier debug build, uninstall it once before installing the release build because it uses a different signing key. Subsequent releases signed with the same release key can update the app in place. Hosted releases deliver full APK updates; the app does not yet check for new releases automatically.

## First milestone

- Connect to a host with an authenticated WebSocket.
- List and paginate conversations; create a conversation in a host repository or resume an existing one.
- Send prompts and stream agent messages, commands, output, and file changes.
- Approve a command or file change once, deny it, or stop the turn.
- Interrupt an active turn.
- Reconnect with backoff, reload authoritative history, and recover replayed approvals.
- Cache the last host, thread list, and selected conversation for offline viewing.
- Preserve an ambiguous prompt across process restarts without automatically resending it.

The compatibility baseline is **Codex CLI 0.172.0**. WebSocket transport is experimental. This is a personal, single-host client; the execution environment, repository, model credentials, and tool configuration stay on the host.

## Build

Use JDK 21. The checked-in Gradle wrapper pins Gradle 8.14.3 and verifies the distribution checksum. Dependency versions are pinned in `gradle/libs.versions.toml`.

### Shared tests without a mobile SDK

```sh
./gradlew -PcoreOnly :shared:jvmTest
```

The tests cover handshake ordering, connection validation, streaming reconciliation, approvals with numeric/string IDs, pagination, interruption, disconnects, timeouts, cache restoration, host isolation, and recovery races. No OpenAI credentials or model calls are required.

### Android

Install Android SDK platform 36 and build tools 35.0.0, then open the repository in Android Studio. Configure the SDK with `ANDROID_HOME` or an untracked `local.properties` containing `sdk.dir=/absolute/path/to/sdk`.

```sh
./gradlew :androidApp:assembleDebug :androidApp:lintDebug
./gradlew :androidApp:installDebug
```

Android 8.0 / API 26 or later is required. Debug builds allow cleartext WebSockets only after the development switch is enabled in the app; release builds disable cleartext traffic. Tokens are encrypted with an Android Keystore AES-GCM key, bound to their endpoint, and excluded from backup.

### Signed Android releases

For the first release only, generate a private signing identity:

```sh
python3 scripts/create-signing-key.py
```

Back up **both** `.signing/codex-go-release.p12` and `.signing/signing.json` to private storage. Reuse these files for every subsequent release. Neither file is committed or uploaded to GitHub Releases. Losing the key prevents future APKs from updating existing installations.

Build and validate the release APK with JDK 21 and the Android SDK configured:

```sh
python3 scripts/build-release.py
```

The helper runs shared tests, release lint, and release assembly. It reads local `.signing/signing.json` or the four `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD` environment variables. Output: `androidApp/build/outputs/apk/release/androidApp-release.apk`.

Before each later release, increase `versionCode` and update `versionName` in `androidApp/build.gradle.kts`. Commit the source and create a matching version tag. Publish only the signed APK and its checksum; never attach signing files. A SHA-256 checksum lets users verify the downloaded APK.

### iOS

On an Apple Silicon Mac with Xcode and JDK 21, open `iosApp/CodexGo.xcodeproj` and select the **CodexGo** scheme. Choose your signing team for a physical device. Xcode's first build invokes Gradle to create and link the shared framework; no separate project generator is required. Ensure Xcode can find `JAVA_HOME` (for example by launching Xcode from a configured shell).

```sh
xcodebuild -project iosApp/CodexGo.xcodeproj -scheme CodexGo \
  -configuration Debug -sdk iphonesimulator \
  -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build
```

iOS 17 or later is required. The project targets ARM64 devices and Apple Silicon simulators. Tokens use Keychain with `WhenUnlockedThisDeviceOnly`; debug-only transport exceptions permit local development. Release uses the normal App Transport Security policy.

## Run a host

Install and authenticate Codex 0.172.0 on the computer that holds your repositories. Confirm its normal CLI works before connecting the app. Create a high-entropy token in a private file:

```sh
python3 scripts/create-token.py /absolute/private/path/app-server.token
codex app-server --listen ws://127.0.0.1:4500 \
  --ws-auth capability-token \
  --ws-token-file /absolute/private/path/app-server.token
```

Keep the listener on loopback and forward it through your authenticated TLS reverse proxy. Configure WebSocket upgrades, pass through `Authorization`, and use a certificate trusted by the phone. Connect the app to `wss://your-host` and paste the file's token into the Bearer token field. WebSocket authentication and Codex's upstream model authentication are separate.

For an Android emulator on the same computer, explicitly bind the development listener to a reachable interface, restrict access to your development network, and use `ws://10.0.2.2:4500` in a debug app with development access enabled. For an iOS simulator on the same Mac, `ws://127.0.0.1:4500` works in Debug. A physical phone needs a host it can reach; its own `localhost` refers to the phone.

Choose **Open conversations**, or **New conversation** and enter an absolute repository path **on the server**. Select a thread, send a prompt, and respond to approval cards when they appear. **Stop turn** sends `turn/interrupt`; disconnecting or backgrounding the phone does not send an interrupt.

## Recovery behavior

The shared client initializes each connection, refreshes the thread list, rejoins the selected thread, and paginates its turns/items before enabling Send. It buffers notifications during hydration and uses receive-order snapshot boundaries to avoid appending a delta already present in a snapshot. Completed items replace streamed drafts.

When an acknowledgement is lost, the server may already be executing the prompt. The client saves that prompt and its thread ID **before** transmission, never retries `turn/start`, and displays a delivery warning after reconnect. Open the affected conversation, inspect its recovered history, and tap **I've checked the conversation** to dismiss the warning. This is an explicit acknowledgement, not a resend. Typed drafts are not persisted.

Approval IDs are connection-scoped. Cached approvals are discarded on disconnect; only requests replayed by the host can be answered. Unsupported server-initiated requests return JSON-RPC `-32601` and show an error rather than silently hanging. Only command and file-change approvals are implemented in this milestone; interactive tool forms, login flows, and additional permission grants are not implemented.

Foregrounding an already-connected app reconnects and reloads history. Backgrounding closes the mobile connection. Whether a host turn continues without any connected client depends on the server version and its configuration; the client always reconciles the resulting host state. There is no push service or guaranteed background socket. After six consecutive connection failures, use Reconnect.

The local snapshot contains conversation text and command output in the app's private storage. Tokens are stored separately in native credential storage. Changing hosts clears the active local conversation; this release retains one host snapshot.

## Protocol and checks

`protocol/codex-0.172.0.schema.json` contains the versioned schemas used by this implementation, generated from the installed CLI. Kotlin models decode only fields the client consumes and tolerate additional fields and unknown item types. See `protocol/README.md` for regeneration.

A read-only live smoke test verifies authenticated transport, initialization, thread listing, and reconnect against a running host:

```sh
export CODEX_SMOKE_URL=ws://127.0.0.1:4500
read -r -s CODEX_SMOKE_TOKEN
export CODEX_SMOKE_TOKEN
./gradlew -PcoreOnly :shared:liveSmoke
unset CODEX_SMOKE_TOKEN
```

The smoke test makes no model calls and does not resume or modify existing threads. The CI workflow runs the shared tests, Android assembly/lint, and an unsigned iOS simulator build. See [the app-server guide](https://developers.openai.com/codex/app-server) for the upstream protocol.
