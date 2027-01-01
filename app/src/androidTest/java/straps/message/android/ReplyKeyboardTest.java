package straps.message.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;
import static junit.framework.Assert.*;

final class ReplyKeyboardTest {
    private static final String FIRST_MID = "00000000000000000000000000000000";
    private static final int OTHER = 4, EARLIER = 24, LATEST = 25;
    private static final String TITLE = "Shared task";
    private final Instrumentation runner;
    private final String invert;
    private final Bundle result;
    private Activity activity;
    private View root;
    private EditText composer;
    private Button send;
    private ScrollView inbox;

    ReplyKeyboardTest(Instrumentation runner, String invert, Bundle result) {
        this.runner = runner;
        this.invert = invert;
        this.result = result;
    }

    private static JSONObject credentials(String digit, String keyDigit) throws Exception {
        String id = FIRST_MID.replace("0", digit), key = FIRST_MID.replace("0", keyDigit);
        return new JSONObject().put("route", id).put("token", id + id).put("key", key + key);
    }

    private static byte[] state() throws Exception {
        JSONObject pairing = new JSONObject().put("v", 1).put("role", "app").put("origin", "https://127.0.0.1:1")
                .put("pair", FIRST_MID).put("send", credentials("1", "3")).put("receive", credentials("2", "4"));
        JSONObject pair = new JSONObject().put("label", "Editor").put("confirmed", true).put("routes", JSONObject.NULL).put("reserved", 0).put("pairing", pairing);
        return new JSONObject().put("v", 3).put("pairs", new JSONArray().put(pair)).toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void records(android.content.Context context) throws Exception {
        try (SqliteRecords records = new SqliteRecords(context)) {
            records.open(true);
            for (int i = 0; i <= LATEST; i++) {
                JSONObject body = new JSONObject().put("text", body(i));
                if (i < 2) body.put("title", TITLE);
                if (i >= 3) body.put("role", "assistant");
                String thread = i < 3 ? null : mid(i == OTHER ? 101 : 100);
                records.insert(TestRecords.stored(FIRST_MID, mid(i), thread, i < 3 ? "note" : "session.message", System.currentTimeMillis(), body, i == 3 || i == LATEST));
            }
            for (int thread : new int[]{100, 101}) records.putThread(new straps.message.StoredThread(FIRST_MID, mid(thread), TITLE, null, null));
        }
    }

    void run() throws Exception {
        File target = new File(runner.getTargetContext().getNoBackupFilesDir(), "endpoint.bin");
        assertFalse("Run only on a fresh disposable emulator", target.exists() || SqliteRecords.Companion.file(runner.getTargetContext()).exists());
        try {
            new WrappedState(runner.getTargetContext()).save(state());
            records(runner.getTargetContext());
            activity = runner.startActivitySync(new Intent(runner.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            root = ui(() -> activity.getWindow().getDecorView());
            await("seeded inbox", () -> thread(2) != null && root.hasWindowFocus());
            check("untitled", ui(() -> row("Untitled task", 2)));
            check("titles", ui(() -> row(TITLE, 0) && row(TITLE, 1)));
            check("threadRows", ui(() -> row(TITLE, LATEST) && row(TITLE, OTHER) && thread(EARLIER) == null));
            open(LATEST);
            check("timeline", ui(() -> shows(EARLIER) && shows(LATEST) && !shows(OTHER)));
            TextView earlier = ui(() -> root.findViewWithTag("reply:" + mid(EARLIER)));
            check("button", ui(() -> "Reply".contentEquals(earlier.getText()) && earlier.isClickable()));
            await("earlier reply visible", () -> clear(earlier, window().bottom));
            tap(ui(() -> bounds(earlier)));
            check("selection", ui(() -> quoted(EARLIER)));
            await("keyboard after Reply", this::imeVisible);
            runner.getUiAutomation().waitForIdle(500, 10000);
            check("replyIme", ui(this::imeVisible));
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            await("keyboard hidden after reply selection", () -> !imeVisible());
            runner.getUiAutomation().waitForIdle(500, 10000);
            int before = ui(() -> inbox.getHeight());
            tap(ui(() -> bounds(composer)));
            await("visible software keyboard", this::imeVisible);
            runner.getUiAutomation().waitForIdle(500, 10000);
            check("ime", ui(() -> imeVisible() && imeTop() < window().bottom));
            check("anchored", ui(() -> inbox.getScrollY() > 0 && inbox.getScrollY() + inbox.getHeight() == inbox.getChildAt(0).getHeight()));
            Rect keyboard = ui(() -> new Rect(window().left, imeTop(), window().right, window().bottom));
            for (int attempt = 0; attempt < 5 && ui(() -> composer.length() == 0); attempt++) {
                tap(keyboard);
                long until = SystemClock.uptimeMillis() + 2000;
                while (SystemClock.uptimeMillis() < until && ui(() -> composer.length() == 0)) SystemClock.sleep(50);
            }
            await("keyboard typed a character", () -> composer.length() > 0);
            check("input", ui(() -> composer.length() > 0));
            Rect editor = ui(() -> bounds(composer)), button = ui(() -> bounds(send));
            int top = ui(this::imeTop), during = ui(() -> inbox.getHeight());
            result.putString("geometry", "imeTop=" + top + " composer=" + editor + " send=" + button + " inbox=" + before + "->" + during);
            check("composer", ui(() -> imeVisible() && clear(composer, top)));
            check("send", ui(() -> imeVisible() && send.isEnabled() && clear(send, top)));
            runner.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
            await("hidden keyboard and restored inbox", () -> !imeVisible() && inbox.getHeight() == before);
            check("restored", ui(() -> during > 0 && during < before && clear(root.findViewWithTag("reply:" + mid(EARLIER)), window().bottom)));
            result.putInt("restoredInboxHeight", ui(() -> inbox.getHeight()));
            result.putString("restoredGeometry", ui(() -> "send=" + bounds(send) + " enabled=" + send.isEnabled() + " window=" + window()
                    + " systemBars=" + root.getRootWindowInsets().getInsets(WindowInsets.Type.systemBars()) + " decor=" + bounds(root)));
            String draft = ui(() -> composer.getText().toString());
            runner.runOnMainSync(() -> inbox.scrollTo(0, inbox.getChildAt(0).getHeight() / 2));
            int position = ui(() -> inbox.getScrollY());
            back();
            check("unseen", ui(() -> find(thread(LATEST), TextView.class, "1") != null));
            open(OTHER);
            check("draftIsolation", ui(() -> composer.length() == 0 && shows(OTHER) && !shows(EARLIER) && !shows(LATEST) && !quoted(EARLIER)));
            runner.runOnMainSync(() -> composer.setText("Other draft"));
            runner.runOnMainSync(() -> root.findViewWithTag("switch").performClick());
            runner.getUiAutomation().waitForIdle(500, 10000);
            AccessibilityNodeInfo sheet = runner.getUiAutomation().getRootInActiveWindow();
            check("switchPreview", sheet != null && !sheet.findAccessibilityNodeInfosByText("Draft: Other draft").isEmpty());
            Rect destination = new Rect();
            sheet.findAccessibilityNodeInfosByText("Draft: " + draft).get(0).getBoundsInScreen(destination);
            tap(destination);
            await("selected conversation", () -> root.hasWindowFocus() && shows(LATEST));
            runner.getUiAutomation().waitForIdle(500, 10000);
            check("scrollRestored", ui(() -> position > 0 && inbox.getScrollY() == position));
            check("draftRestored", ui(() -> draft.contentEquals(composer.getText()) && quoted(EARLIER)));
            await("send restored draft", () -> send.isEnabled() && clear(send, window().bottom));
            String idle = ui(this::status);
            int sendTaps = 0;
            while (sendTaps < 5 && ui(() -> idle.equals(status()))) {
                tap(ui(() -> bounds(send)));
                sendTaps++;
                long until = SystemClock.uptimeMillis() + 2000;
                while (SystemClock.uptimeMillis() < until && ui(() -> idle.equals(status()))) SystemClock.sleep(50);
            }
            result.putInt("sendTaps", sendTaps);
            await("failed loopback submission", () -> status().startsWith("Operation failed"));
            check("sentReset", ui(() -> composer.length() == 0 && quoted(LATEST) && !send.isEnabled() && shows(LATEST)));
            JSONObject saved = new JSONObject(new String(new WrappedState(runner.getTargetContext()).load(), StandardCharsets.UTF_8));
            JSONObject entry = saved.getJSONArray("pairs").getJSONObject(0);
            JSONObject pending = entry.getJSONObject("pending"), pairing = entry.getJSONObject("pairing"), creds = pairing.getJSONObject("send");
            String envelope = pending.getString("envelope");
            straps.message.Context context = new straps.message.Context(pairing.getString("pair"), creds.getString("route"), pending.getString("mid"), "app-to-editor");
            straps.message.Chunk chunk = straps.message.Codec.INSTANCE.decodeChunk(straps.message.Codec.INSTANCE.key(creds.getString("key")), context, envelope);
            JSONArray sent = new JSONArray(chunk.getData());
            JSONObject reply = sent.getJSONObject(0), body = reply.getJSONObject("body");
            check("routing", sent.length() == 1 && "session.send".equals(reply.getString("type")) && mid(100).equals(reply.getString("thread")) && mid(EARLIER).equals(body.getString("reply")));
            check("replyText", draft.equals(body.getString("text")));
            check("replyStored", reply.toString().equals(pending.getJSONObject("record").toString()) && entry.getInt("reserved") == 1);
            checkImplicitTarget();
            check("replyVersion", new JSONObject(new String(java.util.Base64.getUrlDecoder().decode(envelope.split("\\.")[0]), StandardCharsets.UTF_8)).getInt("v") == 6
                    && chunk.getSeq() == 1 && chunk.getPart() == 1 && chunk.getTotal() == 1 && chunk.getSentAt() == reply.getLong("at"));
        } finally {
            TestRecords.reset(runner, activity);
        }
    }

    private void checkImplicitTarget() {
        boolean[] targets = ui(() -> {
            TestRecords seed = new TestRecords();
            straps.message.ChatEntry first = incoming(seed, EARLIER), next = incoming(seed, LATEST);
            String[] sent = new String[1];
            MessagesView view = new MessagesView(activity, false, () -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE,
                    outgoing -> {
                        sent[0] = outgoing.getType() + " " + outgoing.getThread() + " " + outgoing.getReply();
                        return kotlin.Unit.INSTANCE;
                    }, (pair, ids) -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE);
            view.setLocked(false);
            view.update(seed.history(first), true);
            View screen = view.getRoot();
            screen.findViewWithTag("thread:" + first.getId()).performClick();
            EditText input = screen.findViewWithTag("composer");
            input.setText("Draft");
            view.update(seed.history(first, next), true);
            screen.findViewWithTag("send").performClick();
            TextView target = screen.findViewWithTag("quote");
            boolean pinned = target.getText().toString().contains(body(EARLIER)) &&
                    ("session.send " + mid(100) + " " + first.getId()).equals(sent[0]);
            input.setText("");
            input.setText("New reply");
            screen.findViewWithTag("send").performClick();
            boolean reset = target.getText().toString().contains(body(LATEST)) &&
                    ("session.send " + mid(100) + " " + next.getId()).equals(sent[0]);
            screen.findViewWithTag("reply:" + first.getId()).performClick();
            input.setText("");
            input.setText("Selected reply");
            screen.findViewWithTag("send").performClick();
            boolean selected = target.getText().toString().contains(body(EARLIER)) &&
                    ("session.send " + mid(100) + " " + first.getId()).equals(sent[0]);
            return new boolean[]{pinned, reset, selected};
        });
        check("implicitTarget", targets[0]);
        check("emptyTarget", targets[1]);
        check("explicitTarget", targets[2]);
    }

    private static straps.message.ChatEntry incoming(TestRecords seed, int index) {
        try {
            return seed.entry(FIRST_MID, "Editor", mid(index), "session.message", mid(100), new JSONObject().put("role", "assistant").put("text", body(index)), false);
        } catch (org.json.JSONException failure) {
            throw new AssertionError(failure);
        }
    }

    private static String mid(int index) { return String.format(Locale.ROOT, "%032x", index); }
    private static String body(int index) { return "Disposable message " + index; }
    private View thread(int index) { return root.findViewWithTag("thread:" + mid(index)); }
    private String status() { return root.<TextView>findViewWithTag("status").getText().toString(); }
    private boolean shows(int index) { return find(inbox, TextView.class, body(index)) != null; }

    private boolean row(String title, int index) {
        View row = thread(index);
        if (row == null || !row.isClickable()) return false;
        String content = texts(row, new StringBuilder()).toString();
        return content.contains(title) && content.contains(body(index));
    }

    private boolean quoted(int index) {
        TextView quote = root.findViewWithTag("quote");
        return quote != null && quote.isShown() && quote.getText().toString().contains(body(index));
    }

    private void open(int index) {
        runner.runOnMainSync(() -> thread(index).performClick());
        await("thread " + index, () -> root.findViewWithTag("composer") != null && root.findViewWithTag("timeline") != null);
        composer = ui(() -> root.findViewWithTag("composer"));
        send = ui(() -> root.findViewWithTag("send"));
        inbox = ui(() -> root.findViewWithTag("timeline"));
    }

    private void back() {
        runner.runOnMainSync(() -> root.findViewWithTag("back").performClick());
        await("thread list", () -> thread(LATEST) != null && thread(OTHER) != null);
    }
    private Rect window() { return activity.getWindowManager().getCurrentWindowMetrics().getBounds(); }
    private boolean imeVisible() { return root.getRootWindowInsets().isVisible(WindowInsets.Type.ime()); }
    private int imeTop() { return window().bottom - root.getRootWindowInsets().getInsets(WindowInsets.Type.ime()).bottom; }

    private static Rect bounds(View v) {
        int[] p = new int[2];
        v.getLocationOnScreen(p);
        return new Rect(p[0], p[1], p[0] + v.getWidth(), p[1] + v.getHeight());
    }

    private static boolean clear(View v, int bottom) {
        Rect visible = new Rect(), screen = bounds(v);
        return !screen.isEmpty() && v.getLocalVisibleRect(visible) && visible.equals(new Rect(0, 0, v.getWidth(), v.getHeight()))
                && screen.top >= 0 && screen.bottom <= bottom;
    }

    private <T> T ui(Supplier<T> read) {
        FutureTask<T> task = new FutureTask<>(read::get);
        runner.runOnMainSync(task);
        try { return task.get(); }
        catch (ExecutionException failure) { throw new AssertionError(failure.getCause()); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }

    private void await(String description, Supplier<Boolean> ready) {
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (!ui(ready)) {
            if (SystemClock.uptimeMillis() >= deadline) fail("Timed out: " + description + "; screen text: " + ui(() -> texts(root, new StringBuilder()).toString()));
            SystemClock.sleep(50);
        }
    }

    private void check(String name, boolean condition) {
        if (name.equals(invert)) assertFalse(name, condition);
        else assertTrue(name, condition);
    }

    private void tap(Rect rect) {
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, rect.centerX(), rect.centerY(), 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { assertTrue("Inject touch", runner.getUiAutomation().injectInputEvent(event, true)); }
            finally { event.recycle(); }
        }
        runner.waitForIdleSync();
    }

    private static StringBuilder texts(View view, StringBuilder out) {
        if (view instanceof TextView) out.append('[').append(((TextView) view).getText()).append(']');
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) texts(((ViewGroup) view).getChildAt(i), out);
        return out;
    }

    private static <T extends View> T find(View view, Class<T> type, String text) {
        if (type.isInstance(view) && (text == null || text.contentEquals(((TextView)view).getText()))) return type.cast(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++) {
                T match = find(group.getChildAt(i), type, text);
                if (match != null) return match;
            }
        }
        return null;
    }
}
