package straps.message.android;

import android.app.Instrumentation;
import android.os.Bundle;
import static junit.framework.Assert.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class PrivateStateTest extends Instrumentation {
    private String counterfactual;
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        counterfactual = arguments == null ? null : arguments.getString("counterfactual");
        start();
    }
    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (counterfactual != null && !Arrays.asList("chatEmptyUser", "chatEmptyAssistant", "chatUserBody", "chatAssistantBody", "chatUserEnd", "chatAssistantStart", "chatUserReply", "chatUserStatus",
                    "chatMarkdownBold", "chatMarkdownSpeaker", "chatMarkdownCode", "chatMarkdownCodeWidth", "chatMarkdownTable",
                    "chatMarkdownPermission", "chatMarkdownDrag", "chatMarkdownLink", "chatMarkdownOpen", "chatMarkdownAdjacent", "chatMarkdownUnselected", "chatMarkdownSelect",
                    "chatMachinesKept", "chatOtherPairKept", "chatOwnPairRebuilt", "chatSelectionKept", "chatOtherPairAdopted",
                    "machinesTab", "machinesThreads", "machinesSettings", "machinesStopped", "machinesSettingsBack", "machinesPaused", "machinesResumed", "machinesDialog", "machinesPairing", "machinesBack", "machineRequests", "machineRequestsClosed", "machineShownText", "machineUptime", "machineLost", "machineStorage", "machineNoSystem", "machineIdentity",
                    "machineMetrics", "machineProcesses", "machineDescriptions", "machineInPlace", "machineUnseen", "machineStopped", "machineNotification",
                    "recordsSkipped", "recordsClosed", "recordsAlerted", "recordsUnreadAgain", "recordsClosedOrphan", "recordsAddedTables",
                    "subagentInbox", "subagentCollapsed", "subagentExpanded", "subagentTimeline", "subagentNoComposer", "subagentReview", "subagentBack",
                    "subagentDraftSelectable", "subagentParentDraft", "subagentStatus",
                    "statusListed", "statusWaiting", "statusUnseen", "statusUnseenInbox", "statusEnded", "statusRecordNewer", "statusUnknown", "statusNoSection",
                    "requestsFocusKept", "requestsCursorKept", "requestsFocusRefresh", "requestsScrollKept", "requestsKeyboardKept", "chatRefreshIds",
                    "recordsMissing", "recordsCorrupt", "recordsNoTables", "recordsRetentionKept",
                    "requestsInbox", "requestsConversation", "requestsLeaf", "requestsBoth", "requestsChoices", "requestsChoiceAnswer", "requestsDraftKept", "requestsTextAnswer",
                    "requestsClosed", "requestsInboxClosed",
                    "bubbleWidthAssistant", "bubbleWidthPermission", "bubbleWidthQuestion", "bubbleWidthClosed", "bubbleWidthAnswered", "bubbleWidthShort",
                    "recordsSynchronous", "recordsPrivateFile", "recordsUnique", "recordsUniquePerPair", "recordsTransaction", "recordsReopen", "recordsUpgrade", "recordsUnknownPair",
                    "recordsRetention", "recordsRetentionDaily", "recordsUpgradeSaved", "recordsPairRemoval",
                    "notificationLaunch", "notificationIntent",
                    "notificationFresh", "notificationWarm", "notificationRemoved",
                    "refreshScheduled", "refreshPeriodic", "refreshPersisted", "refreshNetwork", "refreshCancelled",
                    "sentReset", "implicitTarget", "emptyTarget", "explicitTarget", "switchPreview", "replyIme", "anchored", "scrollRestored", "unseen", "threadRows", "timeline", "draftIsolation", "draftRestored", "replyText", "selection", "ime", "input", "composer", "send", "restored", "untitled", "titles", "button", "routing", "replyStored", "replyVersion", "pairingDeviceKat", "pairingDeviceCipher", "pairingDeviceNumbers", "pairingDeviceQr", "pairingDeviceQrInverted", "pairingDeviceQrStride", "pairingDeviceState", "approvalSelectable", "approvalLink", "approvalClipboard", "approvalStatus").contains(counterfactual))
                throw new IllegalArgumentException("Unknown counterfactual: " + counterfactual);
            testWrappingAndReload();
            testStateMigration();
            new RecordsTest(getTargetContext(), counterfactual).run();
            if (counterfactual != null && counterfactual.startsWith("records")) fail("Counterfactual did not fire: " + counterfactual);
            result.putString("records", "record store checks passed");
            result.putString("result", "private state checks passed");
            new PairingTest(counterfactual, result).run();
            if (counterfactual != null && counterfactual.startsWith("pairingDevice")) fail("Counterfactual did not fire: " + counterfactual);
            new ApprovalTest(this, counterfactual).run();
            if (counterfactual != null && (counterfactual.startsWith("subagent") || counterfactual.startsWith("status") || counterfactual.startsWith("requests") || counterfactual.startsWith("bubble"))) fail("Counterfactual did not fire: " + counterfactual);
            if (counterfactual != null && counterfactual.startsWith("machine")) fail("Counterfactual did not fire: " + counterfactual);
            result.putString("machines", "machine view checks passed");
            result.putString("subagents", "subagent checks passed");
            if (counterfactual != null && (counterfactual.startsWith("notification") || counterfactual.startsWith("refresh")))
                fail("Counterfactual did not fire: " + counterfactual);
            result.putString("refresh", "refresh schedule and notification checks passed");
            result.putString("approval", "approval link checks passed");
            if (counterfactual != null && counterfactual.startsWith("approval")) fail("Counterfactual did not fire: " + counterfactual);
            result.putString("chat", "chat bubble checks passed");
            if (counterfactual != null && counterfactual.startsWith("chat")) fail("Counterfactual did not fire: " + counterfactual);
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                new ReplyKeyboardTest(this, counterfactual, result).run();
                result.putString("reply", "reply keyboard checks passed");
            } else {
                if (counterfactual != null) fail("Keyboard counterfactual requires API 30+");
                result.putString("reply", "skipped: keyboard measurements require API 30+");
            }
            finish(android.app.Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("failure", failure.toString());
            finish(android.app.Activity.RESULT_CANCELED, result);
        }
    }
    static org.json.JSONObject pairing(String digit) throws Exception {
        String base = "0123456789abcdef0123456789abcdef";
        java.util.function.Function<String, String> id = n -> base.replace("0", digit).replace("1", n);
        return new org.json.JSONObject().put("v", 1).put("role", "app").put("origin", "https://relay.example").put("pair", id.apply("2"))
                .put("send", new org.json.JSONObject().put("route", id.apply("3")).put("token", id.apply("4") + id.apply("4")).put("key", id.apply("5") + id.apply("5")))
                .put("receive", new org.json.JSONObject().put("route", id.apply("6")).put("token", id.apply("7") + id.apply("7")).put("key", id.apply("8") + id.apply("8")));
    }

    private void testStateMigration() throws Exception {
        final byte[][] stored = {new org.json.JSONObject().put("v", 1).put("reserved", 0).put("pairing", pairing("9")).put("inbox", new org.json.JSONArray())
                .toString().getBytes(StandardCharsets.UTF_8)};
        straps.message.EndpointStore store = new straps.message.EndpointStore() {
            @Override public byte[] load() { return stored[0]; }
            @Override public void save(byte[] state) { stored[0] = state; }
        };
        java.util.List<straps.message.PairEntry> entries;
        try (SqliteRecords records = new SqliteRecords(getTargetContext())) {
            straps.message.EndpointClient client = new straps.message.EndpointClient(store, records);
            client.addPair("Second", pairing("a").toString().getBytes(StandardCharsets.UTF_8), null, true);
            client.close();
            straps.message.EndpointClient reloaded = new straps.message.EndpointClient(store, records);
            entries = reloaded.pairs();
            reloaded.close();
        } finally {
            assertTrue("Delete disposable records", SqliteRecords.Companion.delete(getTargetContext()));
        }
        straps.message.PairEntry legacy = entries.get(0);
        boolean migrated = entries.size() == 2 && legacy.getLabel().equals("Editor") && legacy.getConfirmed() && legacy.getPairing().getPair().equals(pairing("9").getString("pair"))
                && new org.json.JSONObject(new String(stored[0], StandardCharsets.UTF_8)).getInt("v") == 3;
        if ("pairingDeviceState".equals(counterfactual)) assertFalse("pairingDeviceState", migrated);
        else assertTrue("pairingDeviceState", migrated);
    }

    private void testWrappingAndReload() throws Exception {
        File target = new File(getTargetContext().getNoBackupFilesDir(), "endpoint.bin");
        WrappedState storage = new WrappedState(getTargetContext());
        assertFalse("Run only on a fresh disposable emulator", storage.exists());
        byte[] secret = "private endpoint state".getBytes(StandardCharsets.UTF_8);
        try {
            storage.save(secret);
            assertTrue(storage.exists());
            assertTrue(Arrays.equals(secret, new WrappedState(getTargetContext()).load()));
            byte[] disk = java.nio.file.Files.readAllBytes(target.toPath());
            assertFalse(new String(disk, StandardCharsets.ISO_8859_1).contains("private endpoint state"));
            disk[disk.length - 1] ^= 1;
            java.nio.file.Files.write(target.toPath(), disk);
            try {
                storage.load();
                fail("Tampered wrapped state accepted");
            } catch (Exception expected) {
                assertTrue(expected instanceof javax.crypto.AEADBadTagException);
            }
        } finally {
            target.delete();
        }
    }
}
