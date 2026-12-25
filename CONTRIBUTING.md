# Contributing to straps-messaging-android

This file describes the two test suites: JVM checks that need no Android SDK license, and instrumentation checks on a disposable emulator.

The JVM checks read the Rust protocol fixtures from a clone of [straps-messaging](https://github.com/ducharmemp/straps-messaging). Set `MESSAGING` to that clone's absolute path, for example `MESSAGING="$PWD/../straps-messaging"`.

## Checks without SDK license acceptance

The alternate source-check build uses the Apache-licensed Android 15 framework artifact published by Robolectric. It compiles the production Android Kotlin sources and instrumentation Java source, then runs JVM pairing, codec and history checks. The codec tests decrypt copies of the Rust `known-answer.json` and `known-answer-v2.json` to `known-answer-v5.json` fixtures from `checks/src/test/resources`, and run the Rust contract test's v4 and v5 accept and reject cases. The `kotlinVector` check encodes the v4 fixture's message with the Kotlin codec and writes it, with its key, context and payload, to `build/kotlin-v4.json`; the protocol repository's `kotlin_v4` test decodes that file (see its CONTRIBUTING.md). The pairing tests reproduce the Rust `pairing-known-answer.json` session, run every negative case except the editor-side m2 cases, and run app sessions against a simulated relay, including relay faults, a wrong machine number and multi-pair state. The history tests reopen saved state and check migration, message order, unread flags, retry, pair removal, receive limits, the `seq` and `sent_at` of session messages, and session list storage, replacement and errors. The conversation tests group history rows and session list entries into conversations and check the live window. The Markdown tests parse agent text into prose, code and table blocks, check the size limits, and check which messages use them. This build does not create an APK or execute Android framework, Activity, AtomicFile or AndroidKeyStore code. Run from the repository root:

```sh
ref=github:NixOS/nixpkgs/332be32d7d0c4a8958a51915e145e99171b16107
export JAVA_HOME="$(nix eval --raw "$ref#jdk17.outPath")"
nix shell "$ref#jdk17" -c bash gradlew --no-daemon -c compile.settings.gradle clean test -Dprotocol.fixtures="$MESSAGING/rust/tests/fixtures"
for f in pairing-known-answer known-answer known-answer-v2 known-answer-v3 known-answer-v4 known-answer-v5; do cmp checks/src/test/resources/$f.json "$MESSAGING/rust/tests/fixtures/$f.json"; done
```

Require `BUILD SUCCESSFUL` and no output from the `cmp` loop. `-Dprotocol.fixtures` names the Rust fixture directory. The `pairingFixtureCopy` and `messageFixtureCopy` checks fail when a copy differs and report that they skipped when the property is unset. `.github/workflows/ci.yml` runs these two commands on each push and pull request, against the default branch of straps-messaging. It builds no APK and runs no emulator. Pass `-Dcounterfactual=NAME` to the same Gradle command to invert a JVM check. Require a failure at the named assertion. Repeat without the property and require a passing result.

| Check | `NAME` |
| --- | --- |
| Pairing session and multiple machines | Names starting with `pairing` and `multi` in `PairingTest.kt` |
| Pairing fixtures | `pairing-` followed by the fixture case name |
| Pairing document | `bytes`, `pair`, `origin`, `role`, `https`, `limit`, `malformed` |
| Messages | `v1`, `v2`, `v3`, `v4`, `v5`, `messageFixtureCopy`, `kotlinVector`, `minimum`, `maximum`, `tooLong`, `controls`, `empty`, `missing`, `type`, `surrogate`, `duplicate`, `extra`, `legacyFrom`, `direction`, `version`, `encodeDirection`, `textLimit`, `headerLimit`, `compactLimit`, `reopen`, `secondMid` |
| Threads | `threadId`, `threadFormat`, `threadType`, `threadMissing`, `threadFrom`, `threadVersion`, `threadDirection`, `threadEncodeIncomplete`, `threadEncodeDirection`, `threadHeader`, `threadReply` |
| Session messages (v4) | `v4Version`, `v4PrivateFields`, `v4Roundtrip`, `v4EncodeDirection`, `v4DecodeDirection`, `v4AcceptsRaw`, `v1ForbidsSeq`, `v2ForbidsSeq`, `v3ForbidsSeq`, and `v4Rejects` or `v4EncodeRejects` followed by a case name in `authenticatedSessionMessageRules` |
| Session lists (v5) | `v5RoundtripFull`, `v5FixedSize`, `decodeRejectsV5`, `rosterRejectsV1` to `rosterRejectsV4`, `v5AcceptsRaw`, `rosterRejectsFullSizeV1toV4`, `v5AppDirectionHeader`, and `v5Rejects` or `v5BuildRejects` followed by a case name in `authenticatedRosterRules` |
| Session history | `historySeq`, `historySeqRetry`, `historySeqIncrease`, `historySeqPreset`, `historyPlainNoSeq`, `historySavedV4`, `historyV4RowValid`, `historyV4RowSentAt`, `historyV4RowFrom`, `historyV4RowSeq`, `historyOversize`, `rosterForeground`, `rosterStored`, `rosterNewerOnly`, `rosterReplaced`, `rosterUnsupported404`, `rosterUnsupported405`, `rosterError`, `rosterInvalid`, `rosterEqualKept`, `rosterContentType`, `rosterMessageId`, `rosterOversize`, `rosterErrorSkipped`, `rosterErrorCleared`, `rosterReopen`, `rosterAheadReplaced`, `rosterAheadKept`, `rosterRemove`, `rosterStateValid`, `rosterStateTitle`, `rosterStateId`, `rosterStateDuplicate`, `rosterStateMember`, `rosterStateType`, `rosterStateInbox` |
| Conversations | `groupV4ByThread`, `groupReplyByTarget`, `groupZeroRows`, `groupSessionTitle`, `groupUnlisted`, `groupOrder`, `groupSavedReply`, `composeV4`, `composeV4NoQuote`, `composeExpired`, `composeV1`, `composeNothing`, `liveFresh`, `liveOld`, `liveAhead`, `listingText` |
| Markdown | `markdownInline`, `markdownTilde`, `markdownNested`, `markdownBreak`, `markdownHtml`, `markdownLiteral`, `markdownLink`, `markdownLinkEmpty`, `markdownLinkBlank`, `markdownLinkFile`, `markdownLinkScheme`, `markdownLinkControl`, `markdownImageLink`, `markdownLinkImage`, `markdownMail`, `markdownImage`, `markdownMerged`, `markdownList`, `markdownIndent`, `markdownDelimiter`, `markdownLoose`, `markdownItemEmpty`, `markdownItemCode`, `markdownItemCodeFirst`, `markdownQuotedCode`, `markdownFence`, `markdownUnclosed`, `markdownTable`, `markdownAlignment`, `markdownBlank`, `markdownDefinition`, `markdownTableExtra`, `markdownTablePipe`, `markdownTableLarge`, `markdownTableHuge`, `markdownTableTotal`, `markdownManyMarks`, `markdownManyQuotes`, `markdownManyBrackets`, `markdownLength`, `markdownDepth`, `markdownLongItem`, `markdownManyBlocks`, `markdownDeep`, `markdownAgentRows`, `markdownLiteralRows` |
| Session events | `eventIncomplete`, `eventThread`, `eventPair`, `eventConflict`, `eventText`, `eventUser`, `eventAssistant`, `eventAgent`, `eventLiteral`, `eventDismissed`, `eventUnread`, `eventDecision`, `eventChoiceOnly`, `eventAnswered`, `eventClosed`, `eventFree`, `eventUnlisted`, `eventReserved` |
| Background refresh | `refreshIncomplete`, `refreshMultipart`, `refreshQuestion`, `refreshClosed`, `refreshAnswered`, `refreshRole`, `refreshAck`, `refreshRedelivery`, `refreshCancel` |
| Subagents | `subagentReplay`, `subagentHidden`, `subagentUnlisted`, `subagentIntermediate`, `subagentStatus`, `subagentOrphan`, `subagentCycle`, `subagentSelf`, `subagentControl`, `subagentOversize`, `subagentMalformed` |
| Subagent notifications | `refreshChildMetadata`, `refreshChildQuiet`, `refreshChildPermission`, `refreshChildKeep`, `refreshChildNoRepeat`, `refreshChildClose`, `refreshIntermediate`, `refreshGrandchild` |
| History | `historyOrder`, `historyRead`, `historyThread`, `historyRemove`, `historyPending`, `historyRetry`, `historyReservation`, `historyMigration`, `historyMissing`, `historyMismatch`, `historyFlag`, `historyLimit`, `historyError`, `historyForeground` |

## Disposable emulator instrumentation

Build both APKs first as described in [Toolchain](README.md#toolchain). Install the instrumentation APK and the app APK it tests only on a fresh disposable emulator. Specify the emulator serial for every `adb` command; never use an attached physical device. Run:

```sh
adb -s emulator-5554 install app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell am instrument -w straps.message.android.test/straps.message.android.PrivateStateTest
```

Run on API 26, 34 and 35 with a portrait Pixel 4 profile and the default docked QWERTY keyboard. Create the API 26 emulator with `avdmanager create avd -n api26 -k "system-images;android-26;google_apis;x86_64" -d pixel_4` and start it with `emulator -avd api26 -no-window -no-snapshot`. Enable the on-screen keyboard even when a hardware keyboard is connected (`adb -s emulator-5554 shell settings put secure show_ime_with_hard_keyboard 1` before the test; substitute the disposable emulator's serial throughout).

Require `result=private state checks passed`, `pairing=pairing checks passed`, `approval=approval link checks passed`, `chat=chat bubble checks passed`, `subagents=subagent checks passed`, `refresh=refresh schedule and notification checks passed`, `reply=reply keyboard checks passed` (API 26 reports `reply=skipped: keyboard measurements require API 30+`), and `INSTRUMENTATION_CODE: -1`.

The pairing checks run the BouncyCastle ML-KEM and X25519 known-answer session on the device, open m3 and seal m4 with the device's AES-GCM provider, check both numbers, and decode a QR code rendered to a bitmap through the scanner's decode path in normal and inverted colors and with a row stride wider than the image. The runner skips live camera capture.

The approval checks save a confirmed pair with the known-answer routes, check that the pair's check value is selectable, select Approve on relay with the browser launch intercepted, and check the approval link, the clipboard text and the status line. The checks omit the pairing dialog's Approve on relay button and the status line for a missing browser.

The Markdown checks show an assistant message and a permission request in the Activity. They check bold text, the `Assistant: ` content description, a code block that scrolls sideways, a table and the literal permission text. They inject a drag that ends on a link and check that no sheet opens. They tap each of two adjacent links, read its destination in the sheet and open it with the browser launch intercepted. They then inject a long press on a link and check that it selects text.

On API 30 and later, the runner opens conversations with matching titles, selects an earlier message and types a reply. It checks keyboard bounds and switches conversations to check draft isolation and restoration. After a send to an unavailable loopback relay, the runner decrypts the saved submission and checks the reply text, v1 envelope and earlier message ID. It deletes its disposable state afterwards.

Pass `-e counterfactual NAME` before the runner name to invert a named assertion. Require a failure naming the assertion and `INSTRUMENTATION_CODE: 0`. Repeat without the argument to verify the passing result.

| Check | `NAME` |
| --- | --- |
| Pairing | `pairingDeviceKat`, `pairingDeviceCipher`, `pairingDeviceNumbers`, `pairingDeviceQr`, `pairingDeviceQrInverted`, `pairingDeviceQrStride`, `pairingDeviceState` |
| Approval | `approvalSelectable`, `approvalLink`, `approvalClipboard`, `approvalStatus` |
| Background refresh | `notificationLaunch`, `notificationIntent`, `notificationFresh`, `notificationWarm`, `notificationRemoved`, `refreshScheduled`, `refreshPeriodic`, `refreshPersisted`, `refreshNetwork`, `refreshCancelled` |
| Chat (all supported versions) | `chatEmptyUser`, `chatEmptyAssistant`, `chatUserBody`, `chatAssistantBody`, `chatUserEnd`, `chatAssistantStart`, `chatUserReply`, `chatUserStatus` |
| Markdown (all supported versions) | `chatMarkdownBold`, `chatMarkdownSpeaker`, `chatMarkdownCode`, `chatMarkdownCodeWidth`, `chatMarkdownTable`, `chatMarkdownPermission`, `chatMarkdownDrag`, `chatMarkdownLink`, `chatMarkdownOpen`, `chatMarkdownAdjacent`, `chatMarkdownSelect` |
| Subagents (all supported versions) | `subagentInbox`, `subagentCollapsed`, `subagentExpanded`, `subagentTimeline`, `subagentNoComposer`, `subagentReview`, `subagentBack`, `subagentDraftSelectable`, `subagentParentDraft` |
| Conversations (API 30+) | `legacy`, `titles`, `threadRows`, `timeline`, `unseen`, `anchored`, `scrollRestored`, `switchPreview`, `draftIsolation`, `draftRestored` |
| Replies (API 30+) | `button`, `selection`, `replyIme`, `ime`, `input`, `composer`, `send`, `restored`, `routing`, `sentReset`, `implicitTarget`, `emptyTarget`, `explicitTarget`, `replyText`, `replyVersion` |

## Private state

`WrappedState` encrypts the entire endpoint snapshot with an AndroidKeyStore AES-256-GCM key. The snapshot lives in `Context.noBackupFilesDir`. Each save calls `AtomicFile.startWrite`, writes ciphertext, synchronizes the file descriptor, calls `finishWrite`, checks the persisted ciphertext, and synchronizes the parent directory. The endpoint reserves encryption usage and saves retry ciphertext before network submission. One process-wide endpoint client survives Activity recreation. A worker executor runs inbox operations and a separate pairing executor runs the pairing session; the client's methods are synchronized, so their calls never overlap. A storage failure closes the endpoint client.

The encrypted history records incoming messages, outgoing replies and outgoing session messages in the order the phone saves them. The app saves new messages as unread before acknowledging them to the relay. A repeat delivery with the same pair, ID and content adds no row.

When an older snapshot lacks history, the app copies each machine's inbox in saved order, marks those rows read and recovers any pending reply from its ciphertext. Older snapshots lack the order across machines and the text of replies that the relay had accepted. State version 2 holds a list of pairs with labels, confirmation flags and the non-secret route records; the app migrates version 1 state to one pair labeled `Editor`. A pair may hold an optional `roster`, the decoded session list `{"sent_at","sessions":[{"thread_id","from"}]}`, which the app checks on load against the v5 bounds; it never enters the history. Outgoing history rows may hold v4 messages with `thread_id`, `seq` and `sent_at`; inbox rows must not. An older app rejects state that holds either.

A new label must not start or end with a space, hold two spaces in a row, or contain a character that renders nothing (see the label rules in the [pairing protocol](https://github.com/ducharmemp/straps-messaging/blob/main/PROTOCOL.md#pairing-protocol-v1)). Loading saved state checks only the original excluded list and exact-string uniqueness, so labels saved before these rules, or that differ only by case, still load. Labels are unique after Unicode compatibility normalization (NFKC) and lowercase mapping; the app does not apply full Unicode case folding, so `STRASSE` and `straße` stay distinct. A new pair must not reuse any pair ID, route ID, token or key of an existing pair.

The app owns its Kotlin codec, endpoint and pairing session in `app/src/main/kotlin/straps/message/Codec.kt`, `Endpoint.kt` and `PairingSession.kt`. Pairing uses BouncyCastle `bcprov-jdk18on` 1.87 for ML-KEM-768, X25519 and HKDF, and ZXing core 3.5.4 to decode QR codes.

## Documentation

Behavior changes go in `README.md` in the same change. The app has no vimdoc, so the README is its user manual. Changes to the storage format, the save sequence or the checks go in this file.
