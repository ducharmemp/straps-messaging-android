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
    private static final String SECOND_MID = "00000000000000000000000000000001";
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
        JSONArray entries = new JSONArray();
        for (int i = 0; i < 20; i++) {
            JSONObject message = new JSONObject().put("text", "Disposable message " + i);
            if (i < 2) message.put("from", TITLE);
            entries.put(new JSONObject().put("mid", String.format(Locale.ROOT, "%032x", i)).put("message", message));
        }
        return new JSONObject().put("v", 1).put("reserved", 0).put("pairing", pairing).put("inbox", entries)
                .toString().getBytes(StandardCharsets.UTF_8);
    }

    void run() throws Exception {
        File target = new File(runner.getTargetContext().getNoBackupFilesDir(), "endpoint.bin");
        assertFalse("Run only on a fresh disposable emulator", target.exists());
        try {
            new WrappedState(runner.getTargetContext()).save(state());
            activity = runner.startActivitySync(new Intent(runner.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            root = ui(() -> activity.getWindow().getDecorView());
            await("seeded inbox", () -> find(root, Button.class, "Reply") != null && root.hasWindowFocus());
            composer = ui(() -> find(root, EditText.class, null));
            send = ui(() -> find(root, Button.class, "Send reply"));
            inbox = ui(() -> find(root, ScrollView.class, null));
            int before = ui(() -> inbox.getHeight());
            check("legacy", ui(() -> row("Untitled task", 2) != null));
            check("titles", ui(() -> row(TITLE, 0) != null && row(TITLE, 1) != null));
            Button second = ui(() -> {
                TextView row = row(TITLE, 1);
                ViewGroup group = (ViewGroup) row.getParent();
                return (Button) group.getChildAt(group.indexOfChild(row) + 1);
            });
            check("button", ui(() -> "Reply".contentEquals(second.getText())));
            tap(ui(() -> bounds(second)));
            check("selection", ui(() -> ("Reply to " + TITLE).contentEquals(composer.getHint())));
            tap(ui(() -> bounds(composer)));
            await("visible software keyboard", this::imeVisible);
            runner.getUiAutomation().waitForIdle(500, 10000);
            check("ime", ui(() -> imeVisible() && imeTop() < window().bottom));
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
            check("restored", ui(() -> during > 0 && during < before && inbox.getHeight() == before && clear(second, window().bottom)));
            result.putInt("restoredInboxHeight", ui(() -> inbox.getHeight()));
            result.putString("restoredGeometry", ui(() -> "send=" + bounds(send) + " enabled=" + send.isEnabled() + " window=" + window()
                    + " systemBars=" + root.getRootWindowInsets().getInsets(WindowInsets.Type.systemBars()) + " decor=" + bounds(root)));
            TextView status = ui(() -> (TextView) ((ViewGroup) composer.getParent()).getChildAt(0));
            String idle = ui(() -> status.getText().toString());
            int sendTaps = 0;
            while (sendTaps < 5 && ui(() -> idle.contentEquals(status.getText()))) {
                tap(ui(() -> bounds(send)));
                sendTaps++;
                long until = SystemClock.uptimeMillis() + 2000;
                while (SystemClock.uptimeMillis() < until && ui(() -> idle.contentEquals(status.getText()))) SystemClock.sleep(50);
            }
            result.putInt("sendTaps", sendTaps);
            await("failed loopback submission", () -> find(root, TextView.class, "Operation failed (ConnectException); retry saved submission if needed") != null);
            JSONObject saved = new JSONObject(new String(new WrappedState(runner.getTargetContext()).load(), StandardCharsets.UTF_8));
            JSONObject entry = saved.getJSONArray("pairs").getJSONObject(0);
            JSONObject pending = entry.getJSONObject("pending"), pairing = entry.getJSONObject("pairing"), creds = pairing.getJSONObject("send");
            String envelope = pending.getString("envelope");
            straps.message.Context context = new straps.message.Context(pairing.getString("pair"), creds.getString("route"), pending.getString("mid"), "app-to-editor");
            straps.message.Message reply = straps.message.Codec.INSTANCE.decode(straps.message.Codec.INSTANCE.key(creds.getString("key")), context, envelope);
            check("routing", SECOND_MID.equals(reply.getReplyTo()));
            check("replyVersion", new JSONObject(new String(java.util.Base64.getUrlDecoder().decode(envelope.split("\\.")[0]), StandardCharsets.UTF_8)).getInt("v") == 1 && reply.getFrom() == null);
        } finally {
            if (activity != null) runner.runOnMainSync(activity::finish);
            if (target.exists()) assertTrue("Delete disposable endpoint state", target.delete());
        }
    }

    private TextView row(String title, int index) {
        return find(root, TextView.class, "From: " + title + "\nDisposable message " + index);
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
        if (view instanceof TextView && !(view instanceof Button) && !((TextView) view).getText().toString().startsWith("From: ")) out.append('[').append(((TextView) view).getText()).append(']');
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
