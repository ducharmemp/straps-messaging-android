package straps.message.android;

import android.content.Context;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import straps.message.EndpointClient;
import straps.message.EndpointStore;
import straps.message.Inbound;
import straps.message.PairEntry;
import straps.message.StoredClosure;
import straps.message.StoredRecord;
import straps.message.StoredSection;
import straps.message.StoredThread;
import straps.message.StreamPart;
import static junit.framework.Assert.*;

final class RecordsTest {
    private static final long DAY = 86_400_000L;
    private final Context context;
    private final String invert;
    private byte[] state;
    private final EndpointStore store = new EndpointStore() {
        @Override public byte[] load() { return state; }
        @Override public void save(byte[] saved) { state = saved; }
    };

    RecordsTest(Context context, String invert) {
        this.context = context;
        this.invert = invert;
    }

    private static String id(int n) { return String.format(java.util.Locale.ROOT, "%032x", n); }

    private static StoredRecord note(String pair, int n, long receivedAt, String text) throws Exception {
        return TestRecords.stored(pair, id(n), null, "note", receivedAt, new JSONObject().put("text", text), true);
    }

    void run() throws Exception {
        assertFalse("Run only on a fresh disposable emulator", SqliteRecords.Companion.file(context).exists());
        JSONObject first = PrivateStateTest.pairing("9"), second = PrivateStateTest.pairing("a");
        String pair = first.getString("pair"), other = second.getString("pair");
        long now = System.currentTimeMillis();
        SqliteRecords records = new SqliteRecords(context);
        try {
            records.open(true);
            check("recordsSynchronous", records.synchronous() >= 2);
            check("recordsPrivateFile", SqliteRecords.Companion.file(context).getParentFile().equals(context.getNoBackupFilesDir()));
            StoredRecord old = note(pair, 1, now - 31 * DAY, "first");
            boolean inserted = records.insert(old), repeated = records.insert(note(pair, 1, now, "second"));
            check("recordsUnique", inserted && !repeated && records.records().equals(Collections.singletonList(old)));
            check("recordsUniquePerPair", records.insert(note(other, 1, now - 29 * DAY, "other pair")) && records.records().size() == 2);
            StoredRecord recent = note(pair, 2, now - 29 * DAY, "recent");
            try {
                SqliteRecords open = records;
                records.transaction(() -> {
                    open.insert(recent);
                    open.putInbound(pair, new Inbound(5, new HashSet<>(Arrays.asList(id(7), id(8)))));
                    throw new IllegalStateException("abandon the batch");
                });
                fail("transaction returned after its work threw");
            } catch (IllegalStateException expected) {
                check("recordsTransaction", records.records().size() == 2 && records.inbound(pair).getSeq() == 0);
            }
            SqliteRecords open = records;
            records.transaction(() -> {
                open.insert(recent);
                open.putInbound(pair, new Inbound(5, new HashSet<>(Arrays.asList(id(7), id(8)))));
                open.putThread(new StoredThread(pair, id(20), "Title ☃", null, "idle"));
                open.putSection(new StoredSection(pair, "sessions", 9, 3, id(21), "{\"items\":[],\"cut\":0}"));
                open.replaceParts(pair, Arrays.asList(new StreamPart(id(22), 1, 2, "[{"), new StreamPart(id(22), 2, 2, "}]")));
                return kotlin.Unit.INSTANCE;
            });
            records.markRead(pair, Collections.singleton(id(2)));
            records.replaceSkipped(pair, new HashSet<>(Arrays.asList(id(23), id(24))));
            records.replaceSkipped(pair, new HashSet<>(Arrays.asList(id(24), id(26))));
            records.close(new StoredClosure(pair, id(20), id(25)));
            records.close(new StoredClosure(pair, id(20), id(25)));
            boolean alerted = records.markAlerted(pair, id(2)) && records.markAlerted(pair, id(1)), repeatedAlert = records.markAlerted(pair, id(2));
            records.close();
            records = new SqliteRecords(context);
            records.open(false);
            List<StoredRecord> rows = records.records();
            check("recordsReopen", rows.size() == 3 && rows.get(2).equals(new StoredRecord(pair, id(2), null, "note", TestRecords.AT, now - 29 * DAY, recent.getRaw(), false, false))
                    && records.inbound(pair).equals(new Inbound(5, new HashSet<>(Arrays.asList(id(7), id(8)))))
                    && records.threads().equals(Collections.singletonList(new StoredThread(pair, id(20), "Title ☃", null, "idle")))
                    && records.sections().equals(Collections.singletonList(new StoredSection(pair, "sessions", 9, 3, id(21), "{\"items\":[],\"cut\":0}")))
                    && records.parts(pair).equals(Arrays.asList(new StreamPart(id(22), 1, 2, "[{"), new StreamPart(id(22), 2, 2, "}]"))));
            check("recordsSkipped", records.skipped(pair).equals(new HashSet<>(Arrays.asList(id(24), id(26)))) && records.skipped(other).isEmpty());
            check("recordsClosed", records.closed().equals(Collections.singletonList(new StoredClosure(pair, id(20), id(25)))));
            check("recordsAlerted", alerted && !repeatedAlert && !records.markAlerted(pair, id(2)) && records.markAlerted(other, id(2)));
            records.markUnread(pair, Collections.singleton(id(2)));
            check("recordsUnreadAgain", records.records().get(2).getUnread());
            records.markRead(pair, Collections.singleton(id(2)));

            JSONObject entry = new JSONObject().put("label", "Kept").put("confirmed", true).put("routes", JSONObject.NULL).put("reserved", 7).put("pairing", first)
                    .put("inbox", new JSONArray().put(new JSONObject().put("mid", 1))).put("roster", "not parsed").put("pending", new JSONObject().put("mid", "x"));
            state = new JSONObject().put("v", 2).put("pairs", new JSONArray().put(entry)).put("history", new JSONArray().put("not parsed")).toString().getBytes(StandardCharsets.UTF_8);
            EndpointClient client = new EndpointClient(store, records);
            List<PairEntry> pairs = client.pairs();
            check("recordsUpgrade", pairs.size() == 1 && pairs.get(0).getLabel().equals("Kept") && pairs.get(0).getConfirmed() && client.pending(pair) == null);
            check("recordsUnknownPair", !records.pairs().contains(other));
            check("recordsRetention", texts(records).equals(Collections.singletonList("recent")));
            check("recordsClosedOrphan", records.closed().isEmpty() && !records.markAlerted(pair, id(2)) && records.markAlerted(pair, id(1)));
            client.close();

            records.insert(note(pair, 3, now - 40 * DAY, "inserted after the daily run"));
            client = new EndpointClient(store, records);
            check("recordsRetentionDaily", texts(records).equals(Arrays.asList("recent", "inserted after the daily run")) && records.getRetained() <= System.currentTimeMillis() && records.getRetained() > now - 60_000);
            client.addPair("Second", second.toString().getBytes(StandardCharsets.UTF_8), null, true);
            JSONObject saved = new JSONObject(new String(state, StandardCharsets.UTF_8));
            JSONObject kept = saved.getJSONArray("pairs").getJSONObject(0);
            check("recordsUpgradeSaved", saved.getInt("v") == 3 && !saved.has("history") && kept.getInt("reserved") == 7 && kept.length() == 5);
            records.insert(note(other, 4, now, "second pair"));
            client.removePair(pair);
            check("recordsPairRemoval", records.pairs().equals(Collections.singleton(other)) && records.threads().isEmpty() && records.sections().isEmpty()
                    && records.parts(pair).isEmpty() && records.inbound(pair).getSeq() == 0 && texts(records).equals(Collections.singletonList("second pair"))
                    && records.skipped(pair).isEmpty());
            records.insert(note(other, 5, now - 40 * DAY, "kept"));
            records.insert(note(other, 6, now - 40 * DAY, "dropped"));
            records.deleteReceivedBefore(now - 30 * DAY, Collections.singleton(new kotlin.Pair<>(other, id(5))));
            check("recordsRetentionKept", texts(records).equals(Arrays.asList("second pair", "kept")));
            client.close();
            records.close();
            java.io.File file = SqliteRecords.Companion.file(context);
            byte[] database = java.nio.file.Files.readAllBytes(file.toPath());
            assertTrue("Delete the database beside saved state", SqliteRecords.Companion.delete(context));
            check("recordsMissing", lost() && !file.exists());
            byte[] garbage = new byte[4096];
            Arrays.fill(garbage, (byte) 'x');
            java.nio.file.Files.write(file.toPath(), garbage);
            check("recordsCorrupt", lost() && Arrays.equals(garbage, java.nio.file.Files.readAllBytes(file.toPath())));
            java.nio.file.Files.write(file.toPath(), new byte[0]);
            check("recordsNoTables", lost() && file.length() == 0);
            java.nio.file.Files.write(file.toPath(), database);
            try (android.database.sqlite.SQLiteDatabase raw = android.database.sqlite.SQLiteDatabase.openDatabase(file.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)) {
                for (String table : Arrays.asList("alerted", "closed", "skipped")) raw.execSQL("DROP TABLE " + table);
            }
            records = new SqliteRecords(context);
            new EndpointClient(store, records).close();
            check("recordsAddedTables", records.skipped(other).isEmpty() && records.closed().isEmpty() && records.markAlerted(other, id(4)) && !records.markAlerted(other, id(4)));
            assertEquals(Arrays.asList("second pair", "kept"), texts(records));
        } finally {
            records.close();
            assertTrue("Delete disposable records", SqliteRecords.Companion.delete(context));
        }
    }

    private boolean lost() {
        try (SqliteRecords rows = new SqliteRecords(context)) {
            new EndpointClient(store, rows).close();
            return false;
        } catch (IllegalStateException failure) {
            return failure.getMessage().startsWith("Record database ") && failure.getMessage().endsWith(" for existing state; clear app data, then pair each machine again");
        }
    }

    private static List<String> texts(SqliteRecords records) throws Exception {
        List<String> texts = new java.util.ArrayList<>();
        for (StoredRecord row : records.records()) texts.add(new JSONObject(row.getRaw()).getJSONObject("body").getString("text"));
        return texts;
    }

    private void check(String name, boolean condition) {
        if (name.equals(invert)) assertFalse(name, condition);
        else assertTrue(name, condition);
    }
}
