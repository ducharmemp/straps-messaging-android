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
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TableRow;
import android.widget.TextView;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;
import org.json.JSONArray;
import org.json.JSONObject;
import straps.message.ChatEntry;
import straps.message.EndpointClient;
import straps.message.EndpointStore;
import straps.message.MachineInfo;
import straps.message.MachineProcess;
import straps.message.MachineSystem;
import straps.message.Sample;
import straps.message.SessionItem;
import straps.message.SessionProcesses;
import straps.message.Sessions;
import straps.message.Snapshot;
import straps.message.StoredThread;
import straps.message.Usage;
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
        assertFalse("Run only on a fresh disposable emulator", target.exists() || SqliteRecords.Companion.file(runner.getTargetContext()).exists());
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
            try (SqliteRecords rows = new SqliteRecords(runner.getTargetContext()); EndpointClient seed = new EndpointClient(new EndpointStore() {
                @Override public byte[] load() { return null; }
                @Override public void save(byte[] state) { storage.save(state); }
            }, rows)) {
                seed.addPair("Work Laptop", app.toString().getBytes(StandardCharsets.UTF_8), routes, true);
            }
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
            checkMachines(shown, root, app.getString("pair"));
            runner.runOnMainSync(shown::onBackPressed);
            checkTabs(shown, root, app.getString("pair"));
            checkChat(shown);
            checkStatus(shown);
            checkSubagents(shown);
            checkBubbleWidth(shown);
            checkMarkdown(shown);
            checkConversation(shown);
            checkRebuild(shown);
            checkLive(shown);
        } finally {
            runner.removeMonitor(browser);
            RefreshSchedule.INSTANCE.set(runner.getTargetContext(), false);
            TestRecords.reset(runner, activity);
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
    private static final String PAIR = "22222222222222222222222222222222", THREAD = "11111111111111111111111111111111";
    private static final String CHILD = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", REQUEST = "dddddddddddddddddddddddddddddddd";

    private static ChatEntry message(TestRecords seed, String id, String role, String text) throws Exception {
        return seed.entry(PAIR, "Editor", id, "session.message", THREAD, new JSONObject().put("role", role).put("text", text), false);
    }

    private static ChatEntry prompt(TestRecords seed, String id, String thread, String request, String kind, String text, boolean free, String... choices) throws Exception {
        JSONObject body = new JSONObject().put("request", request).put("kind", kind).put("text", text).put("choices", new JSONArray(Arrays.asList(choices))).put("free", free);
        return seed.entry(PAIR, "Editor", id, "session.prompt", thread, body, false);
    }

    private MessagesView view(Activity activity, List<Outgoing> submitted) {
        MessagesView view = new MessagesView(activity, false, () -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE,
                outgoing -> { submitted.add(outgoing); return kotlin.Unit.INSTANCE; }, (pair, ids) -> kotlin.Unit.INSTANCE, () -> kotlin.Unit.INSTANCE);
        view.setLocked(false);
        return view;
    }

    private void checkMachines(Activity activity, View root, String pair) throws Exception {
        Field client = MainActivity.class.getDeclaredField("client"), records = MainActivity.class.getDeclaredField("records");
        client.setAccessible(true);
        records.setAccessible(true);
        String id = "99999999999999999999999999999999";
        assertTrue("Insert a record while Settings is open", ((SqliteRecords) records.get(null)).insert(TestRecords.stored(pair, id, THREAD, "session.message", System.currentTimeMillis(),
                new JSONObject().put("role", "assistant").put("text", "Arrived on Settings"), true)));
        Method update = MainActivity.class.getDeclaredMethod("update", String.class, boolean.class, boolean.class, Snapshot.class);
        update.setAccessible(true);
        update.invoke(activity, "", true, false, ((EndpointClient) client.get(null)).snapshot());
        runner.waitForIdleSync();
        assertTrue("Settings stays open when a turn completes", ui(() -> find(root, Button.class, "Approve on relay") != null && root.findViewWithTag("thread:" + id) == null));
        runner.runOnMainSync(activity::onBackPressed);
        runner.waitForIdleSync();
        check("chatMachinesKept", ui(() -> find(root, Button.class, "Approve on relay") == null && root.findViewWithTag("thread:" + id) != null));
        runner.runOnMainSync(() -> root.findViewWithTag("machines").performClick());
        runner.waitForIdleSync();
    }

    private void checkTabs(Activity activity, View root, String pair) throws Exception {
        runner.runOnMainSync(() -> root.findViewWithTag("tab:machines").performClick());
        runner.waitForIdleSync();
        check("machinesTab", ui(() -> root.findViewWithTag("tab:machines").isSelected() && !root.findViewWithTag("tab:messages").isSelected() && root.findViewWithTag("machine:" + pair) != null
                && root.findViewWithTag("back") == null));
        await(root, "live note", () -> root.findViewWithTag("live:" + pair) != null
                && ((TextView) root.findViewWithTag("live:" + pair)).getText().toString().startsWith("Waiting for live data. "));
        check("machinesThreads", threads("live-") == 1 && threads("watch-") == 1);
        runner.runOnMainSync(() -> root.findViewWithTag("machines").performClick());
        runner.waitForIdleSync();
        check("machinesSettings", ui(() -> find(root, Button.class, "Approve on relay") != null && root.findViewWithTag("tab:machines") == null && find(root, TextView.class, "Settings") != null));
        check("machinesStopped", settled(0));
        runner.runOnMainSync(activity::onBackPressed);
        check("machinesSettingsBack", ui(() -> root.findViewWithTag("tab:machines") != null && root.findViewWithTag("tab:machines").isSelected()));
        assertTrue("Live threads before the Activity stops", settled(1));
        assertTrue("Activity moved to the background", ui(() -> activity.moveTaskToBack(true)));
        check("machinesPaused", settled(0));
        runner.getTargetContext().startActivity(new Intent(runner.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        await(root, "Machines tab after the return", () -> root.hasWindowFocus() && root.findViewWithTag("tab:machines") != null && root.findViewWithTag("tab:machines").isSelected());
        check("machinesResumed", settled(1));
        java.lang.reflect.Method choose = MainActivity.class.getDeclaredMethod("choosePairing");
        choose.setAccessible(true);
        Field confirmation = MainActivity.class.getDeclaredField("confirmation");
        confirmation.setAccessible(true);
        ui(() -> { try { return choose.invoke(activity); } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); } });
        android.app.AlertDialog dialog = (android.app.AlertDialog) ui(() -> { try { return confirmation.get(activity); } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); } });
        assertTrue("Confirmation dialog shown", dialog != null && ui(dialog::isShowing));
        check("machinesDialog", settled(0));
        runner.runOnMainSync(() -> dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick());
        assertTrue("Live threads after the dialog closes", settled(1));
        Field client = MainActivity.class.getDeclaredField("client"), session = MainActivity.class.getDeclaredField("session");
        client.setAccessible(true);
        session.setAccessible(true);
        session.set(null, new straps.message.PairingSession((EndpointClient) client.get(null), new straps.message.HttpSlots("https://relay.example", url -> { throw new AssertionError("unused"); }),
                "https://relay.example", new byte[16], new straps.message.AppSecrets(new byte[32], null, null), new straps.message.Timing(1, 1, 1, 1, 1), new java.security.SecureRandom(), () -> 0L, state -> kotlin.Unit.INSTANCE));
        check("machinesPairing", settled(0));
        session.set(null, null);
        assertTrue("Live threads after the pairing session ends", settled(1));
        runner.runOnMainSync(activity::onBackPressed);
        check("machinesBack", ui(() -> root.findViewWithTag("tab:messages").isSelected() && !activity.isFinishing()));
    }

    private static boolean settled(int each) {
        long deadline = SystemClock.uptimeMillis() + 30000;
        while ((threads("live-") != each || threads("watch-") != each) && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50);
        return threads("live-") == each && threads("watch-") == each;
    }

    private static int threads(String prefix) {
        int count = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) if (thread.getName().startsWith(prefix)) count++;
        return count;
    }

    private static Sample sample(int cpu, int cut, MachineProcess... processes) {
        List<SessionProcesses> sessions = processes.length == 0 ? Collections.emptyList() : Collections.singletonList(new SessionProcesses(THREAD, Arrays.asList(processes)));
        return new Sample(TestRecords.AT, cpu, Arrays.asList(5, 95), Arrays.asList(0.5, 1.0, 2.0), new Usage(1L << 30, 4L << 30), new Usage(0, 1L << 30), 2048, 1024, sessions, cut);
    }

    private void checkLive(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        ChatEntry first = message(seed, "33333333333333333333333333333333", "assistant", "First output");
        ChatEntry second = message(seed, "44444444444444444444444444444444", "assistant", "Second output");
        seed.sessions.put(PAIR, new Sessions(Collections.singletonList(item(THREAD, "working", null)), 0, TestRecords.AT + 1));
        seed.machineAge.put(PAIR, 5_000L);
        MachineSystem system = new MachineSystem("NixOS", "6.18", "x86_64", "Ryzen", 2, 4L << 30, TestRecords.AT - 90_000_000L);
        seed.machines.put(PAIR, new MachineInfo("rincewind", null, true));
        MessagesView[] made = new MessagesView[1];
        View screen = ui(() -> {
            made[0] = view(activity, new ArrayList<>());
            activity.setContentView(made[0].getRoot());
            made[0].update(seed.history(first), true);
            made[0].getRoot().findViewWithTag("tab:machines").performClick();
            return made[0].getRoot();
        });
        MessagesView view = made[0];
        View card = ui(() -> screen.findViewWithTag("machine:" + PAIR));
        check("machineNoSystem", card != null && ui(() -> find(card, TextView.class, "rincewind") != null && find(card, TextView.class, "Editor") != null && screen.findViewWithTag("metrics:" + PAIR).getVisibility() == View.GONE));
        seed.machines.put(PAIR, new MachineInfo("rincewind", system, true));
        runner.runOnMainSync(() -> view.refresh(seed.history(first)));
        check("machineIdentity", ui(() -> screen.findViewWithTag("machine:" + PAIR) == card && shows(card, "NixOS · 6.18 · x86_64") && shows(card, "Ryzen · 2 cores · 4.0 GiB")));
        List<Sample> samples = new ArrayList<>();
        samples.add(sample(80, 0));
        samples.add(sample(23, 3, new MachineProcess(4242, "cargo", 312, 1L << 20)));
        LiveView[] live = {new LiveView(LiveStatus.LIVE, samples, null, null)};
        runner.runOnMainSync(() -> view.live(pair -> live[0]));
        await(screen, "machine layout", () -> screen.findViewWithTag("cpu-history:" + PAIR).getHeight() > 0 && screen.findViewWithTag("cores:" + PAIR).getHeight() > 0 && screen.findViewWithTag("cpu:" + PAIR).getWidth() > 0);
        check("machineMetrics", ui(() -> shows(card, "[Live]") && shows(card, "CPU 23%") && shows(card, "Memory 1.0 GiB of 4.0 GiB") && shows(card, "Swap 0 B of 1.0 GiB") && shows(card, "Load 0.50 · 1.00 · 2.00")
                && shows(card, "Network receive 2.0 KiB/s · transmit 1.0 KiB/s") && shows(card, "Up 1 d 1 h")));
        check("machineProcesses", ui(() -> {
            View processes = screen.findViewWithTag("processes:" + PAIR);
            return shows(processes, "[Listed task]") && shows(processes, "[cargo][PID 4242 · 312% · 1.0 MiB]") && shows(card, "3 more processes not shown");
        }));
        check("machineDescriptions", ui(() -> "CPU 23%".contentEquals(screen.findViewWithTag("cpu:" + PAIR).getContentDescription())
                && "Use per core: 5%, 95%".contentEquals(screen.findViewWithTag("cores:" + PAIR).getContentDescription())
                && "Memory 1.0 GiB of 4.0 GiB".contentEquals(screen.findViewWithTag("memory:" + PAIR).getContentDescription())
                && "Swap 0 B of 1.0 GiB".contentEquals(screen.findViewWithTag("swap:" + PAIR).getContentDescription())
                && "CPU history, 2 samples: latest 23%, highest 80%".contentEquals(screen.findViewWithTag("cpu-history:" + PAIR).getContentDescription())
                && screen.findViewWithTag("network-history:" + PAIR).getContentDescription().toString().startsWith("Network history, 2 samples: receive latest 2.0 KiB/s")));
        runner.runOnMainSync(() -> view.refresh(seed.history(first)));
        check("machineUptime", ui(() -> shows(card, "Up 1 d 1 h")));
        seed.machines.put(PAIR, new MachineInfo("rince\u202Ewind\uDB40\uDC41", system, true));
        List<Sample> named = new ArrayList<>(samples);
        named.add(sample(23, 0, new MachineProcess(1, "car\uDB40\uDC41go", 0, 0)));
        runner.runOnMainSync(() -> { view.refresh(seed.history(first)); view.live(pair -> new LiveView(LiveStatus.LIVE, named, null, null)); });
        check("machineShownText", ui(() -> shows(card, "[rince\uFFFDwind\uFFFD]") && shows(card, "[car\uFFFDgo]")));
        ChatEntry asked = prompt(seed, "55555555555555555555555555555555", THREAD, REQUEST, "permission", "Run it?", false, "Yes");
        ChatEntry question = prompt(seed, "66666666666666666666666666666666", CHILD, "99999999999999999999999999999999", "question", "Which one?", true);
        runner.runOnMainSync(() -> view.refresh(seed.history(first, asked)));
        boolean one = ui(() -> tab(screen, "Messages (1)", "Messages, 1 open request"));
        seed.sessions.put(PAIR, new Sessions(Arrays.asList(item(THREAD, "working", null), item(CHILD, "working", null)), 0, TestRecords.AT + 1));
        runner.runOnMainSync(() -> view.refresh(seed.history(first, asked, question)));
        check("machineRequests", one && ui(() -> tab(screen, "Messages (2)", "Messages, 2 open requests") && screen.findViewWithTag("tab:machines").isSelected()));
        runner.runOnMainSync(() -> view.refresh(seed.history(first)));
        check("machineRequestsClosed", ui(() -> tab(screen, "Messages", "Messages")));
        View meter = ui(() -> screen.findViewWithTag("cpu:" + PAIR));
        android.widget.ScrollView list = ui(() -> screen.findViewWithTag("list"));
        runner.runOnMainSync(() -> ((ViewGroup) list.getChildAt(0)).setMinimumHeight(list.getHeight() * 2));
        await(screen, "scrollable machines", () -> !list.isLayoutRequested() && list.canScrollVertically(1));
        int offset = ui(() -> { list.scrollTo(0, 60); return list.getScrollY(); });
        samples.add(sample(41, 0));
        live[0] = new LiveView(LiveStatus.LIVE, samples, null, null);
        runner.runOnMainSync(() -> view.live(pair -> live[0]));
        runner.waitForIdleSync();
        check("machineInPlace", ui(() -> screen.findViewWithTag("cpu:" + PAIR) == meter && "CPU 41%".contentEquals(meter.getContentDescription()) && offset == 60 && list.getScrollY() == offset
                && shows(card, "No processes from Straps sessions") && screen.findViewWithTag("cut:" + PAIR).getVisibility() == View.GONE));
        seed.machineAge.put(PAIR, 179_000L);
        runner.runOnMainSync(() -> view.refresh(seed.history(first)));
        boolean before = !ui(() -> shows(card, "Editor not seen for 3 min"));
        seed.machineAge.put(PAIR, 181_000L);
        runner.runOnMainSync(() -> view.refresh(seed.history(first, second)));
        check("machineUnseen", before && ui(() -> screen.findViewWithTag("tab:machines").isSelected() && screen.findViewWithTag("machine:" + PAIR) == card && card.isAttachedToWindow()
                && shows(card, "Editor not seen for 3 min") && screen.findViewWithTag("thread:" + second.getId()) == null));
        live[0] = new LiveView(LiveStatus.STOPPED, samples, straps.message.Watch.UNSEEN, null);
        runner.runOnMainSync(() -> view.live(pair -> live[0]));
        check("machineStopped", ui(() -> shows(card, "Live data stopped. Editor not seen for 3 min") && screen.findViewWithTag("metrics:" + PAIR).getAlpha() < 1f));
        runner.runOnMainSync(() -> view.openNotification(Conversations.INSTANCE.sessionKey(PAIR, THREAD)));
        boolean opened = ui(() -> showsReply(screen, second) && screen.findViewWithTag("tab:machines") == null);
        runner.runOnMainSync(view::back);
        check("machineNotification", opened && ui(() -> screen.findViewWithTag("tab:messages").isSelected() && screen.findViewWithTag("thread:" + second.getId()) != null));
        Exception unsaved = null;
        try {
            new WrappedState(new android.content.ContextWrapper(runner.getTargetContext()) {
                @Override public File getNoBackupFilesDir() { return new File("/proc/straps"); }
            }).save(new byte[] {1});
        } catch (Exception failure) { unsaved = failure; }
        Exception cause = unsaved;
        runner.runOnMainSync(() -> {
            view.openNotification(Conversations.INSTANCE.sessionKey(PAIR, THREAD));
            view.back();
            screen.findViewWithTag("tab:machines").performClick();
            view.live(pair -> new LiveView(LiveStatus.STOPPED, samples, null, new straps.message.StorageException("persistence failed", cause)));
        });
        check("machineStorage", cause instanceof java.io.IOException && ui(() -> shows(card, "Live data stopped. The phone could not save its state.")));
        for (String opener : Arrays.asList("tab:machines", "machines")) {
            boolean left = ui(() -> {
                view.update(seed.history(first), true);
                screen.findViewWithTag(opener).performClick();
                view.clear();
                return view.getScreen() == Screen.MESSAGES && !view.back();
            });
            check("machineLost", left);
            runner.runOnMainSync(() -> view.setLocked(false));
        }
    }

    private static boolean tab(View screen, String text, String description) {
        Button button = screen.findViewWithTag("tab:messages");
        return text.contentEquals(button.getText()) && description.contentEquals(button.getContentDescription());
    }

    private void checkConversation(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        ChatEntry first = message(seed, "33333333333333333333333333333333", "assistant", "First output");
        ChatEntry second = message(seed, "44444444444444444444444444444444", "assistant", "Second output");
        ChatEntry other = seed.entry("77777777777777777777777777777777", "Laptop", "88888888888888888888888888888888", "session.message", THREAD,
                new JSONObject().put("role", "assistant").put("text", "Other machine"), false);
        MessagesView[] made = new MessagesView[1];
        View screen = ui(() -> {
            made[0] = view(activity, new ArrayList<>());
            activity.setContentView(made[0].getRoot());
            made[0].update(seed.history(first), true);
            made[0].openNotification(Conversations.INSTANCE.sessionKey(PAIR, THREAD));
            return made[0].getRoot();
        });
        MessagesView view = made[0];
        await(screen, "conversation layout", () -> screen.hasWindowFocus() && screen.findViewWithTag("composer") != null && screen.findViewWithTag("bubble:" + first.getId()).getWidth() > 0);
        EditText composer = ui(() -> screen.findViewWithTag("composer"));
        runner.runOnMainSync(() -> { composer.setText("Draft text"); composer.requestFocus(); composer.setSelection(2, 7); });
        View bubble = ui(() -> screen.findViewWithTag("bubble:" + first.getId()));
        runner.runOnMainSync(() -> view.refresh(seed.history(first, other)));
        check("chatOtherPairKept", ui(() -> screen.findViewWithTag("bubble:" + first.getId()) == bubble && composer.getSelectionStart() == 2 && composer.getSelectionEnd() == 7));
        runner.runOnMainSync(() -> view.refresh(seed.history(first, other, second)));
        check("chatOwnPairRebuilt", ui(() -> screen.findViewWithTag("bubble:" + first.getId()) != bubble && screen.findViewWithTag("bubble:" + second.getId()) != null));
        check("chatSelectionKept", ui(() -> screen.findViewWithTag("composer") == composer && composer.hasFocus() && composer.getSelectionStart() == 2 && composer.getSelectionEnd() == 7
                && "Draft text".contentEquals(composer.getText())));
        runner.runOnMainSync(view::back);
        check("chatOtherPairAdopted", ui(() -> screen.findViewWithTag("thread:" + other.getId()) != null && screen.findViewWithTag("thread:" + second.getId()) != null));
    }

    private void checkChat(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        ChatEntry user = message(seed, "33333333333333333333333333333333", "user", "Run the tests");
        ChatEntry assistant = message(seed, "44444444444444444444444444444444", "assistant", "Tests passed");
        ChatEntry emptyUser = message(seed, "55555555555555555555555555555555", "user", "");
        ChatEntry emptyAssistant = message(seed, "66666666666666666666666666666666", "assistant", "");
        ChatEntry other = seed.entry("77777777777777777777777777777777", "Laptop", "88888888888888888888888888888888", "session.message", THREAD,
                new JSONObject().put("role", "assistant").put("text", "Tests passed"), false);
        ui(() -> {
            MessagesView view = view(activity, new ArrayList<>());
            View screen = view.getRoot();
            ConversationKey key = Conversations.INSTANCE.sessionKey(PAIR, THREAD);
            view.update(seed.history(user, other), true);
            check("notificationFresh", view.openNotification(key) && showsReply(screen, user));
            view.back();
            screen.findViewWithTag("machines").performClick();
            view.update(seed.history(user, other, assistant), true);
            check("notificationWarm", view.getSettings().getParent() != null && view.openNotification(key) && showsReply(screen, assistant));
            view.update(seed.history(other), true);
            check("notificationRemoved", !view.openNotification(key) && screen.findViewWithTag("thread:" + other.getId()) != null);
            view.update(seed.history(emptyUser, emptyAssistant, user, assistant), true);
            screen.findViewWithTag("thread:" + assistant.getId()).performClick();
            View timeline = screen.findViewWithTag("timeline");
            View emptyUserLine = (View) timeline.findViewWithTag("reply:" + emptyUser.getId()).getParent();
            View emptyAssistantLine = (View) timeline.findViewWithTag("reply:" + emptyAssistant.getId()).getParent();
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
            check("chatUserReply", reply != null && reply.isEnabled() && ("reply:" + user.getId()).equals(reply.getTag()));
            check("chatUserStatus", find(userLine, TextView.class, "Pending") == null && find(userLine, TextView.class, "Submitted") == null);
            MessagesView counted = view(activity, new ArrayList<>());
            counted.update(seed.history(user), true);
            counted.refresh(seed.history(assistant));
            check("chatRefreshIds", counted.getRoot().findViewWithTag("thread:" + assistant.getId()) != null && counted.getRoot().findViewWithTag("thread:" + user.getId()) == null);
            return null;
        });
    }

    private static SessionItem item(String thread, String status, String parent, String... open) {
        return new SessionItem(thread, "Listed task", status, TestRecords.AT + 1, parent, open.length == 0 ? null : Arrays.asList(open));
    }

    private static boolean shows(View screen, String part) {
        return texts(screen, new StringBuilder()).toString().contains(part);
    }

    private void checkStatus(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        ChatEntry assistant = message(seed, "44444444444444444444444444444444", "assistant", "Tests passed");
        ChatEntry asked = prompt(seed, "55555555555555555555555555555555", THREAD, REQUEST, "permission", "Run it?", false, "Yes");
        ChatEntry mine = seed.entry(PAIR, "Editor", "66666666666666666666666666666666", "session.send", THREAD, new JSONObject().put("text", "Sent before"), true);
        ui(() -> {
            MessagesView view = view(activity, new ArrayList<>());
            View screen = view.getRoot();
            ConversationKey key = Conversations.INSTANCE.sessionKey(PAIR, THREAD);
            seed.sessions.put(PAIR, new Sessions(Collections.singletonList(item(THREAD, "working", null)), 0, TestRecords.AT + 1));
            view.update(seed.history(assistant), true);
            check("statusListed", shows(screen, "Editor · Working · ") && view.openNotification(key) && shows(screen, "Editor · Working · ") && screen.findViewWithTag("composer") != null);
            seed.sessions.put(PAIR, new Sessions(Collections.singletonList(item(THREAD, "working", null, REQUEST)), 0, TestRecords.AT + 1));
            view.update(seed.history(assistant), true);
            check("statusWaiting", shows(screen, "Editor · Waiting for you · ") && !shows(screen, "Working"));
            seed.machineAge.put(PAIR, 180_000L);
            view.refresh(seed.history(assistant));
            boolean seen = !shows(screen, "Editor not seen");
            seed.machineAge.put(PAIR, 240_000L);
            view.refresh(seed.history(assistant));
            check("statusUnseen", seen && shows(screen, " · Editor not seen for 4 min") && screen.findViewWithTag("composer") != null);
            view.back();
            check("statusUnseenInbox", shows(screen, " · Editor not seen for 4 min"));
            seed.machineAge.clear();
            seed.sessions.put(PAIR, new Sessions(Collections.emptyList(), 0, TestRecords.AT + 1));
            view.update(seed.history(assistant, asked), true);
            check("statusEnded", shows(screen, "Editor · Ended · ") && view.openNotification(key) && screen.findViewWithTag("composer") == null
                    && screen.findViewWithTag("reply:" + assistant.getId()) == null && screen.findViewWithTag("review:" + asked.getId()) == null);
            seed.sessions.put(PAIR, new Sessions(Collections.emptyList(), 0, TestRecords.AT));
            view.update(seed.history(assistant, asked), true);
            check("statusRecordNewer", shows(screen, "Editor · Unknown · ") && screen.findViewWithTag("composer") != null && screen.findViewWithTag("review:" + asked.getId()) != null);
            seed.sessions.put(PAIR, new Sessions(Collections.emptyList(), 0, TestRecords.AT + 1));
            view.update(seed.history(assistant, asked), true);
            boolean endedAgain = shows(screen, "Editor · Ended · ") && screen.findViewWithTag("composer") == null;
            seed.sessions.put(PAIR, new Sessions(Collections.emptyList(), 1, TestRecords.AT + 1));
            view.update(seed.history(assistant, asked), true);
            assertTrue("ended before the cut list", endedAgain);
            check("statusUnknown", shows(screen, "Editor · Unknown · ") && screen.findViewWithTag("composer") != null && screen.findViewWithTag("review:" + asked.getId()) != null);
            seed.sessions.clear();
            view.update(seed.history(assistant), true);
            boolean incoming = screen.findViewWithTag("composer") != null;
            view.update(seed.history(mine), true);
            check("statusNoSection", incoming && view.openNotification(key) && screen.findViewWithTag("composer") == null && shows(screen, "Editor · Unknown · "));
            return null;
        });
    }

    private void checkSubagents(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        ChatEntry parent = message(seed, "33333333333333333333333333333333", "user", "Run the tests");
        ChatEntry child = prompt(seed, "cccccccccccccccccccccccccccccccc", CHILD, REQUEST, "question", "Which tests?", true);
        ChatEntry own = prompt(seed, "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee", THREAD, "ffffffffffffffffffffffffffffffff", "permission", "Run the build?", false, "Allow", "Deny");
        List<StoredThread> metadata = Collections.singletonList(new StoredThread(PAIR, CHILD, "Reviewer", THREAD, null));
        ChatEntry answered = seed.entry(PAIR, "Editor", "12121212121212121212121212121212", "session.answer", CHILD,
                new JSONObject().put("request", REQUEST).put("text", "Only the codec tests"), true);
        ChatEntry closed = seed.entry(PAIR, "Editor", "13131313131313131313131313131313", "session.closed", THREAD,
                new JSONObject().put("request", "ffffffffffffffffffffffffffffffff").put("text", "Timed out"), false);
        ChatEntry later = message(seed, "99999999999999999999999999999999", "assistant", "Later output");
        List<Outgoing> submitted = new ArrayList<>();
        ui(() -> {
            MessagesView view = view(activity, submitted);
            View screen = view.getRoot();
            String row = "child:" + Conversations.INSTANCE.sessionKey(PAIR, CHILD).getId();
            seed.threads = metadata;
            view.update(seed.history(parent, child), true);
            View root = screen.findViewWithTag("thread:" + parent.getId());
            check("subagentInbox", root != null && screen.findViewWithTag("thread:" + child.getId()) == null && screen.findViewWithTag(row) == null);
            View inboxBlock = screen.findViewWithTag("requests");
            check("requestsInbox", inboxBlock != null && find(inboxBlock, TextView.class, "Requests") != null && inboxBlock.findViewWithTag("request:" + child.getId()) != null
                    && find(inboxBlock, TextView.class, "Which tests?") != null && find(inboxBlock, TextView.class, "Reviewer · Editor") != null);
            root.performClick();
            View toggle = screen.findViewWithTag("subagents");
            check("subagentCollapsed", toggle != null && screen.findViewWithTag(row) == null);
            View block = screen.findViewWithTag("requests");
            check("requestsConversation", block != null && block.findViewWithTag("request:" + child.getId()) != null && screen.findViewWithTag("timeline").findViewWithTag("requests") == null);
            TextView composer = screen.findViewWithTag("composer");
            composer.setText("Parent draft");
            toggle.performClick();
            View reviewer = screen.findViewWithTag(row);
            check("subagentExpanded", reviewer != null && showsReply(screen, parent));
            check("subagentStatus", find(reviewer, TextView.class, "Unknown · 1 open") != null);
            reviewer.performClick();
            View timeline = screen.findViewWithTag("timeline");
            check("subagentTimeline", timeline != null && find(timeline, TextView.class, "Which tests?") != null && !showsReply(screen, parent));
            check("subagentNoComposer", screen.findViewWithTag("composer") == null);
            View review = timeline.findViewWithTag("review:" + child.getId());
            check("subagentReview", review != null && review.isEnabled() && review.isClickable());
            check("requestsLeaf", screen.findViewWithTag("requests") == null);
            view.back();
            TextView restored = screen.findViewWithTag("composer");
            check("subagentBack", showsReply(screen, parent) && restored != null && "Parent draft".contentEquals(restored.getText()));

            view.update(seed.history(parent, child, own), true);
            View cards = screen.findViewWithTag("requests");
            View permission = cards.findViewWithTag("request:" + own.getId()), question = cards.findViewWithTag("request:" + child.getId());
            check("requestsBoth", permission != null && question != null && find(permission, TextView.class, "Permission request") != null && find(question, TextView.class, "Question") != null);
            Button deny = permission.findViewWithTag("choice:2");
            check("requestsChoices", deny != null && "2. Deny".contentEquals(deny.getText()) && permission.findViewWithTag("answer") == null && question.findViewWithTag("choice:1") == null);
            deny.performClick();
            check("requestsChoiceAnswer", submitted.equals(Collections.singletonList(new Outgoing(PAIR, "session.answer", THREAD, null, null, "ffffffffffffffffffffffffffffffff", 2))));
            submitted.clear();
            EditText input = find(question, EditText.class, null);
            input.setText("Only the codec tests");
            view.update(seed.history(parent, child, own, later), true);
            question = screen.findViewWithTag("requests").findViewWithTag("request:" + child.getId());
            input = find(question, EditText.class, null);
            check("requestsDraftKept", "Only the codec tests".contentEquals(input.getText()));
            question.findViewWithTag("answer").performClick();
            check("requestsTextAnswer", submitted.equals(Collections.singletonList(new Outgoing(PAIR, "session.answer", CHILD, "Only the codec tests", null, REQUEST, null))));
            view.update(seed.history(parent, child, own, answered), true);
            boolean one = screen.findViewWithTag("request:" + child.getId()) == null && screen.findViewWithTag("request:" + own.getId()) != null;
            view.update(seed.history(parent, child, own, answered, closed), true);
            check("requestsClosed", one && screen.findViewWithTag("requests") == null && screen.findViewWithTag("review:" + own.getId()) == null);
            view.back();
            check("requestsInboxClosed", screen.findViewWithTag("requests") == null && screen.findViewWithTag("thread:" + closed.getId()) != null);

            seed.threads = Collections.emptyList();
            view.update(seed.history(parent, child), true);
            screen.findViewWithTag("thread:" + child.getId()).performClick();
            TextView childComposer = screen.findViewWithTag("composer");
            childComposer.setText("Child draft");
            seed.threads = metadata;
            view.update(seed.history(parent, child), true);
            TextView draft = find(screen.findViewWithTag("timeline"), TextView.class, "Child draft");
            check("subagentDraftSelectable", draft != null && draft.isTextSelectable() && screen.findViewWithTag("composer") == null);
            view.back();
            TextView parentComposer = screen.findViewWithTag("composer");
            check("subagentParentDraft", showsReply(screen, parent) && parentComposer != null && "Parent draft".contentEquals(parentComposer.getText()));
            return null;
        });
    }

    private void checkBubbleWidth(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        StringBuilder words = new StringBuilder();
        for (int i = 0; i < 60; i++) words.append("word").append(i).append(' ');
        String text = words.toString().trim();
        ChatEntry assistant = message(seed, "99999999999999999999999999999999", "assistant", text);
        ChatEntry permission = prompt(seed, "33333333333333333333333333333333", THREAD, REQUEST, "permission", text, false, "Yes");
        ChatEntry question = prompt(seed, "44444444444444444444444444444444", THREAD, "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee", "question", text, true);
        ChatEntry closed = seed.entry(PAIR, "Editor", "55555555555555555555555555555555", "session.closed", THREAD,
                new JSONObject().put("request", "ffffffffffffffffffffffffffffffff").put("text", text), false);
        ChatEntry answered = prompt(seed, "66666666666666666666666666666666", THREAD, "abababababababababababababababab", "permission", text, false, "Yes");
        ChatEntry answer = seed.entry(PAIR, "Editor", "77777777777777777777777777777777", "session.answer", THREAD,
                new JSONObject().put("request", "abababababababababababababababab").put("index", 1), true);
        ChatEntry brief = prompt(seed, "88888888888888888888888888888888", THREAD, "cdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd", "question", "Go?", true);
        View screen = ui(() -> {
            MessagesView view = view(activity, new ArrayList<>());
            activity.setContentView(view.getRoot());
            view.update(seed.history(assistant, permission, question, closed, answered, answer, brief), true);
            view.openNotification(Conversations.INSTANCE.sessionKey(PAIR, THREAD));
            return view.getRoot();
        });
        await(screen, "bubble layout", () -> screen.findViewWithTag("bubble:" + brief.getId()) != null && screen.findViewWithTag("bubble:" + brief.getId()).getWidth() > 0);
        int reference = width(screen, assistant);
        check("bubbleWidthAssistant", reference * 3 > ui(() -> screen.findViewWithTag("timeline").getWidth()) * 2);
        check("bubbleWidthPermission", width(screen, permission) == reference);
        check("bubbleWidthQuestion", width(screen, question) == reference);
        check("bubbleWidthClosed", width(screen, closed) == reference);
        check("bubbleWidthAnswered", width(screen, answered) == reference);
        check("bubbleWidthShort", width(screen, brief) * 2 < reference);
    }

    private int width(View screen, ChatEntry entry) {
        return ui(() -> screen.findViewWithTag("bubble:" + entry.getId()).getWidth());
    }

    private void checkMarkdown(Activity activity) throws Exception {
        String destination = "https://example.com/build?id=7";
        String wide = "val wide = \"" + new String(new char[200]).replace('\0', 'x') + "\"";
        String neighbor = "https://example.com/tests";
        String links = "build log, tests follow";
        TestRecords seed = new TestRecords();
        ChatEntry answer = message(seed, "33333333333333333333333333333333", "assistant", "Some **bold** text\n\n```\n" + wide + "\n```\n\n"
                + "| Name | Count |\n|---|--:|\n| a | 1 |\n\n[build log](" + destination + ")[, tests](" + neighbor + ") follow");
        ChatEntry request = prompt(seed, "44444444444444444444444444444444", THREAD, REQUEST, "permission", "rm **/__pycache__", false, "Yes");
        View screen = ui(() -> {
            MessagesView view = view(activity, new ArrayList<>());
            activity.setContentView(view.getRoot());
            view.update(seed.history(answer, request), true);
            view.openNotification(Conversations.INSTANCE.sessionKey(PAIR, THREAD));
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
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout() + 200);
        press(link, 9, 9, 0);
        sheet = window(neighbor);
        check("chatMarkdownAdjacent", sheet != null);
        opened = null;
        sheet.findAccessibilityNodeInfosByText("Open in browser").get(0).performAction(AccessibilityNodeInfo.ACTION_CLICK);
        await(screen, "second sheet closed", () -> opened != null && screen.hasWindowFocus());
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout() + 200);
        check("chatMarkdownUnselected", ui(() -> !link.hasSelection() && screen.hasWindowFocus()));
        press(link, 2, 2, ViewConfiguration.getLongPressTimeout() + 300);
        SystemClock.sleep(1000);
        check("chatMarkdownSelect", ui(() -> link.hasSelection() && screen.hasWindowFocus()));
    }

    private void checkRebuild(Activity activity) throws Exception {
        TestRecords seed = new TestRecords();
        List<ChatEntry> rows = new ArrayList<>();
        rows.add(prompt(seed, "cccccccccccccccccccccccccccccccc", THREAD, REQUEST, "question", "Which tests?", true));
        for (int i = 1; i <= 43; i++) {
            rows.add(seed.entry(PAIR, "Editor", String.format(java.util.Locale.ROOT, "%032x", i), "session.message", String.format(java.util.Locale.ROOT, "%032x", 1000 + i),
                    new JSONObject().put("role", "assistant").put("text", "Output " + i), false));
        }
        MessagesView[] made = new MessagesView[1];
        int[] shown = {40};
        Supplier<straps.message.History> history = () -> seed.history(rows.subList(0, ++shown[0]).toArray(new ChatEntry[0]));
        View screen = ui(() -> {
            made[0] = view(activity, new ArrayList<>());
            activity.setContentView(made[0].getRoot());
            made[0].update(history.get(), true);
            return made[0].getRoot();
        });
        MessagesView view = made[0];
        android.widget.ScrollView list = ui(() -> screen.findViewWithTag("list"));
        await(screen, "inbox layout", () -> screen.hasWindowFocus() && list.getChildAt(0).getHeight() > list.getHeight() * 2 && !list.isLayoutRequested());
        EditText first = ui(() -> find(screen.findViewWithTag("requests"), EditText.class, null));
        runner.runOnMainSync(() -> { first.setText("Only codec"); first.requestFocus(); first.setSelection(4); view.update(history.get(), true); });
        EditText second = ui(() -> find(screen.findViewWithTag("requests"), EditText.class, null));
        check("requestsFocusKept", second != first && ui(second::hasFocus) && "Only codec".contentEquals(ui(second::getText)));
        check("requestsCursorKept", ui(() -> second.getSelectionStart() == 4 && second.getSelectionEnd() == 4));
        runner.runOnMainSync(() -> { seed.machineAge.put(PAIR, 240_000L); view.refresh(seed.history(rows.subList(0, shown[0]).toArray(new ChatEntry[0]))); });
        EditText third = ui(() -> find(screen.findViewWithTag("requests"), EditText.class, null));
        check("requestsFocusRefresh", third != second && ui(() -> third.hasFocus() && third.getSelectionStart() == 4) && ui(() -> shows(screen, "Editor not seen for 4 min")));
        await(screen, "inbox layout after refresh", () -> !list.isLayoutRequested());
        int offset = ui(() -> { list.scrollTo(0, list.getHeight()); return list.getScrollY(); });
        runner.runOnMainSync(() -> view.update(history.get(), true));
        await(screen, "inbox layout after update", () -> !list.isLayoutRequested() && screen.findViewWithTag("thread:" + rows.get(shown[0] - 1).getId()) != null);
        runner.waitForIdleSync();
        check("requestsScrollKept", offset > 0 && ui(list::getScrollY) == offset && ui(() -> find(screen.findViewWithTag("requests"), EditText.class, null).hasFocus()));
        if (android.os.Build.VERSION.SDK_INT < 30) return;
        Supplier<Boolean> keyboard = () -> screen.getRootWindowInsets().isVisible(android.view.WindowInsets.Type.ime());
        runner.runOnMainSync(() -> list.scrollTo(0, 0));
        runner.waitForIdleSync();
        EditText typed = ui(() -> find(screen.findViewWithTag("requests"), EditText.class, null));
        press(typed, 2, 2, 0);
        await(screen, "keyboard for the answer field", keyboard);
        runner.getUiAutomation().waitForIdle(500, 10000);
        runner.runOnMainSync(() -> view.update(history.get(), true));
        runner.getUiAutomation().waitForIdle(500, 10000);
        SystemClock.sleep(1000);
        EditText kept = ui(() -> find(screen.findViewWithTag("requests"), EditText.class, null));
        check("requestsKeyboardKept", kept != typed && ui(keyboard) && ui(kept::hasFocus) && "Only codec".contentEquals(ui(kept::getText)));
        runner.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
        await(screen, "keyboard hidden", () -> !keyboard.get());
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
        return timeline != null && timeline.findViewWithTag("reply:" + entry.getId()) != null;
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
