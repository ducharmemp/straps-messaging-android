package straps.message.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.SystemClock;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import straps.message.ChatEntry;
import straps.message.EndpointClient;
import straps.message.History;
import straps.message.MachineInfo;
import straps.message.Sessions;
import straps.message.StoredRecord;
import straps.message.StoredThread;
import straps.message.StrictJson;
import static junit.framework.Assert.*;

final class TestRecords {
    static final long AT = 1_800_000_000_000L;
    final Map<String, String> labels = new HashMap<>();
    final Map<String, Sessions> sessions = new HashMap<>();
    final Map<String, Long> machineAge = new HashMap<>();
    final Map<String, MachineInfo> machines = new LinkedHashMap<>();
    List<StoredThread> threads = Collections.emptyList();

    static ObjectNode body(JSONObject body) {
        return StrictJson.INSTANCE.parse(body.toString().getBytes(StandardCharsets.UTF_8));
    }

    ChatEntry entry(String pair, String label, String id, String type, String thread, JSONObject body, boolean outgoing) {
        labels.put(pair, label);
        return new ChatEntry(pair, label, id, type, thread, AT, AT, body(body), outgoing, false, false);
    }

    History history(ChatEntry... rows) {
        return new History(Arrays.asList(rows), threads, sessions, machineAge, labels, Collections.emptyList(), machines);
    }

    static StoredRecord stored(String pair, String id, String thread, String type, long receivedAt, JSONObject body, boolean unread) throws Exception {
        JSONObject record = new JSONObject().put("type", type).put("id", id);
        if (thread != null) record.put("thread", thread);
        record.put("at", AT).put("body", body);
        return new StoredRecord(pair, id, thread, type, AT, receivedAt, record.toString(), false, unread);
    }

    static void reset(Instrumentation runner, Activity activity) throws Exception {
        if (activity != null) {
            runner.runOnMainSync(activity::finish);
            long deadline = SystemClock.uptimeMillis() + 10000;
            while (!activity.isDestroyed() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
            assertTrue("Activity destroyed before state cleanup", activity.isDestroyed());
        }
        Field client = MainActivity.class.getDeclaredField("client"), records = MainActivity.class.getDeclaredField("records");
        client.setAccessible(true);
        records.setAccessible(true);
        EndpointClient loaded = (EndpointClient) client.get(null);
        client.set(null, null);
        if (loaded != null) loaded.close();
        long deadline = SystemClock.uptimeMillis() + 30000;
        while (polling() && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
        assertFalse("Relay threads stopped before state cleanup", polling());
        SqliteRecords rows = (SqliteRecords) records.get(null);
        records.set(null, null);
        if (rows != null) rows.close();
        File target = new File(runner.getTargetContext().getNoBackupFilesDir(), "endpoint.bin");
        if (target.exists()) assertTrue("Delete disposable endpoint state", target.delete());
        assertTrue("Delete disposable records", SqliteRecords.Companion.delete(runner.getTargetContext()));
    }

    private static boolean polling() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) if (thread.getName().matches("(poll|live|watch)-.*")) return true;
        return false;
    }
}
