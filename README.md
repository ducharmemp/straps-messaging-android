# straps-messaging-android

straps-messaging-android is the Android app for [straps-messaging](https://github.com/ducharmemp/straps-messaging); the phone shows it as Straps Messages. It shows messages from Straps agents, sends your replies, shows the CPU, memory and network use of your machines, and pairs with up to 16 machines. [Straps](https://github.com/ducharmemp/straps) runs a coding agent inside Neovim; with straps-messaging, the agent can send you updates and ask you questions while you are away from the editor.

The app checks for messages in the background once you confirm a machine. Tap `⋮` (Settings) to open the Settings screen, where you pair and remove machines, change refresh settings and enable notifications. The app contacts only the relay origins of your pairs (each relay's HTTPS address) and opens the relay approval page, and links you choose to open, in the browser. It encrypts pairs, keys and pending sends with a key held in the Android keystore (AndroidKeyStore), and keeps received records in a private database that backups exclude. It makes no paid API calls.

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

On the Messages or Machines screen, tap `⋮` (Settings). If you have no pairs, tap Open settings on the empty list. Select Pair with machine and scan the QR code that `straps-message-client pair` prints, or type the relay origin and code (see [the pairing procedure](https://github.com/ducharmemp/straps-messaging#pair-with-a-code)). The app requests camera permission when you select Scan and reports a denial in the status line. To import an app-role pairing file (the `app` object from [Provision a pair manually](https://github.com/ducharmemp/straps-messaging/blob/main/relay/README.md#provision-a-pair-manually), saved as a file), select Import pairing document and choose the file in the system picker.

During pairing the app shows the machine's label, the relay origin (with a warning when it matches none of your pairs), the pair ID and the remaining session time, counting down each second. It disables **Import** when fewer than 30 seconds remain.

After import the app takes these steps:

1. It waits until the relay reports that it stored the app's reply.
2. It shows a number to type on the machine.
3. It asks for the number the machine prints and waits up to 3 minutes for it.
4. It confirms the pair only on a match. A mismatch, a cancel, an expired session or a relay error removes the unconfirmed pair.
5. After a match it shows the approval check value and **Approve on relay**, which copies the check value to the clipboard and opens the relay's approval page with the routes under review. Paste the value there.

The pairing dialogs are modal, and each dialog shown before the pair is confirmed has a cancel button. While a session runs, **Refresh inbox**, **Retry saved submission**, **Send message** and **Remove** report "Finish or cancel the pairing first". The buttons report the same message after **Cancel pairing**, until the current relay request finishes.

The pair list shows only confirmed pairs. Each pair's header (label, origin, pair ID and, for a pair added by code, the check value) is selectable text. Each pair added by code has an **Approve on relay** button that copies the check value and opens the approval page, and every pair has a **Remove** button. A check that gets `401` reports "Not approved on relay yet" for that pair.

Removing a machine deletes its records, its session list and any pending message from the phone. Its routes stay registered on the relay, which has no command to remove a route. The app keeps the removed pair's ID and refuses to add that pair again, by file or by code, with "this pair was removed from this phone; pair again from the machine": the removal deleted the pair's send and receive counters, and reusing its keys without them would weaken replay protection. To use the machine again, run `straps-message-client pair` on it and pair with the new code, which creates a new pair with new keys.

## Messages

While the Messages screen, the Machines screen or a conversation is open, the app holds one request open per confirmed machine. The relay answers when a message arrives, or after 8 seconds with nothing, and the app then asks again. Each answer carries up to 32 envelopes, which the app saves together before it acknowledges them. After a relay error the app waits 5 seconds, then doubles the wait after each further error up to 60 seconds. Tap `↻` (Refresh inbox) to end that wait. When the status line is empty or shows an earlier check report, the app writes each machine whose check fails there; `↻` shows the failures at any time. Tap the status line to read the full report. The app stops checking while a pairing runs, while a confirmation dialog is open and on the Settings screen. A check that finishes while the Settings screen is open shows its result when you leave Settings. The app deletes records 30 days after it received them, at most once a day, and never deletes a Pending message or an open request.

### Background refresh

On the Messages or Machines screen, tap `⋮` to open Settings. **Tap Enable notifications to receive alerts on Android 13 and later.** Grant permission when Android asks. Send a test message from a confirmed machine with the app in the background. Tap the alert to open the conversation. Alerts omit message contents and stay off the lock screen. Without notification permission, refresh still saves messages. If Android stops the app between saving and posting an alert, check the inbox for unread messages.

- Periodic refresh requests a check every 15 minutes when the phone has a network connection. Android can delay the check. Tap Turn off periodic refresh to opt out.
- Tap Start live refresh to keep the same open request per machine while the app is in the background. Tap Stop on the service notification or Stop live refresh in Settings to end the session. Live refresh uses more battery and data. Android 15 limits background data sync time. Start another session from Settings after a timeout.
- To stop all background checks, turn off periodic refresh and stop live refresh. A request in progress can finish.

The Messages screen lists open requests first, under Requests, then conversations by most recent activity, then listed sessions that hold no messages. The app shows each conversation's Straps session title as its task name. Search by task name, machine label or message text. Tap a row to open the conversation. The count shows unread messages. The app marks incoming rows read as they come into view. Rows outside the visible area stay unread until you scroll to them. Each row shows the machine label, the session status and the time the phone received the latest message (the date for an earlier day).

Tap the task name at the top to switch conversations, or `←` to return to Messages. Each conversation keeps its draft, reply selection and scroll position while you switch. Android discards drafts when it recreates the Activity (the app's screen).

The app speaks [message protocol v6](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#message-protocol-v6). The editor sends records; each has a type, an ID, a time and a body, and a session record also has a thread ID. The app stores every well-formed record with the JSON text it arrived in, and shows `note`, `session.message`, `session.prompt` and `session.closed` records. It stores a record of a type it does not know without showing it. A `note`, such as one sent with `:MessengerSend`, starts its own conversation, titled with the note's `title` or `Untitled task`; the app ignores a thread ID on a note. A note that answers a reply you sent from the phone joins the conversation that holds that reply, and its `title` renames the conversation.

The app groups session records into conversations by pair and thread ID. The title comes from the machine's session list, or from the latest `session.info` record when the list omits the session; a session with neither is titled `Untitled session`. The app ignores the title and parent of a `session.info` record whose `parent` is not a thread ID or names its own session. With the extension's `session_sync` option on, which straps-suite sets, the Neovim extension gives each session buffer a random 16-byte thread ID, so reopening a saved transcript starts a new conversation. With `session_sync` off, the extension derives the thread ID from the transcript's path, so reopening a saved transcript continues its conversation.

### Markdown

The app renders Markdown in assistant and agent messages: headings, bold, italic, strikethrough, lists, quotes, code, tables and links. Long press to select text within one block. Swipe a code block or table sideways to read long lines. The block returns to its left edge when the app redraws the conversation: after a new message, a session list change, a send or a retry, and when you reopen the conversation or return to the app.

**Permission requests, questions, closed requests and messages sent with `:MessengerSend` show the exact text the editor sent.** Your own messages, conversation previews, reply quotes and search also use the source text.

- Tap an underlined link to see its full destination, then tap Open in browser. Only `http` and `https` links with printable ASCII destinations open. The app shows other destinations in parentheses after the link text.
- The app does not download images. An image with an `http` or `https` destination appears as a link with its description, or with its destination when it has no description. An image inside an `http` or `https` link opens that link's destination.
- HTML tags appear as text.
- The app counts table cells from the start of the message. The table that takes the count past 500, and each later table, appears as source text. A table also appears as source text when a row has more cells than the header. In a message with a table of more than 10,000 cells, table rows appear as ordinary text.
- A message appears as source text when it exceeds 16,384 characters, 500 `[` characters, 200 separate blocks or 1,000 style ranges. Lists and quotes stop indenting after six levels.
- Link reference definitions, such as `[docs]: https://example.com`, stay visible as text.

## Machines

Tap the **Machines** tab beside **Messages** to see one card per confirmed machine. Back returns to Messages. A tapped notification opens its conversation from either tab. While a conversation has an open request, the Messages tab shows the number of open requests in all conversations, for example `Messages (2)`. The number changes while the Machines tab is open.

Each card shows the machine's label, host name, operating system, kernel, architecture, CPU model, core count, memory size and time since boot. While the tab is open, the card also shows:

- the total CPU use and one bar per logical core
- memory and swap, used and total
- the 1, 5 and 15 minute load averages
- the network receive and transmit rates in bytes per second
- graphs of the CPU use and the network rates for the last 60 samples
- the processes that Straps sessions started, under each session's title, with the name, process ID, CPU use and memory of each. CPU use is a percentage of one core, so it can exceed 100%. The machine sends at most 20 processes without their arguments, and the card shows `N more processes not shown` for the others. A process whose session the app does not know appears under `Untitled session`.

The machine sends a sample about every 2 seconds. The app asks for 60 seconds of samples when you open the tab and asks again every 45 seconds while it stays open. The app stops asking when you leave the tab or the app, and the machine then sends samples for at most 60 more seconds. Each request uses one of the pair's 1,048,576 sends. After a request fails, the app sends a new one 5 seconds later, and each failed request also uses one send. The app keeps the samples in memory and starts new graphs each time you open the tab.

**Live data requires a running Neovim with `inbound_sessions` on and a helper that supports live data.** After you update the helper or the extension, restart Neovim on that machine. The card names the reason when it has no live data:

| Text | Meaning |
| --- | --- |
| Live | The last new sample arrived less than 10 seconds ago. |
| Waiting for live data | No new sample has arrived since you opened the tab. |
| Live data stopped | No new sample arrived for 10 seconds. The card dims the last values. |
| No live data yet. Restart Neovim on this machine, or check that this phone's clock is right. | The relay accepted a request 20 seconds ago or more, no sample arrived and no read failed. |

After 20 seconds without a new sample since the last accepted request, and without a failed read, the app asks every 5 minutes. This interval also applies while the card shows `Live data stopped`. To ask at once, open the Messages tab and then the Machines tab again.

The card adds the first reason that applies to `Waiting for live data` or `Live data stopped`:

| Reason | Meaning |
| --- | --- |
| A saved submission is pending for this machine. Retry it in Settings to get live data. | The pair has a Pending message. Tap Retry saved submission. |
| No status from this machine yet | The app has not read the machine's status since it started. |
| Editor not seen for N min | The machine last wrote its status 3 minutes ago or more. |
| The helper on this machine does not send live data. Update the helper and restart Neovim there. | The machine does not report live support. Update `straps-message-client` there. |
| This pair reached its send limit. Remove the machine and pair it again. | The pair has used all of its sends. |
| Not approved on relay yet | The relay answered `401`. Approve the pair on the relay. |
| The relay returned HTTP N | The relay answered with another error status. |
| The relay did not answer | The last request failed without a status that the app can read. |
| The phone could not save its state. Free storage, then force stop Straps Messages in Android settings and reopen it. | The app could not save the send before it contacted the relay, for example because the storage is full. The app then closes its saved state and the screen shows `Private state unavailable`. |

The first five reasons stop the app before it sends a request, so they use no send. The app checks them again every 5 seconds.

The card shows these texts in place of values:

| Text | Meaning |
| --- | --- |
| No processes from Straps sessions | No process that a Straps session started is running. |
| N more processes not shown | The machine left N processes out of the sample. |
| Swap none | The machine has no swap. |

**The machine ignores a request when the phone's clock differs from its own by more than 5 minutes.** The app drops a sample whose time differs from the phone's clock by more than 6 minutes, because a relay can send old samples again. Set the phone to take its time from the network.

To verify, open the Machines tab while Neovim runs on a paired machine. The card shows Live, and its values change about every 2 seconds.

## Session list

A machine can publish a list of its live Straps sessions to its relay (the Neovim extension does so when its `inbound_sessions` option is on; straps-suite turns it on). Before each message check the app asks the relay which of the machine's sections changed and reads only those. The app keeps the list with the newest editor timestamp and ignores one that is not newer, unless the kept list's timestamp is more than 2 hours ahead of the phone's clock. Each listed session appears as a conversation, even before it sends a message, and a listed session's title replaces the title from its records. Each conversation shows its session's status: `Working`, `Blocked`, `Idle` or `Unknown`, or `Waiting for you` while the list names an open request for it. A status word that the app does not know shows as `Unknown`.

A session that is absent from a complete list shows `Ended` when the editor stamped the list later than the newest record the phone received from the editor for that session: its conversation keeps its messages and loses its composer and its request controls, and a conversation with no messages disappears, with its draft. The phone's own messages and answers do not count as records from the editor. An absent session shows `Unknown`, and keeps its composer and its request controls, in three cases: a record from the editor is as new as the list or newer (a subagent's first request can arrive before the list that names it), the list is cut short (the machine has more than 64 sessions), or the phone holds no list. With no list, a conversation has a composer when it holds an incoming message. A conversation also shows `Editor not seen for N min` when the relay reports that the machine last wrote its status more than 3 minutes ago. A check that cannot read the sections reports the reason for that machine and keeps the list it has. A relay older than protocol v6 answers `404` or `405`; the app then keeps the list it has, if any, and reports no error.

## Session prompts

Your messages from the editor and phone appear on the right. A message you typed in the editor does not count as unread and sends no alert. Assistant replies appear on the left. Only phone submissions show Pending or Submitted.

**Tap the subagent count in a parent chat to inspect delegated work.** Each row shows the child session title and status. Open requests stay in the count after you read them. Tap a child to inspect its messages or answer a request. Back returns to the parent and its draft. A child chat has no composer; send ordinary messages from the parent chat.

Search includes child messages and lists their parent. A subagent question or permission request can trigger an alert that opens the child chat. A request, in a parent or a child chat, sends one alert, when it first has controls: when it arrives open, or when a later session list or record opens it. A request that arrives without controls, because its session reads as ended or a stored session list already withdrew it, sends no alert at arrival. When a later session list or record opens that request, the app sends the alert at that point and counts the request as unread again. The app sends this alert once per request, also when Android restarted the app in between. Routine child messages count as unread without sending an alert. Until the app receives the relationship from the editor, in the session list or a `session.info` record, it treats each session as a separate conversation. If the parent is missing, the child remains accessible from the inbox.
With session sharing enabled in the editor, conversations include editor messages, agent responses and prompts. The app waits for all parts of a record stream before showing its records, and discards a partial stream when a part arrives out of order. Open requests also appear under **Requests**: on the Messages screen for every session, and in a parent chat for that session and its subagents. Tap a numbered choice there to submit it, or type in the Answer field and tap Send answer. Tap the request text, or **Review and answer** in the chat, to read the prompt from the start. Check the machine and session title before choosing an action. **An approval can let the editor run a command or change files on the paired machine.** The app keeps your chat draft separate. When new data redraws the screen, the Answer field keeps its text, focus, cursor and keyboard, and the Messages screen keeps its scroll position.

The app removes the controls when it saves your answer, when it receives a `session.closed` record for the request, when a newer session list no longer names the request as open, or when the session ends. A request that a session list closed stays closed when a later list omits the session's open requests. When two requests in one session carry the same request ID, only the first has controls. The app keeps the last session list after the relay expires it, so ended sessions stay ended. Submitted means the relay accepted your answer. If someone answered in the editor first, the editor can reject the phone's answer.
## Replies

The composer quotes the latest incoming message by default. Tap Reply under a message to select it and open the keyboard. A nonempty draft keeps its quote when a new message arrives. Clearing the draft returns the quote to the latest message unless you selected Reply. Tap the quote to return to the latest incoming message. Enter a nonblank reply of up to 8192 UTF-8 bytes without NUL and tap `↑` (Send message).

A reply in a session conversation is a `session.send` record that names the quoted record's ID in `reply`; it enters its session as chat when that session is open in a Neovim with `inbound_sessions` on. A reply to a note is a `note.reply` record, which appears in `:MessengerInbox`. The Neovim extension answers no question from a reply; use the request controls.

A conversation has a composer while its session is on the list, and also while an absent session shows `Unknown` as described under [Session list](#session-list). The app sends each record as one chunk, numbers it from the machine's send counter and stamps it with the phone's clock before it encrypts it. The helper rejects a session record when the phone's clock differs from its own by more than 24 hours, so set the phone to take its time from the network.

The app saves each reply or session message before contacting the relay. A Pending message blocks further sends to that machine across all conversations. Tap Retry saved submission to retry every machine's pending message with its original ID and ciphertext. A successful retry changes the same history row to Submitted. Submitted means the relay accepted the message. It does not confirm that the editor read it.

## Upgrading

Protocol v6 replaces versions 1 to 5, and no part reads the other versions. Update the app, the helper, the Neovim extension and the relay together; the procedure and its verification step are in [Upgrading](https://github.com/ducharmemp/straps-messaging#upgrading). Where you can, let every device read its waiting messages first and retry or discard pending sends. **The update keeps your pairs and drops the phone's history, its session lists and any pending message that the relay had not accepted.** To verify, open the app after the update: the Settings screen lists every pair, and a message sent from a machine arrives. An older app cannot load the state that this version saves; reinstalling an older build requires clearing app data, which deletes every pair.

## Private state

The app encrypts pairs, keys, send counters and pending sends with an AndroidKeyStore AES-256-GCM key. It keeps received and sent records, session lists and receive counters in a SQLite database in the same private directory; the app does not encrypt that file itself, so it has the protection that Android gives every file in the app's private storage. The app stores the periodic refresh setting and whether it requested notification permission in separate Android preferences. Backup and device transfer exclude application state. The window and the pairing dialogs block screenshots and recent-task previews. The app does not save the reply composer or the typed pairing code in Activity instance state. A pairing session and a pending file preview remain in process memory across Activity recreation; process death ends them, and the next start removes any unconfirmed pair.

**If the database is missing or unreadable while the encrypted state exists, the app reports `State unavailable; no network enabled` and contacts no relay.** The app does not create a new database in that case, because the lost receive counters protect against replayed messages. Clear app data and pair each machine again.

Clearing app data deletes every pair. Pair each machine again; do not reimport an old pairing after state loss. The relay keeps the old routes and their send and receive credentials, and has no command to remove a route or revoke its credentials. For a route in the relay's static JSON config, the relay operator can replace the credentials by restarting the relay with new token digests ([Configure and run without the NixOS module](https://github.com/ducharmemp/straps-messaging/blob/main/relay/README.md#configure-and-run-without-the-nixos-module)).

Before an import, the **Confirm trusted pairing** dialog shows the file's relay origin and pair ID. Checking them on screen does not prove who made the file. Get the file through a channel that only you can read and that proves who sent it, and check the origin and pair ID through that channel. Scan or type a pairing code only from a machine you control: a code from someone else's machine pairs the phone with that machine, and its label can imitate one of yours.

[Private state](CONTRIBUTING.md#private-state) in CONTRIBUTING.md describes the storage format, the save sequence, migration and the label rules.

## Toolchain

The project pins JDK 17, Kotlin 2.0.21, Gradle 8.12.1 with the distribution SHA-256 checksum, Android Gradle Plugin 8.8.2, compile/target SDK 35, and build tools 35.0.0. Minimum Android version is API 26.

The [protocol specification](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#message-protocol-v6) and [pairing protocol](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#pairing-protocol-v1) live in straps-messaging. The app build does not require a clone of that repository.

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
