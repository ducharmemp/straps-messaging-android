# Straps Android

The Android app pairs with up to 16 editor machines, displays received text, and submits replies. Pair a machine with **Pair with machine**: scan the QR code that `straps-message-client pair` prints, or type the relay origin and the code (see [the pairing procedure](https://github.com/ducharmemp/straps-messaging#pair-with-a-code)). The app can also import an app-role pairing file through the operating system document picker. Refresh and retry require a foreground button action and cover every confirmed pair. The app contains no remote command execution, service, notification permission, background polling, or automatic refresh. It asks for the camera permission only when you select **Scan**, and reports a denied permission in the status line.

During pairing the app shows the machine's label, the relay origin (with a warning when it matches none of your pairs), the pair ID and the remaining session time, counting down each second, and disables **Import** when fewer than 30 seconds remain. After import it waits until the relay reports that it stored the app's reply, then shows a number to type on the machine, then asks for the number the machine prints and waits up to 3 minutes for it. It confirms the pair only on a match; a mismatch, a cancel, an expired session or a relay error removes the unconfirmed pair. Each dialog shown before the pair is confirmed has a cancel button. The pairing dialogs are modal. While a session runs, including after **Cancel pairing** while the current relay request finishes, **Refresh inbox**, **Retry saved submission**, **Send reply** and **Remove** report "Finish or cancel the pairing first". After a match the app shows the approval check value and **Approve on relay**, which opens the relay's approval page with the routes under review. The pair list shows only confirmed pairs. Each pair added by code shows its check value and an **Approve on relay** button, and every pair has a **Remove** button. Removing a pair leaves its relay routes registered. A refresh that gets `401` reports "Not approved on relay yet" for that pair.

Each inbox row displays `Machine: <label>` and then `From: <task name>` above the message. The editor sends the task name in the encrypted `from` field of a v2 editor-to-app message. The name must contain 1–8192 UTF-8 bytes and no ASCII control characters (U+0000–U+001F or U+007F). An older v1 message has no `from`; the app displays `Untitled task`. The app preserves the name in its encrypted inbox. Select the row's **Reply** button to address a v1 reply to that row's message ID. Two rows can have the same task name.
## Private state

`WrappedState` encrypts the entire endpoint snapshot with an AndroidKeyStore AES-256-GCM key. The snapshot lives in `Context.noBackupFilesDir`. Each save calls `AtomicFile.startWrite`, writes ciphertext, synchronizes the file descriptor, calls `finishWrite`, checks the persisted ciphertext, and synchronizes the parent directory. The endpoint reserves encryption usage and saves retry ciphertext before network submission. One process-wide endpoint client survives Activity recreation. A worker executor runs inbox operations and a separate pairing executor runs the pairing session; the client's methods are synchronized, so their calls never overlap. A storage failure closes the endpoint client.

Backup and device transfer exclude application state. The window and the pairing dialogs block screenshots and recent-task previews. The app does not save the reply composer or the typed pairing code in Activity instance state. A pairing session and a pending file preview remain in process memory across Activity recreation; process death ends them, and the next start removes any unconfirmed pair. State version 2 holds a list of pairs with labels, confirmation flags and the non-secret route records; the app migrates version 1 state to one pair labeled `Editor`. A new label must not start or end with a space, hold two spaces in a row, or contain a character that renders nothing (see the pairing protocol's label rules). Loading saved state checks only the original excluded list and exact-string uniqueness, so labels saved before these rules, or that differ only by case, still load. Labels are unique after Unicode compatibility normalization (NFKC) and lowercase mapping; the app does not apply full Unicode case folding, so `STRASSE` and `straße` stay distinct. A new pair must not reuse any pair ID, route ID, token or key of an existing pair. Clearing app data requires pairing each machine again and revoking the old credentials; do not reimport an old pairing after state loss. Screen confirmation does not authenticate a pairing file. Obtain the file through a confidential authenticated channel and verify the origin and pair through that channel. Scan or type a pairing code only from a machine you control: a code from someone else's machine pairs the phone with that machine, and its label can imitate one of yours.

## Toolchain

The project pins JDK 17, Kotlin 2.0.21, Gradle 8.12.1 with the distribution SHA-256 checksum, Android Gradle Plugin 8.8.2, compile/target SDK 35, and build tools 35.0.0. Minimum Android version is API 26.

The app owns its Kotlin codec, endpoint and pairing session in `app/src/main/kotlin/straps/message/Codec.kt`, `Endpoint.kt` and `PairingSession.kt`. Pairing uses BouncyCastle `bcprov-jdk18on` 1.87 for ML-KEM-768, X25519 and HKDF, and ZXing core 3.5.4 to decode QR codes. The [protocol specification](https://github.com/ducharmemp/straps-messaging#message-protocol-v1) and [pairing protocol](https://github.com/ducharmemp/straps-messaging#pairing-protocol-v1) live in `straps-messaging`. The app build does not require a checkout of that repository.

On x86_64 Linux, after you review and accept the [Android SDK license](https://developer.android.com/studio/terms), run `nix develop` from the repository root (use `nix develop "path:$PWD"` while the flake files are untracked). The shell enables SDK license acceptance for this project and includes the Android 8.0 (API 26), 14 and 15 platforms with emulator images. Run `adb version` to check the shell, then `bash gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest` to build both APKs. Run `bash gradlew --no-daemon :app:lintDebug` and expect `0 errors` at the end of `app/build/reports/lint-results-debug.txt`; lint reports framework calls that need a newer API level than the minimum, API 26.

Alternatively, from the `straps-messaging-android` repository root, use an Android SDK whose licenses you have accepted yourself:

```sh
ref=github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107
export JAVA_HOME="$(nix eval --raw "$ref#jdk17.outPath")"
export ANDROID_HOME=/path/to/your/android-sdk
nix shell "$ref#jdk17" -c ./gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
```

Verify that `app/build/outputs/apk/debug/app-debug.apk` exists. No release signing identity is included.

## Checks without SDK license acceptance

The alternate source-check build uses the Apache-licensed Android 15 framework artifact published by Robolectric. It compiles the production Android Kotlin sources and instrumentation Java source, then runs JVM pairing, codec, and inbox persistence checks. The codec tests decrypt copies of the Rust `known-answer.json` and `known-answer-v2.json` fixtures from `checks/src/test/resources`. The pairing tests reproduce the Rust `pairing-known-answer.json` session, run every negative case except the editor-side m2 cases, and run app sessions against a simulated relay, including relay faults, a wrong machine number, and multi-pair state. The inbox test receives both versions through a simulated relay and reopens the saved endpoint. This build does not create an APK or execute Android framework, Activity, AtomicFile, or AndroidKeyStore code. Run from the repository root:

```sh
ref=github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107
export JAVA_HOME="$(nix eval --raw "$ref#jdk17.outPath")"
nix shell "$ref#jdk17" -c ./gradlew --no-daemon -c compile.settings.gradle clean test -Dprotocol.fixtures="$PWD/../straps-message-protocol/rust/tests/fixtures"
cmp checks/src/test/resources/pairing-known-answer.json ../straps-message-protocol/rust/tests/fixtures/pairing-known-answer.json
```

`-Dprotocol.fixtures` names the Rust fixture directory; the `pairingFixtureCopy` check fails when the copy differs and reports that it skipped when the property is unset. Pass `-Dcounterfactual=NAME` to the same Gradle command to invert a JVM check. Pairing session and multi-pair checks use names starting with `pairing` and `multi` (see `PairingTest.kt`); fixture cases use `pairing-` followed by the fixture case name. Pairing document checks accept `bytes`, `pair`, `origin`, `role`, `https`, `limit`, and `malformed`. Message checks accept `v1`, `v2`, `minimum`, `maximum`, `tooLong`, `controls`, `empty`, `missing`, `type`, `surrogate`, `duplicate`, `extra`, `legacyFrom`, `direction`, `version`, `encodeDirection`, `textLimit`, `headerLimit`, `compactLimit`, `reopen`, and `secondMid`. Each invocation must fail at the named assertion. Run without the property afterwards and require a passing result.

## Install on a phone

Build `app-debug.apk` as above. Enable USB debugging on the phone, connect it, and find its serial with `adb devices`. Run `adb -s SERIAL install app/build/outputs/apk/debug/app-debug.apk`, then verify with `adb -s SERIAL shell pm list packages straps.message.android` and expect `package:straps.message.android`. The APK carries the build machine's debug signing key, so a build signed with another key installs only after you uninstall the app, which deletes its pairs. Never install the instrumentation APK on a phone: it deletes app state.

## Disposable emulator instrumentation

Install the instrumentation APK and the app APK it tests only on a fresh disposable emulator. Specify the emulator serial for every `adb` command; never use an attached physical device. Run:

```sh
adb -s emulator-5554 install app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w straps.message.android.test/straps.message.android.PrivateStateTest
```

Run on API 26, 34 and 35 with a portrait Pixel 4 profile and the default docked QWERTY keyboard. Create the API 26 emulator with `avdmanager create avd -n api26 -k "system-images;android-26;google_apis;x86_64" -d pixel_4` and start it with `emulator -avd api26 -no-window -no-snapshot`. Enable the on-screen keyboard even when a hardware keyboard is connected (`adb -s emulator-5554 shell settings put secure show_ime_with_hard_keyboard 1` before the test; substitute the disposable emulator's serial throughout).

Require `result=private state checks passed`, `pairing=pairing checks passed`, `reply=reply keyboard checks passed` (API 26 reports `reply=skipped: keyboard measurements require API 30+`), and `INSTRUMENTATION_CODE: -1`. The pairing checks run the BouncyCastle ML-KEM and X25519 known-answer session on the device, open m3 and seal m4 with the device's AES-GCM provider, check both numbers, and decode a QR code rendered to a bitmap through the scanner's decode path in normal and inverted colors and with a row stride wider than the image. Live camera capture is not tested. The runner opens an encrypted inbox with a legacy row and two rows sharing a task name. It selects the second titled row, types with the keyboard, checks the reply controls against the keyboard bounds, and verifies that dismissing the keyboard restores the inbox height. After sending to an unavailable loopback relay, the runner decrypts the saved submission and checks that the v1 reply addresses the second message ID. It deletes its disposable state afterwards.

Pass `-e counterfactual NAME` before the runner name to invert a named assertion: `pairingDeviceKat`, `pairingDeviceCipher`, `pairingDeviceNumbers`, `pairingDeviceQr`, `pairingDeviceQrInverted`, `pairingDeviceQrStride`, `pairingDeviceState` (any API level), or, on API 30 and later, `legacy`, `titles`, `button`, `selection`, `ime`, `input`, `composer`, `send`, `restored`, `routing`, or `replyVersion`. Require a failure naming that assertion and `INSTRUMENTATION_CODE: 0`. Repeat without the argument to verify the passing result.
