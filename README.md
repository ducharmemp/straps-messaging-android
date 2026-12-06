# Straps Android

The Android app imports an app-role pairing through the operating system document picker, confirms the HTTPS relay origin and pair identity, displays received text, and submits replies. Refresh and retry require a foreground button action. The app contains no remote command execution, service, notification permission, background polling, or automatic refresh.

Each inbox row displays `From: <task name>` above the message. The editor sends the task name in the encrypted `from` field of a v2 editor-to-app message. The name must contain 1–8192 UTF-8 bytes and no ASCII control characters (U+0000–U+001F or U+007F). An older v1 message has no `from`; the app displays `Untitled task`. The app preserves the name in its encrypted inbox. Select the row's **Reply** button to address a v1 reply to that row's message ID. Two rows can have the same task name.
## Private state

`WrappedState` encrypts the entire endpoint snapshot with an AndroidKeyStore AES-256-GCM key. The snapshot lives in `Context.noBackupFilesDir`. Each save calls `AtomicFile.startWrite`, writes ciphertext, synchronizes the file descriptor, calls `finishWrite`, checks the persisted ciphertext, and synchronizes the parent directory. The endpoint reserves encryption usage and saves retry ciphertext before network submission. One process-wide executor owns one endpoint client across Activity recreation. A storage failure closes the endpoint client.

Backup and device transfer exclude application state. The window blocks screenshots and recent-task previews. The app does not save the reply composer in Activity instance state. A pending pairing preview remains in process memory across Activity recreation; process death discards the preview. Pairing import cannot replace existing state. Clearing app data requires provisioning a fresh pair and revoking the old credentials; do not reimport an old pairing after state loss. Screen confirmation does not authenticate a pairing file. Obtain the file through a confidential authenticated channel and verify the origin and pair through that channel.

## Toolchain

The project pins JDK 17, Kotlin 2.0.21, Gradle 8.12.1 with the distribution SHA-256 checksum, Android Gradle Plugin 8.8.2, compile/target SDK 35, and build tools 35.0.0. Minimum Android version is API 26.

The app owns its Kotlin codec and endpoint in `app/src/main/kotlin/straps/message/Codec.kt` and `Endpoint.kt`. The [protocol specification](https://github.com/ducharmemp/straps-messaging#message-protocol-v1) lives in `straps-messaging`. The app build does not require a checkout of that repository.

On x86_64 Linux, after you review and accept the [Android SDK license](https://developer.android.com/studio/terms), run `nix develop` from the repository root (use `nix develop "path:$PWD"` while the flake files are untracked). The shell enables SDK license acceptance for this project and includes Android 14 and 15 emulator images. Run `adb version` to check the shell, then `bash gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest` to build both APKs.

Alternatively, from the `straps-messaging-android` repository root, use an Android SDK whose licenses you have accepted yourself:

```sh
ref=github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107
export JAVA_HOME="$(nix eval --raw "$ref#jdk17.outPath")"
export ANDROID_HOME=/path/to/your/android-sdk
nix shell "$ref#jdk17" -c ./gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
```

Verify that `app/build/outputs/apk/debug/app-debug.apk` exists. No release signing identity is included.

## Checks without SDK license acceptance

The alternate source-check build uses the Apache-licensed Android 15 framework artifact published by Robolectric. It compiles the production Android Kotlin sources and instrumentation Java source, then runs JVM pairing, codec, and inbox persistence checks. The codec tests decrypt copies of the Rust `known-answer.json` and `known-answer-v2.json` fixtures from `checks/src/test/resources`. The inbox test receives both versions through a simulated relay and reopens the saved endpoint. This build does not create an APK or execute Android framework, Activity, AtomicFile, or AndroidKeyStore code. Run from the repository root:

```sh
ref=github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107
export JAVA_HOME="$(nix eval --raw "$ref#jdk17.outPath")"
nix shell "$ref#jdk17" -c ./gradlew --no-daemon -c compile.settings.gradle clean test
```

Pass `-Dcounterfactual=NAME` to the same Gradle command to invert a JVM check. Pairing checks accept `bytes`, `pair`, `origin`, `role`, `https`, `limit`, and `malformed`. Message checks accept `v1`, `v2`, `minimum`, `maximum`, `tooLong`, `controls`, `empty`, `missing`, `type`, `surrogate`, `duplicate`, `extra`, `legacyFrom`, `direction`, `version`, `encodeDirection`, `textLimit`, `headerLimit`, `compactLimit`, `reopen`, and `secondMid`. Each invocation must fail at the named assertion. Run without the property afterwards and require a passing result.

## Disposable emulator instrumentation

After building both APKs, install them only on a fresh disposable emulator. Specify the emulator serial for every `adb` command; never use an attached physical device. Run:

```sh
adb -s emulator-5554 install app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w straps.message.android.test/straps.message.android.PrivateStateTest
```

Run on both API 34 and 35 with a portrait Pixel 4 profile and the default docked QWERTY keyboard. Enable the on-screen keyboard even when a hardware keyboard is connected (`adb -s emulator-5554 shell settings put secure show_ime_with_hard_keyboard 1` before the test; substitute the disposable emulator's serial throughout).

Require `result=private state checks passed`, `reply=reply keyboard checks passed`, and `INSTRUMENTATION_CODE: -1`. The runner opens an encrypted inbox with a legacy row and two rows sharing a task name. It selects the second titled row, types with the keyboard, checks the reply controls against the keyboard bounds, and verifies that dismissing the keyboard restores the inbox height. After sending to an unavailable loopback relay, the runner decrypts the saved submission and checks that the v1 reply addresses the second message ID. It deletes its disposable state afterwards.

Pass `-e counterfactual NAME` before the runner name to invert a named assertion: `legacy`, `titles`, `button`, `selection`, `ime`, `input`, `composer`, `send`, `restored`, `routing`, or `replyVersion`. Require a failure naming that assertion and `INSTRUMENTATION_CODE: 0`. Repeat without the argument to verify the passing result.
