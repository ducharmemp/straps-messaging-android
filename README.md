# straps-messaging-android

straps-messaging-android is the Android app for [straps-messaging](https://github.com/ducharmemp/straps-messaging); the phone shows it as Straps Messages. It shows messages from Straps agents, sends your replies, and pairs with up to 16 machines. [Straps](https://github.com/ducharmemp/straps) runs a coding agent inside Neovim; with straps-messaging, the agent can send you updates and ask you questions while you are away from the editor.

The app checks for messages in the background once you confirm a machine. Tap `⋮` (Manage machines) to open the Machines screen, where you change refresh settings and enable notifications. The app contacts only the relay origins of your pairs (each relay's HTTPS address) and opens the relay approval page, and links you choose to open, in the browser. It encrypts the endpoint snapshot with a key held in the Android keystore (AndroidKeyStore). It makes no paid API calls.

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

The pair list shows only confirmed pairs. Each pair's header (label, origin, pair ID and, for a pair added by code, the check value) is selectable text. Each pair added by code has an **Approve on relay** button that copies the check value and opens the approval page, and every pair has a **Remove** button. A foreground refresh that gets `401` reports "Not approved on relay yet" for that pair.

Removing a machine deletes its history, its session list and any pending message from the phone. Its routes stay registered on the relay, which has no command to remove a route.

## Messages

The app checks each confirmed machine for up to 20 messages per refresh. It starts a check every five seconds while idle on the Messages screen or in a conversation. Tap `↻` (Refresh inbox) to check sooner. An empty queue or a relay error ends the message check for that machine. If the status reads "Refresh again to check for more messages", wait for the next check or tap `↻` again. Tap the status line to read the full report.

### Background refresh

On the Messages screen, tap `⋮` (Manage machines) to open the Machines screen. **Tap Enable notifications to receive alerts on Android 13 and later.** Grant permission when Android asks. Send a test message from a confirmed machine with the app in the background. Tap the alert to open the conversation. Alerts omit message contents and stay off the lock screen. Without notification permission, refresh still saves messages. If Android stops the app between saving and posting an alert, check the inbox for unread messages.

- Periodic refresh requests a check every 15 minutes when the phone has a network connection. Android can delay the check. Tap Turn off periodic refresh to opt out.
- Tap Start live refresh to check again five seconds after each background check finishes. Tap Stop on the service notification or Stop live refresh in Machines to end the session. Live refresh uses more battery and data. Android 15 limits background data sync time. Start another session from Machines after a timeout.
- To stop all background checks, turn off periodic refresh and stop live refresh. A request in progress can finish.

The Messages screen lists conversations by most recent activity, then listed sessions that hold no messages. The app shows each conversation's Straps session title as its task name. Search by task name, machine label or message text. Tap a row to open the conversation. The count shows unread messages. The app marks incoming rows read as they come into view. Rows outside the visible area stay unread until you scroll to them.

Tap the task name at the top to switch conversations, or `←` to return to Messages. Each conversation keeps its draft, reply selection and scroll position while you switch. Android discards drafts when it recreates the Activity (the app's screen).

v1, v2 and v3 are versions of the [message protocol](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#message-protocol-v1). Version 1 displays `Untitled task`. Versions 2 and 3 carry the session title in the encrypted `from` field (1–8192 UTF-8 bytes without U+0000–U+001F or U+007F). Each v1 or v2 message starts a separate conversation because neither version carries a thread ID.

The app groups v3 messages, and the v4 messages you send to a session, into conversations by pair and encrypted `thread_id`. With the extension's `session_sync` option on, which straps-suite sets, the Neovim extension gives each session buffer a random 16-byte `thread_id`, so reopening a saved transcript starts a new conversation. With `session_sync` off, the extension derives the `thread_id` from the transcript's path, so reopening a saved transcript continues its conversation. In that case an ephemeral session, a session that messages the phone before its transcript is on disk, and a buffer whose path ID another session buffer already holds get a random 16-byte ID. A buffer keeps its first ID while it exists: the ID stays the same when you rename the session, and when Straps continues a long session in a new transcript file in the same buffer. Reopening that new transcript later starts a new conversation. The latest incoming message in a conversation supplies its title, unless the session is on a session list (see [Session list](#session-list)).

### Markdown

The app renders Markdown in assistant and agent messages: headings, bold, italic, strikethrough, lists, quotes, code, tables and links. Long press to select text within one block. Swipe a code block or table sideways to read long lines. The block returns to its left edge when the app redraws the conversation: after a new message, a session list change, a send, a retry or a tap on Refresh inbox, and when you reopen the conversation or return to the app.

**Permission requests, questions, closed requests and messages sent with `:MessengerSend` show the exact text the editor sent.** Your own messages, conversation previews, reply quotes and search also use the source text.

- Tap an underlined link to see its full destination, then tap Open in browser. Only `http` and `https` links with printable ASCII destinations open. The app shows other destinations in parentheses after the link text.
- The app does not download images. An image with an `http` or `https` destination appears as a link with its description, or with its destination when it has no description. An image inside an `http` or `https` link opens that link's destination.
- HTML tags appear as text.
- The app counts table cells from the start of the message. The table that takes the count past 500, and each later table, appears as source text. A table also appears as source text when a row has more cells than the header. In a message with a table of more than 10,000 cells, table rows appear as ordinary text.
- A message appears as source text when it exceeds 16,384 characters, 500 `[` characters, 200 separate blocks or 1,000 style ranges. Lists and quotes stop indenting after six levels.
- Link reference definitions, such as `[docs]: https://example.com`, stay visible as text.

## Session list

A machine can publish a list of its live Straps sessions to its relay (the Neovim extension runs the helper's `sync` command when its `inbound_sessions` option is on; straps-suite turns it on). Each refresh reads every confirmed machine's list after it checks that machine's messages. The app keeps the list with the newest editor timestamp and ignores one that is not newer, unless the kept list's timestamp is more than 2 hours ahead of the phone's clock. Each listed session appears as a conversation, even before it sends a message, and a listed session's title replaces the title from its messages. When a session leaves the list, its conversation keeps its messages; a conversation with no messages disappears, with its draft. A conversation that holds only your session messages and no listed session is titled `Unlisted session`.

A conversation shows `Live` while its session is on a list that is from −24 hours to under 2 hours old by the phone's clock. Otherwise it shows how old the list is, or that the list's clock is ahead of the phone's. A foreground refresh that cannot read a list reports `LABEL session list: REASON` and keeps the list it has. A relay older than the session list feature answers `404` or `405`; the app then keeps the list it has, if any, and reports no error.

## Session prompts

Your messages from the editor and phone appear on the right. Assistant replies appear on the left. Only phone submissions show Pending or Submitted.

**Tap the subagent count in a parent chat to inspect delegated work.** Each row shows the child session title and activity status. Open requests stay in the count after you read them. Tap a child to inspect its messages or answer a request. Back returns to the parent and its draft. Send ordinary messages from the parent chat.

Search includes child messages and lists their parent. A subagent question or permission request can trigger an alert that opens the child chat. Routine child messages count as unread without sending an alert. Until the app receives the relationship from the editor, it treats each session as a separate conversation. If the parent is missing, the child remains accessible from the inbox.
With session sharing enabled in the editor, conversations include editor messages, agent responses and prompts. The app waits for all parts of a message before showing it. Tap **Review and answer** to read the prompt from the start. Check the machine and session title before choosing an action. **An approval can let the editor run a command or change files on the paired machine.** Tap a numbered choice to submit it. When the prompt accepts text, type in the Answer field and tap Send answer. The app keeps your chat draft separate.

The app removes the controls when it saves your answer or receives a notice that the prompt closed. Submitted means the relay accepted your answer. If someone answered in the editor first, the editor can reject the phone's answer. A shared session uses its thread ID for chat and answers even when the machine omits the session from its list of up to 64 sessions. The app reserves the prefixes `STRAPS/1 ` and `STRAPS-ANSWER/1 ` for session messages and decisions.
## Replies

The composer quotes the latest incoming message by default. Tap Reply under a message to select it and open the keyboard. A nonempty draft keeps its quote when a new message arrives. Clearing the draft returns the quote to the latest message unless you selected Reply. Tap the quote to return to the latest incoming message. Enter a nonblank reply of up to 8192 UTF-8 bytes without NUL and tap `↑` (Send message).

For an older question without Review and answer, select Reply under the question. The app sets `reply_to` to the quoted message's `mid` (message ID). The Neovim extension answers no question from such a reply. A v1 reply appears in `:MessengerInbox`, and a v4 reply enters its session as chat when that session is open in a Neovim with `inbound_sessions` on; otherwise it stays in `:MessengerInbox`.

A `Live` conversation has a composer even when it holds no incoming message. The app sends v4 messages to live and shared sessions. In other conversations, the app sends v1 replies and hides the composer when there is no incoming message. If a listed session without shared messages passes the two-hour limit while you type, refresh before sending. The app numbers each v4 message from the machine's send counter and stamps it with the phone's clock before it encrypts it. The helper's `sync` command reports a session message as undeliverable when the phone's clock differs from the editor's by more than 24 hours, so set the phone to take its time from the network.

The app saves each reply or session message before contacting the relay. A Pending message blocks further sends to that machine across all conversations. Tap Retry saved submission to retry every machine's pending message with its original ID and ciphertext. A successful retry changes the same history row to Submitted. Submitted means the relay accepted the message. It does not confirm that the editor read it.

## Upgrading

Update the app before the helper and the Neovim extension. The procedure and its verification step are in [Upgrading](https://github.com/ducharmemp/straps-messaging#upgrading). Once the app saves a session list or sends a session message, an older app cannot load its saved state; reinstalling an older build then requires clearing app data, which deletes every pair.

## Private state

The app encrypts the endpoint snapshot with an AndroidKeyStore AES-256-GCM key. The app stores the periodic refresh setting and whether it requested notification permission in separate Android preferences. Backup and device transfer exclude application state. The window and the pairing dialogs block screenshots and recent-task previews. The app does not save the reply composer or the typed pairing code in Activity instance state. A pairing session and a pending file preview remain in process memory across Activity recreation; process death ends them, and the next start removes any unconfirmed pair.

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

## License

MIT. See [LICENSE](LICENSE).
