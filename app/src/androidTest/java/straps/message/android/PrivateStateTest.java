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
            if (counterfactual != null && !Arrays.asList("selection", "ime", "input", "composer", "send", "restored", "legacy", "titles", "button", "routing", "replyVersion").contains(counterfactual))
                throw new IllegalArgumentException("Unknown counterfactual: " + counterfactual);
            testWrappingAndReload();
            result.putString("result", "private state checks passed");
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
