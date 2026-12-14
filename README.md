# straps-messaging-android

straps-messaging-android is the Android app for [straps-messaging](https://github.com/ducharmemp/straps-messaging); the phone shows it as Straps Messages. It shows messages from Straps agents, sends your replies, and pairs with up to 16 machines. [Straps](https://github.com/ducharmemp/straps) runs a coding agent inside Neovim; with straps-messaging, the agent can send you updates and ask you questions while you are away from the editor.

The app has no remote command execution, background service, notification permission, background polling or automatic refresh. The phone does not alert you to new messages; open the app and tap `↻` (Refresh inbox) to fetch them. The app contacts only the relay origins of your pairs (each relay's HTTPS address) and opens the relay approval page in the browser. It encrypts its saved state with a key held in the Android keystore (AndroidKeyStore). It makes no paid API calls.

## Requirements

Android 8.0 (API 26) or newer, USB debugging, and a computer that builds the APK. No prebuilt APK exists. The Nix build environment below runs on x86_64 Linux and requires you to accept the Android SDK license.

To set up the relay, the helper and the first pair in order, follow [Get started](https://github.com/ducharmemp/straps-messaging#get-started) in straps-messaging. This README covers the phone side.

## Install on a phone

1. Clone the repository: `git clone https://github.com/ducharmemp/straps-messaging-android`.
2. Review and accept the [Android SDK license](https://developer.android.com/studio/terms). Then, from the repository root on x86_64 Linux, run `nix develop`. The shell enables SDK license acceptance for this project. Run `adb version` to check the shell.
3. Build the app: `bash gradlew --no-daemon :app:assembleDebug`. Verify that `app/build/outputs/apk/debug/app-debug.apk` exists. To build without the Nix shell, see [Toolchain](#toolchain).
4. Enable USB debugging on the phone, connect it, and find its serial with `adb devices`.
5. Run `adb -s SERIAL install app/build/outputs/apk/debug/app-debug.apk`.
6. Verify: `adb -s SERIAL shell pm list packages straps.message.android` prints `package:straps.message.android`.

The APK carries the build machine's debug signing key, so a build signed with another key installs only after you uninstall the app, which deletes its pairs. Never install the instrumentation APK (`app-debug-androidTest.apk`, the emulator test package that [CONTRIBUTING.md](CONTRIBUTING.md) builds) on a phone: it deletes app state.

## Pair and manage machines

On the Messages screen, tap `⋮` (Manage machines). If you have no pairs, tap Manage machines on the empty list. Select Pair with machine and scan the QR code that `straps-message-client pair` prints, or type the relay origin and code (see [the pairing procedure](https://github.com/ducharmemp/straps-messaging#pair-with-a-code)). The app requests camera permission when you select Scan and reports a denial in the status line. To import an app-role pairing file (the `app` object from [Provision a pair manually](https://github.com/ducharmemp/straps-messaging/blob/main/relay/README.md#provision-a-pair-manually), saved as a file), select Import pairing document and choose the file in the system picker.

During pairing the app shows the machine's label, the relay origin (with a warning when it matches none of your pairs), the pair ID and the remaining session time, counting down each second. It disables **Import** when fewer than 30 seconds remain.

After import the app takes these steps:

1. It waits until the relay reports that it stored the app's reply.
2. It shows a number to type on the machine.
3. It asks for the number the machine prints and waits up to 3 minutes for it.
4. It confirms the pair only on a match. A mismatch, a cancel, an expired session or a relay error removes the unconfirmed pair.
5. After a match it shows the approval check value and **Approve on relay**, which copies the check value to the clipboard and opens the relay's approval page with the routes under review. Paste the value there.

The pairing dialogs are modal, and each dialog shown before the pair is confirmed has a cancel button. While a session runs, **Refresh inbox**, **Retry saved submission**, **Send message** and **Remove** report "Finish or cancel the pairing first". The buttons report the same message after **Cancel pairing**, until the current relay request finishes.

The pair list shows only confirmed pairs. Each pair's header (label, origin, pair ID and, for a pair added by code, the check value) is selectable text. Each pair added by code has an **Approve on relay** button that copies the check value and opens the approval page, and every pair has a **Remove** button. A refresh that gets `401` reports "Not approved on relay yet" for that pair.

Removing a machine deletes its history, its session list and any pending message from the phone. Its routes stay registered on the relay, which has no command to remove a route.

## Messages

Tap `↻` (Refresh inbox) from the list or a conversation. Each tap checks every confirmed machine for up to 20 messages apiece. An empty queue or a relay error ends the message check for that machine. The app checks whether it remains in the foreground before each receive and each session list read. If the status reads "Refresh again to check for more messages", tap `↻` again. Tap the status line to read the full report.

The Messages screen lists conversations by most recent activity, then listed sessions that hold no messages. The app shows each conversation's Straps session title as its task name. Search by task name, machine label or message text. Tap a row to open the conversation. The count shows unread messages. The app marks incoming rows read as they come into view. Rows outside the visible area stay unread until you scroll to them.

Tap the task name at the top to switch conversations, or `←` to return to Messages. Each conversation keeps its draft, reply selection and scroll position while you switch. Android discards drafts when it recreates the Activity (the app's screen).

v1, v2 and v3 are versions of the [message protocol](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#message-protocol-v1). Version 1 displays `Untitled task`. Versions 2 and 3 carry the session title in the encrypted `from` field (1–8192 UTF-8 bytes without U+0000–U+001F or U+007F). Each v1 or v2 message starts a separate conversation because neither version carries a thread ID.

The app groups v3 messages, and the v4 messages you send to a session, into conversations by pair and encrypted `thread_id`. The editor generates a random 16-byte `thread_id` for each live Straps session buffer. The ID stays the same when you rename the session, and when Straps continues a long session in a new transcript file in the same buffer. Reopening a saved transcript in a new buffer starts a new conversation. The latest incoming message in a conversation supplies its title, unless the session is on a session list (see [Session list](#session-list)).

## Session list

A machine can publish a list of its live Straps sessions to its relay (the helper's `sync` command; the Neovim extension does not run it yet). Each refresh reads every confirmed machine's list after it checks that machine's messages. The app keeps the list with the newest editor timestamp and ignores one that is not newer, unless the kept list's timestamp is more than 2 hours ahead of the phone's clock. Each listed session appears as a conversation, even before it sends a message, and a listed session's title replaces the title from its messages. When a session leaves the list, its conversation keeps its messages; a conversation with no messages disappears, with its draft. A conversation that holds only your session messages and no listed session is titled `Unlisted session`.

A conversation shows `Live` while its session is on a list that is from −24 hours to under 2 hours old by the phone's clock. Otherwise it shows how old the list is, or that the list's clock is ahead of the phone's. A refresh that cannot read a list reports `LABEL session list: REASON` and keeps the list it has. A relay older than the session list feature answers `404` or `405`; the app then keeps the list it has, if any, and reports no error.

## Replies

The composer quotes the latest incoming message by default. Tap Reply under a message to select it and open the keyboard. A nonempty draft keeps its quote when a new message arrives. Clearing the draft returns the quote to the latest message unless you selected Reply. Tap the quote to return to the latest incoming message. Enter a nonblank reply of up to 8192 UTF-8 bytes without NUL and tap `↑` (Send message).

**To answer a particular question, select Reply under that question.** The app sends the message on the selected pair with `reply_to` set to the quoted message's `mid` (message ID): a v4 session message in a `Live` conversation, and a v1 reply elsewhere. Each question waits for its own message ID, even when several questions share a conversation. The current Neovim extension accepts only v1 answers to its questions; no conversation is `Live` until it publishes session lists.

A `Live` conversation has a composer even when it holds no incoming message. A message sent there is a v4 session message: it names the session's `thread_id`. When the conversation holds an incoming message, the message also carries `reply_to` with the quoted message's `mid`, which is the latest incoming message unless you select another. The app decides between the v4 and v1 composer each time it draws the conversation, and checks the list's age again when you tap `↑`: if the list has passed 2 hours, it sends nothing and asks you to refresh. The app numbers each v4 message from the machine's send counter and stamps it with the phone's clock before it encrypts it. The helper's `sync` command reports a session message as undeliverable when the phone's clock differs from the editor's by more than 24 hours, so set the phone to take its time from the network. A conversation that is not `Live` keeps the v1 reply composer when it holds an incoming message, and has no composer otherwise.

The app saves each reply or session message before contacting the relay. A Pending message blocks further sends to that machine across all conversations. Tap Retry saved submission to retry every machine's pending message with its original ID and ciphertext. A successful retry changes the same history row to Submitted. Submitted means the relay accepted the message. It does not confirm that the editor read it.

## Upgrading

Update the app before the helper and the Neovim extension. The procedure and its verification step are in [Upgrading](https://github.com/ducharmemp/straps-messaging#upgrading). Once the app saves a session list or sends a session message, an older app cannot load its saved state; reinstalling an older build then requires clearing app data, which deletes every pair.

## Private state

The app encrypts its saved state with an AndroidKeyStore AES-256-GCM key. Backup and device transfer exclude application state. The window and the pairing dialogs block screenshots and recent-task previews. The app does not save the reply composer or the typed pairing code in Activity instance state. A pairing session and a pending file preview remain in process memory across Activity recreation; process death ends them, and the next start removes any unconfirmed pair.

Clearing app data deletes every pair. Pair each machine again; do not reimport an old pairing after state loss. The relay keeps the old routes and their send and receive credentials, and has no command to remove a route or revoke its credentials. For a route in the relay's static JSON config, the relay operator can replace the credentials by restarting the relay with new token digests ([Configure and run without the NixOS module](https://github.com/ducharmemp/straps-messaging/blob/main/relay/README.md#configure-and-run-without-the-nixos-module)).

Before an import, the **Confirm trusted pairing** dialog shows the file's relay origin and pair ID. Checking them on screen does not prove who made the file. Get the file through a channel that only you can read and that proves who sent it, and check the origin and pair ID through that channel. Scan or type a pairing code only from a machine you control: a code from someone else's machine pairs the phone with that machine, and its label can imitate one of yours.

[Private state](CONTRIBUTING.md#private-state) in CONTRIBUTING.md describes the storage format, the save sequence, migration and the label rules.

## Toolchain

The project pins JDK 17, Kotlin 2.0.21, Gradle 8.12.1 with the distribution SHA-256 checksum, Android Gradle Plugin 8.8.2, compile/target SDK 35, and build tools 35.0.0. Minimum Android version is API 26.

The [protocol specification](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#message-protocol-v1) and [pairing protocol](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#pairing-protocol-v1) live in straps-messaging. The app build does not require a clone of that repository.

On x86_64 Linux, after you review and accept the [Android SDK license](https://developer.android.com/studio/terms), run `nix develop` from the repository root. The shell enables SDK license acceptance for this project and includes the Android 8.0 (API 26), 14 and 15 platforms with emulator images. Run `adb version` to check the shell, then `bash gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest` to build both APKs. Run `bash gradlew --no-daemon :app:lintDebug` and expect `0 errors` at the end of `app/build/reports/lint-results-debug.txt`; lint reports framework calls that need a newer API level than the minimum, API 26.

Alternatively, from the `straps-messaging-android` repository root, use an Android SDK whose licenses you have accepted yourself:

```sh
ref=github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107
export JAVA_HOME="$(nix eval --raw "$ref#jdk17.outPath")"
export ANDROID_HOME=/path/to/your/android-sdk
nix shell "$ref#jdk17" -c bash gradlew --no-daemon :app:assembleDebug :app:assembleDebugAndroidTest
```

Verify that `app/build/outputs/apk/debug/app-debug.apk` exists. No release signing identity is included.

## Development

See [CONTRIBUTING.md](CONTRIBUTING.md) for the source checks that need no SDK license and for the emulator instrumentation tests.
