// Home Mate first-install APK downloader for stock Phicomm R1 (Android 5.1.1 / API 22).
//
// WHY THIS EXISTS: large `adb push` (13-24 MB) over the R1's 2.4 GHz Wi-Fi adbd dies
// mid-flight ("error: closed" / "waiting for device"). Small pushes (a few KB) are reliable.
// The provisioning script therefore pushes ONLY this tiny DEX and has the device pull the
// APKs over plain HTTP from the provisioning Mac, via the stock `app_process` launcher:
//
//   CLASSPATH=/data/local/tmp/hm-dl.dex app_process /system/bin \
//       homes.mymate.firstinstall.Downloader <url> <out_path> <expected_sha256>
//
// Constraints honored here (owner mandate):
//   - Pure java.net/java.util/java.security/java.io only: compiles against the stock boot
//     classpath of Android 5.1 (no android.* imports, no Java 8+ APIs like streams, lambdas,
//     Map.getOrDefault, String.strip/trim-less idioms, java.nio.file, InputStream.transferTo).
//   - Streams to disk while computing SHA-256, so even a 24 MB APK never sits fully in RAM
//     (the R1 has 512 MB total and runs core+gateway already).
//   - Writes a `<out_path>.rc` result file: "OK" or "FAIL:<reason>"; deletes the partial APK
//     on any failure so a retry never installs a corrupt file.
//   - No dependency on curl/wget/nohup/setsid (none exist on the stock R1 userland).
package homes.mymate.firstinstall;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class Downloader {
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int BUFFER_SIZE = 64 * 1024;

    private Downloader() {
    }

    public static void main(String[] args) {
        String url = args.length > 0 ? args[0] : "";
        String outPath = args.length > 1 ? args[1] : "";
        String expectedSha = args.length > 2 ? args[2] : "";
        int rc;
        String reason;
        try {
            reason = download(url, outPath, expectedSha);
            rc = reason == null ? 0 : 1;
        } catch (Throwable t) {
            reason = "exception:" + t.getClass().getSimpleName() + ":" + safeMessage(t);
            rc = 1;
        }
        writeResultFile(outPath, rc == 0 ? "OK" : "FAIL:" + reason);
        System.out.println(rc == 0 ? "OK" : "FAIL:" + reason);
        System.exit(rc);
    }

    /** Returns null on success, or a short failure reason string. */
    private static String download(String url, String outPath, String expectedSha) {
        if (url.length() == 0) {
            return "bad_url:empty";
        }
        if (outPath.length() == 0) {
            return "bad_out_path:empty";
        }
        String expected = expectedSha == null ? "" : expectedSha.trim().toLowerCase();
        if (expected.length() != 64 || !isHex(expected)) {
            return "bad_sha256_arg:" + expectedSha;
        }

        File outFile = new File(outPath);
        File parent = outFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            return "mkdir_failed:" + parent;
        }

        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            return "sha256_unavailable";
        }

        HttpURLConnection conn = null;
        OutputStream fileOut = null;
        long written = 0;
        boolean verified = false;
        // Stream into <out>.part first: pm install only ever sees a fully-verified APK.
        File partFile = new File(outPath + ".part");
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                return "http_" + status;
            }
            long contentLength = conn.getContentLength();

            InputStream in = new BufferedInputStream(conn.getInputStream(), BUFFER_SIZE);
            fileOut = new FileOutputStream(partFile, false);
            byte[] buf = new byte[BUFFER_SIZE];
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                fileOut.write(buf, 0, n);
                digest.update(buf, 0, n);
                written += n;
            }
            fileOut.flush();

            if (written == 0) {
                // A zero-byte file passes the stream loop but can never be a valid APK.
                return "empty_body";
            }
            if (contentLength > 0 && written != contentLength) {
                return "size_mismatch:expected=" + contentLength + ":actual=" + written;
            }
            String actual = toHex(digest.digest());
            if (!actual.equals(expected)) {
                return "sha256_mismatch:expected=" + expected + ":actual=" + actual;
            }
            verified = true;
            if (!partFile.renameTo(outFile)) {
                verified = false;
                return "rename_failed:" + outFile;
            }
            return null;
        } catch (IOException e) {
            return "io:" + safeMessage(e);
        } finally {
            if (fileOut != null) {
                try {
                    fileOut.close();
                } catch (IOException ignored) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
            // Never leave a partial (or sha-mismatched) APK where pm install could find it.
            if (!verified && partFile.exists()) {
                partFile.delete();
            }
        }
    }

    /** Writes "<out_path>.rc" with "OK" or "FAIL:<reason>"; best-effort, mirrors pm install rc files. */
    private static void writeResultFile(String outPath, String result) {
        OutputStream rcOut = null;
        try {
            rcOut = new FileOutputStream(outPath + ".rc", false);
            rcOut.write(result.getBytes("UTF-8"));
            rcOut.flush();
        } catch (IOException ignored) {
            // Nothing better to do: the launcher polls this file, so a missing rc reads as still-running.
        } finally {
            if (rcOut != null) {
                try {
                    rcOut.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String toHex(byte[] bytes) {
        char[] hexDigits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hexDigits[v >>> 4];
            out[i * 2 + 1] = hexDigits[v & 0x0f];
        }
        return new String(out);
    }

    private static String safeMessage(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.length() == 0) {
            return t.getClass().getSimpleName();
        }
        // Keep rc files single-line and free of characters mksh would mangle on read-back.
        return m.replaceAll("[\\r\\n;]+", " ");
    }
}
