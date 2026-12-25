package straps.message.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Layout;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TableRow;
import android.widget.TextView;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;
import org.json.JSONObject;
import straps.message.ChatEntry;
import straps.message.EndpointClient;
import straps.message.EndpointStore;
import static junit.framework.Assert.*;

final class ApprovalTest {
    private final Instrumentation runner;
    private final String invert;
    private volatile Intent opened;

    ApprovalTest(Instrumentation runner, String invert) {
        this.runner = runner;
        this.invert = invert;
    }

    void run() throws Exception {
        JSONObject expected;
        try (InputStream input = ApprovalTest.class.getResourceAsStream("/pairing-known-answer.json")) {
            expected = new JSONObject(new String(PairingTest.readAll(input), StandardCharsets.UTF_8)).getJSONObject("expected");
        }
        JSONObject app = new JSONObject(expected.getString("bundle")).getJSONObject("app");
        String routes = expected.getString("routes_json"), check = expected.getString("check");
        File target = new File(runner.getTargetContext().getNoBackupFilesDir(), "endpoint.bin");
        assertFalse("Run only on a fresh disposable emulator", target.exists());
        checkSchedule(runner.getTargetContext());
        Instrumentation.ActivityMonitor browser = new Instrumentation.ActivityMonitor() {
            @Override public Instrumentation.ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_VIEW.equals(intent.getAction())) return null;
                opened = intent;
                return new Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        Activity activity = null;
        runner.addMonitor(browser);
        try {
            WrappedState storage = new WrappedState(runner.getTargetContext());
            EndpointClient seed = new EndpointClient(new EndpointStore() {
                @Override public byte[] load() { return null; }
                @Override public void save(byte[] state) { storage.save(state); }
            });
            seed.addPair("Work Laptop", app.toString().getBytes(StandardCharsets.UTF_8), routes, true);
            seed.close();
            ClipboardManager clipboard = ui(() -> runner.getTargetContext().getSystemService(ClipboardManager.class));
            runner.runOnMainSync(() -> clipboard.setPrimaryClip(ClipData.newPlainText("before", "before")));
            ConversationKey removed = new ConversationKey("removed", "agent:missing");
            Intent launch = InboxAlerts.INSTANCE.launch(runner.getTargetContext(), removed);
            activity = runner.startActivitySync(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Activity shown = activity;
            View root = ui(() -> shown.getWindow().getDecorView());
            await(root, "machines", () -> root.hasWindowFocus() && root.findViewWithTag("machines") != null && root.findViewWithTag("machines").isEnabled());
            await(root, "cold notification", () -> find(root, TextView.class, "Conversation no longer available") != null);
            check("notificationLaunch", removed.equals(InboxAlerts.INSTANCE.target(shown.getIntent())));
            runner.runOnMainSync(() -> root.findViewWithTag("machines").performClick());
            await(root, "seeded pair", () -> find(root, Button.class, "Approve on relay") != null && root.hasWindowFocus());
            TextView header = ui(() -> header(root, "Check value: " + check));
            check("approvalSelectable", header != null && ui(header::isTextSelectable));
            Button approve = ui(() -> find(root, Button.class, "Approve on relay"));
            runner.runOnMainSync(approve::performClick);
            await(root, "approval link", () -> opened != null);
            String link = app.getString("origin") + "/admin/#routes=" + Base64.getUrlEncoder().withoutPadding().encodeToString(routes.getBytes(StandardCharsets.UTF_8));
            check("approvalLink", link.equals(opened.getDataString()));
            check("approvalClipboard", check.equals(ui(() -> clipboard.getPrimaryClip().getItemAt(0).getText().toString())));
            check("approvalStatus", ui(() -> find(root, TextView.class, "Check value copied. Paste it on the relay approval page.") != null));
            Intent tap = InboxAlerts.INSTANCE.launch(shown, removed);
            runner.runOnMainSync(() -> runner.callActivityOnNewIntent(shown, tap));
            await(root, "warm notification", () -> find(root, TextView.class, "Conversation no longer available") != null);
            check("notificationIntent", ui(() -> find(root, Button.class, "Approve on relay") != null));
            checkChat(shown);
            checkSubagents(shown);
            checkMarkdown(shown);
        } finally {
            runner.removeMonitor(browser);
            if (activity != null) {
                Activity finished = activity;
                runner.runOnMainSync(finished::finish);
                long deadline = SystemClock.uptimeMillis() + 10000;
                while (!ui(finished::isDestroyed) && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
                assertTrue("Activity destroyed before state cleanup", ui(finished::isDestroyed));
            }
            RefreshSchedule.INSTANCE.set(runner.getTargetContext(), false);
            Field client = MainActivity.class.getDeclaredField("client");
            client.setAccessible(true);
            EndpointClient loaded = (EndpointClient) client.get(null);
            if (loaded != null) loaded.close();
            client.set(null, null);
            if (target.exists()) assertTrue("Delete disposable endpoint state", target.delete());
        }
    }

    private static JobInfo refreshJob(JobScheduler jobs, ComponentName service) {
        for (JobInfo job : jobs.getAllPendingJobs()) if (service.equals(job.getService())) return job;
        return null;
    }

    private void checkSchedule(Context context) {
        JobScheduler jobs = context.getSystemService(JobScheduler.class);
        ComponentName service = new ComponentName(context, PeriodicRefresh.class);
        JobInfo original = refreshJob(jobs, service);
        try {
            if (original != null) jobs.cancel(original.getId());
            boolean scheduled = RefreshSchedule.INSTANCE.set(context, true);
            JobInfo job = refreshJob(jobs, service);
            check("refreshScheduled", scheduled && job != null);
            check("refreshPeriodic", job.isPeriodic() && job.getIntervalMillis() == 15 * 60_000L);
            check("refreshPersisted", job.isPersisted());
            check("refreshNetwork", job.getNetworkType() == JobInfo.NETWORK_TYPE_ANY);
            check("refreshCancelled", RefreshSchedule.INSTANCE.set(context, false) && refreshJob(jobs, service) == null);
        } finally {
            for (JobInfo job : jobs.getAllPendingJobs()) if (service.equals(job.getService())) jobs.cancel(job.getId());
            if (original != null) assertEquals(JobScheduler.RESULT_SUCCESS, jobs.schedule(original));
        }
    }
    private static ChatEntry event(String mid, String kind, String text) throws Exception {
        return event(mid, "Task", "11111111111111111111111111111111", new JSONObject().put("kind", kind).put("text", text));
    }

    private static ChatEntry event(String mid, String title, String thread, JSONObject data) throws Exception {
        JSONObject part = new JSONObject().put("id", mid).put("part", 1).put("total", 1).put("data", data.toString());
        straps.message.Message message = new straps.message.Message("STRAPS/1 " + part, null, title, thread);
        return new ChatEntry("22222222222222222222222222222222", "Editor", mid, message, false, false, false);
    }

    private void checkChat(Activity activity) throws Exception {
        ChatEntry user = event("33333333333333333333333333333333", "user", "Run the tests");
        ChatEntry assistant = event("44444444444444444444444444444444", "assistant", "Tests passed");
        ChatEntry emptyUser = event("55555555555555555555555555555555", "user", "");
        ChatEntry emptyAssistant = event("66666666666666666666666666666666", "assistant", "");
        ChatEntry other = new ChatEntry("77777777777777777777777777777777", "Laptop", "88888888888888888888888888888888",
                assistant.getMessage(), false, false, false);
        ui(() -> {
            MessagesView view = new MessagesView(activity, false, () -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE,
                    outgoing -> kotlin.Unit.INSTANCE, (pair, mids) -> kotlin.Unit.INSTANCE);
            view.setLocked(false);
            View screen = view.getRoot();
            ConversationKey key = Conversations.INSTANCE.key(user);
            view.update(java.util.Arrays.asList(user, other), java.util.Collections.emptyList(), true);
            check("notificationFresh", view.openNotification(key) && showsReply(screen, user));
            view.back();
            screen.findViewWithTag("machines").performClick();
            view.update(java.util.Arrays.asList(user, other, assistant), java.util.Collections.emptyList(), true);
            check("notificationWarm", view.getSettings().getParent() != null && view.openNotification(key) && showsReply(screen, assistant));
            view.update(java.util.Collections.singletonList(other), java.util.Collections.emptyList(), true);
            check("notificationRemoved", !view.openNotification(key) && screen.findViewWithTag("thread:" + other.getMid()) != null);
            view.update(java.util.Arrays.asList(emptyUser, emptyAssistant, user, assistant), java.util.Collections.emptyList(), true);
            screen.findViewWithTag("thread:" + assistant.getMid()).performClick();
            View timeline = screen.findViewWithTag("timeline");
            View emptyUserLine = (View) timeline.findViewWithTag("reply:" + emptyUser.getMid()).getParent();
            View emptyAssistantLine = (View) timeline.findViewWithTag("reply:" + emptyAssistant.getMid()).getParent();
            check("chatEmptyUser", find(emptyUserLine, TextView.class, "Empty message") != null);
            check("chatEmptyAssistant", find(emptyAssistantLine, TextView.class, "Empty message") != null);
            TextView question = find(timeline, TextView.class, "Run the tests");
            TextView answer = find(timeline, TextView.class, "Tests passed");
            check("chatUserBody", question != null);
            check("chatAssistantBody", answer != null);
            LinearLayout userLine = (LinearLayout) question.getParent().getParent();
            LinearLayout assistantLine = (LinearLayout) answer.getParent().getParent();
            check("chatUserEnd", (userLine.getGravity() & Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) == Gravity.END);
            check("chatAssistantStart", (assistantLine.getGravity() & Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK) == Gravity.START);
            Button reply = find(userLine, Button.class, "Reply");
            check("chatUserReply", reply != null && reply.isEnabled() && ("reply:" + user.getMid()).equals(reply.getTag()));
            check("chatUserStatus", find(userLine, TextView.class, "Pending") == null && find(userLine, TextView.class, "Submitted") == null);
            return null;
        });
    }

    private void checkSubagents(Activity activity) throws Exception {
        ChatEntry parent = event("33333333333333333333333333333333", "user", "Run the tests");
        String thread = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        ChatEntry metadata = event("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "Reviewer", thread,
                new JSONObject().put("kind", "subagent").put("text", "Task").put("parent", parent.getMessage().getThreadId()).put("status", "working"));
        ChatEntry child = event("cccccccccccccccccccccccccccccccc", "Reviewer", thread,
                new JSONObject().put("kind", "question").put("text", "Which tests?").put("request", "dddddddddddddddddddddddddddddddd").put("free", true));
        ui(() -> {
            MessagesView view = new MessagesView(activity, false, () -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE,
                    outgoing -> kotlin.Unit.INSTANCE, (pair, mids) -> kotlin.Unit.INSTANCE);
            view.setLocked(false);
            View screen = view.getRoot();
            String row = "child:" + Conversations.INSTANCE.key(child).getId();
            view.update(java.util.Arrays.asList(parent, metadata, child), java.util.Collections.emptyList(), true);
            View root = screen.findViewWithTag("thread:" + parent.getMid());
            check("subagentInbox", root != null && screen.findViewWithTag("thread:" + child.getMid()) == null && screen.findViewWithTag(row) == null);
            root.performClick();
            View toggle = screen.findViewWithTag("subagents");
            check("subagentCollapsed", toggle != null && screen.findViewWithTag(row) == null);
            TextView composer = screen.findViewWithTag("composer");
            composer.setText("Parent draft");
            toggle.performClick();
            View reviewer = screen.findViewWithTag(row);
            check("subagentExpanded", reviewer != null && showsReply(screen, parent));
            reviewer.performClick();
            View timeline = screen.findViewWithTag("timeline");
            check("subagentTimeline", timeline != null && find(timeline, TextView.class, "Which tests?") != null && !showsReply(screen, parent));
            check("subagentNoComposer", screen.findViewWithTag("composer") == null);
            View review = timeline.findViewWithTag("review:" + child.getMid());
            check("subagentReview", review != null && review.isEnabled() && review.isClickable());
            view.back();
            TextView restored = screen.findViewWithTag("composer");
            check("subagentBack", showsReply(screen, parent) && restored != null && "Parent draft".contentEquals(restored.getText()));

            view.back();
            view.update(java.util.Arrays.asList(parent, child), java.util.Collections.emptyList(), true);
            screen.findViewWithTag("thread:" + child.getMid()).performClick();
            TextView childComposer = screen.findViewWithTag("composer");
            childComposer.setText("Child draft");
            view.update(java.util.Arrays.asList(parent, child, metadata), java.util.Collections.emptyList(), true);
            TextView draft = find(screen.findViewWithTag("timeline"), TextView.class, "Child draft");
            check("subagentDraftSelectable", draft != null && draft.isTextSelectable() && screen.findViewWithTag("composer") == null);
            view.back();
            TextView parentComposer = screen.findViewWithTag("composer");
            check("subagentParentDraft", showsReply(screen, parent) && parentComposer != null && "Parent draft".contentEquals(parentComposer.getText()));
            return null;
        });
    }
    private void checkMarkdown(Activity activity) throws Exception {
        String destination = "https://example.com/build?id=7";
        String wide = "val wide = \"" + new String(new char[200]).replace('\0', 'x') + "\"";
        String neighbor = "https://example.com/tests";
        String links = "build log, tests follow";
        ChatEntry answer = event("33333333333333333333333333333333", "assistant", "Some **bold** text\n\n```\n" + wide + "\n```\n\n"
                + "| Name | Count |\n|---|--:|\n| a | 1 |\n\n[build log](" + destination + ")[, tests](" + neighbor + ") follow");
        JSONObject permission = new JSONObject().put("kind", "permission").put("text", "rm **/__pycache__")
                .put("request", "dddddddddddddddddddddddddddddddd").put("choices", new org.json.JSONArray().put("Yes"));
        ChatEntry request = event("44444444444444444444444444444444", "Task", "11111111111111111111111111111111", permission);
        View screen = ui(() -> {
            MessagesView view = new MessagesView(activity, false, () -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE,
                    outgoing -> kotlin.Unit.INSTANCE, (pair, mids) -> kotlin.Unit.INSTANCE);
            view.setLocked(false);
            activity.setContentView(view.getRoot());
            view.update(java.util.Arrays.asList(answer, request), java.util.Collections.emptyList(), true);
            view.openNotification(Conversations.INSTANCE.key(answer));
            return view.getRoot();
        });
        await(screen, "Markdown layout", () -> screen.hasWindowFocus() && find(screen, TextView.class, links) != null
                && find(screen, TextView.class, links).getHeight() > 0);
        TextView bold = ui(() -> find(screen, TextView.class, "Some bold text"));
        Spanned words = (Spanned) bold.getText();
        StyleSpan[] styles = words.getSpans(0, words.length(), StyleSpan.class);
        check("chatMarkdownBold", styles.length == 1 && styles[0].getStyle() == Typeface.BOLD
                && words.getSpanStart(styles[0]) == 5 && words.getSpanEnd(styles[0]) == 9);
        check("chatMarkdownSpeaker", "Assistant: Some bold text".contentEquals(bold.getContentDescription()));
        TextView code = ui(() -> find(screen, TextView.class, wide));
        check("chatMarkdownCode", code != null && code.getTypeface() == Typeface.MONOSPACE && code.isTextSelectable());
        HorizontalScrollView scroller = (HorizontalScrollView) code.getParent();
        check("chatMarkdownCodeWidth", ui(() -> scroller.canScrollHorizontally(1)));
        TextView count = ui(() -> find(screen, TextView.class, "1"));
        check("chatMarkdownTable", count != null && count.getParent() instanceof TableRow
                && ((TableRow) count.getParent()).indexOfChild(count) == 1);
        check("chatMarkdownPermission", ui(() -> find(screen, TextView.class, "rm **/__pycache__") != null));
        TextView link = ui(() -> find(screen, TextView.class, links));
        runner.runOnMainSync(() -> link.requestRectangleOnScreen(new android.graphics.Rect(0, 0, link.getWidth(), link.getHeight()), true));
        runner.waitForIdleSync();
        opened = null;
        press(link, links.length() - 2, 2, 0);
        SystemClock.sleep(1000);
        check("chatMarkdownDrag", ui(screen::hasWindowFocus));
        press(link, 2, 2, 0);
        AccessibilityNodeInfo sheet = window(destination);
        check("chatMarkdownLink", sheet != null && opened == null);
        sheet.findAccessibilityNodeInfosByText("Open in browser").get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
        await(screen, "link opened", () -> opened != null);
        check("chatMarkdownOpen", destination.equals(opened.getDataString()));
        await(screen, "sheet closed", screen::hasWindowFocus);
        press(link, 9, 9, 0);
        sheet = window(neighbor);
        check("chatMarkdownAdjacent", sheet != null);
        opened = null;
        sheet.findAccessibilityNodeInfosByText("Open in browser").get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
        await(screen, "second sheet closed", () -> opened != null && screen.hasWindowFocus());
        press(link, 2, 2, ViewConfiguration.getLongPressTimeout() + 300);
        SystemClock.sleep(1000);
        check("chatMarkdownSelect", ui(() -> link.hasSelection() && screen.hasWindowFocus()));
    }

    private AccessibilityNodeInfo window(String text) {
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (SystemClock.uptimeMillis() < deadline) {
            AccessibilityNodeInfo shown = runner.getUiAutomation().getRootInActiveWindow();
            if (shown != null && !shown.findAccessibilityNodeInfosByText(text).isEmpty()) return shown;
            SystemClock.sleep(50);
        }
        return null;
    }

    private float[] point(TextView view, int offset) {
        return ui(() -> {
            int[] origin = new int[2];
            view.getLocationOnScreen(origin);
            Layout layout = view.getLayout();
            int line = layout.getLineForOffset(offset);
            return new float[]{origin[0] + view.getTotalPaddingLeft() + layout.getPrimaryHorizontal(offset) + 2,
                    origin[1] + view.getTotalPaddingTop() + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f};
        });
    }

    private void press(TextView view, int from, int to, long hold) {
        float[] start = point(view, from), end = point(view, to);
        long down = SystemClock.uptimeMillis();
        touch(down, MotionEvent.ACTION_DOWN, start);
        if (from != to) touch(down, MotionEvent.ACTION_MOVE, end);
        SystemClock.sleep(hold);
        touch(down, MotionEvent.ACTION_UP, end);
        runner.waitForIdleSync();
    }

    private void touch(long down, int action, float[] point) {
        MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0], point[1], 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try { assertTrue("Inject touch", runner.getUiAutomation().injectInputEvent(event, true)); }
        finally { event.recycle(); }
    }

    private static boolean showsReply(View screen, ChatEntry entry) {
        View timeline = screen.findViewWithTag("timeline");
        return timeline != null && timeline.findViewWithTag("reply:" + entry.getMid()) != null;
    }
    private void check(String name, boolean condition) {
        if (name.equals(invert)) assertFalse(name, condition);
        else assertTrue(name, condition);
    }

    private <T> T ui(Supplier<T> read) {
        FutureTask<T> task = new FutureTask<>(read::get);
        runner.runOnMainSync(task);
        try { return task.get(); }
        catch (ExecutionException failure) { throw new AssertionError(failure.getCause()); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }

    private void await(View root, String description, Supplier<Boolean> ready) {
        long deadline = SystemClock.uptimeMillis() + 10000;
        while (!ui(ready)) {
            if (SystemClock.uptimeMillis() >= deadline) fail("Timed out: " + description + "; screen text: " + ui(() -> texts(root, new StringBuilder()).toString()));
            SystemClock.sleep(50);
        }
    }

    private static TextView header(View view, String line) {
        if (view instanceof TextView && !(view instanceof Button)) {
            String text = ((TextView) view).getText().toString();
            if (text.equals(line) || text.endsWith("\n" + line)) return (TextView) view;
        }
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            TextView match = header(((ViewGroup) view).getChildAt(i), line);
            if (match != null) return match;
        }
        return null;
    }

    private static StringBuilder texts(View view, StringBuilder out) {
        if (view instanceof TextView) out.append('[').append(((TextView) view).getText()).append(']');
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) texts(((ViewGroup) view).getChildAt(i), out);
        return out;
    }

    private static <T extends View> T find(View view, Class<T> type, String text) {
        if (type.isInstance(view) && (text == null || text.contentEquals(((TextView) view).getText()))) return type.cast(view);
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) {
            T match = find(((ViewGroup) view).getChildAt(i), type, text);
            if (match != null) return match;
        }
        return null;
    }
}
