package straps.message.android;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Collections;
import kotlin.Pair;
import org.json.JSONObject;
import straps.message.PairingProtocol;
import static junit.framework.Assert.*;

final class PairingTest {
    private final String invert;
    private final Bundle result;

    PairingTest(String invert, Bundle result) {
        this.invert = invert;
        this.result = result;
    }

    private void check(String name, boolean condition) {
        if (name.equals(invert)) assertFalse(name, condition);
        else assertTrue(name, condition);
    }

    void run() throws Exception {
        JSONObject fixture;
        try (InputStream input = PairingTest.class.getResourceAsStream("/pairing-known-answer.json")) {
            fixture = new JSONObject(new String(readAll(input), java.nio.charset.StandardCharsets.UTF_8));
        }
        JSONObject inputs = fixture.getJSONObject("inputs"), expected = fixture.getJSONObject("expected");
        String origin = fixture.getString("origin");
        byte[] secret = PairingProtocol.INSTANCE.unhex(inputs.getString("secret"));
        PairingProtocol.Derived derived = PairingProtocol.INSTANCE.derive(secret, origin);
        byte[] m1 = PairingProtocol.INSTANCE.unhex(expected.getString("m1"));
        PairingProtocol.First first = PairingProtocol.INSTANCE.readFirst(derived, m1);
        Pair<byte[], byte[]> second = PairingProtocol.INSTANCE.buildSecond(derived, m1, first, PairingProtocol.INSTANCE.unhex(inputs.getString("app_exchange")),
                PairingProtocol.INSTANCE.unhex(inputs.getString("kem_randomness")), new SecureRandom());
        check("pairingDeviceKat", PairingProtocol.INSTANCE.hex(second.getFirst()).equals(expected.getString("m2"))
                && PairingProtocol.INSTANCE.hex(second.getSecond()).equals(expected.getString("shared")));
        byte[] m2 = second.getFirst();
        PairingProtocol.Keys keys = PairingProtocol.INSTANCE.keys(derived, m1, m2, second.getSecond());
        byte[] m3 = PairingProtocol.INSTANCE.unhex(expected.getString("m3"));
        PairingProtocol.Bundle bundle = PairingProtocol.INSTANCE.bundle(PairingProtocol.INSTANCE.unpad(PairingProtocol.INSTANCE.open(keys.getEditor(), PairingProtocol.INSTANCE.aad("m3", m1, m2), m3)),
                origin, first.getCommitment());
        byte[] m4 = PairingProtocol.INSTANCE.seal(keys.getApp(), PairingProtocol.INSTANCE.unhex(inputs.getString("m4_iv")), PairingProtocol.INSTANCE.aad("m4", m1, m2, m3),
                PairingProtocol.INSTANCE.statusBytes("imported", bundle.getApp().getPair()));
        check("pairingDeviceCipher", PairingProtocol.INSTANCE.hex(m4).equals(expected.getString("m4")) && bundle.getRoutes().equals(expected.getString("routes_json")));
        byte[] nonce = bundle.getNonce();
        check("pairingDeviceNumbers", String.format(java.util.Locale.ROOT, "%06d", keys.phone(nonce, PairingProtocol.SAS_MODULUS)).equals(expected.getString("sas"))
                && String.format(java.util.Locale.ROOT, "%06d", keys.machine(nonce, PairingProtocol.SAS_MODULUS)).equals(expected.getString("asas")));
        String payload = expected.getString("qr");
        BitMatrix matrix = new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 400, 400,
                Collections.singletonMap(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M));
        check("pairingDeviceQr", payload.equals(decode(matrix, false, 0)));
        check("pairingDeviceQrInverted", payload.equals(decode(matrix, true, 0)));
        check("pairingDeviceQrStride", payload.equals(decode(matrix, false, 64)));
        result.putString("pairing", "pairing checks passed");
    }

    private static String decode(BitMatrix matrix, boolean inverted, int padding) {
        Bitmap bitmap = Bitmap.createBitmap(matrix.getWidth(), matrix.getHeight(), Bitmap.Config.ARGB_8888);
        for (int y = 0; y < matrix.getHeight(); y++)
            for (int x = 0; x < matrix.getWidth(); x++) bitmap.setPixel(x, y, matrix.get(x, y) != inverted ? Color.BLACK : Color.WHITE);
        int width = bitmap.getWidth(), height = bitmap.getHeight(), stride = width + padding;
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        byte[] luminance = new byte[stride * (height - 1) + width];
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) {
                int pixel = pixels[y * width + x];
                luminance[y * stride + x] = (byte) ((Color.red(pixel) * 299 + Color.green(pixel) * 587 + Color.blue(pixel) * 114) / 1000);
            }
        return straps.message.QrDecode.INSTANCE.luminance(luminance, stride, width, height);
    }

    private static byte[] readAll(InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int count; (count = input.read(buffer)) != -1; ) output.write(buffer, 0, count);
        return output.toByteArray();
    }
}
