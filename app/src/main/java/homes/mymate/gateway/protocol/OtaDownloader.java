// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Streaming APK downloader for OTA self-install (pure JVM + {@link HttpURLConnection}, API 22 safe).
 *
 * <p>Behavior mandated by the owner:</p>
 * <ul>
 *   <li>Streams to {@code update.apk.part} while computing SHA-256 incrementally.</li>
 *   <li>Resume: a small JSON sidecar ({@code update.apk.part.meta}: url + sha256 + bytes + total)
 *       keys a HTTP {@code Range} request. Per the 续传契约 (contracts v0.36) the sidecar is keyed
 *       by the CONTENT identity — the sha256 — NOT the URL: Core re-applies a retry with the same
 *       sha256 + version_code but a freshly issued one-time URL, so resume engages whenever the
 *       sha256 matches the command and the part length agrees with the sidecar. The URL is stored
 *       for debugging only. A stale/corrupt sidecar or an uncooperative server falls back to a
 *       clean restart.</li>
 *   <li>Hard cap 64 MiB, enforced on the announced size AND on the streamed total.</li>
 *   <li>Total size is enforced from the HTTP header when present, otherwise the SHA-256 match
 *       decides.</li>
 *   <li>Content mismatch (bad range offset, size violation, truncated body, sha mismatch)
 *       DELETES the partial file and fails. A plain transport IOException (connect/read/premature
 *       EOF) KEEPS the partial file + sidecar so a retried {@code ota_upgrade} command resumes.</li>
 * </ul>
 */
public final class OtaDownloader {

    public static final long MAX_APK_BYTES = 64L * 1024L * 1024L;
    public static final int CONNECT_TIMEOUT_MS = 10000;
    public static final int READ_TIMEOUT_MS = 30000;
    /** Sidecar meta is refreshed at least this often so an interrupted stream can resume. */
    private static final long META_REFRESH_INTERVAL_BYTES = 1024L * 1024L;
    private static final int STREAM_BUFFER_BYTES = 8192;

    public static final String REASON_DOWNLOAD_FAILED = "download_failed";
    public static final String REASON_SIZE_MISMATCH = "size_mismatch";
    public static final String REASON_SHA_MISMATCH = "sha_mismatch";

    /** Progress callback. {@code percent} is -1 when the total size is unknown. */
    public interface ProgressCallback {
        void onProgress(int percent);
    }

    /**
     * Cooperative cancellation hook (audit note N3): polled between stream reads so a
     * destroyed service stops an in-flight download promptly. Cancellation keeps the
     * {@code .part} + sidecar (resume-friendly) and surfaces as {@link #REASON_DOWNLOAD_FAILED}.
     */
    public interface CancelHook {
        boolean cancelled();
    }

    /** Download failure carrying the stable machine reason for {@code ota_progress.error}. */
    public static final class FailureException extends IOException {
        public final String reason;

        public FailureException(String reason, String detail) {
            super(reason + (detail != null ? (": " + detail) : ""));
            this.reason = reason;
        }
    }

    /** Result of a completed download. */
    public static final class DownloadResult {
        public final File apkFile;
        public final long bytes;
        public final String sha256Hex;

        DownloadResult(File apkFile, long bytes, String sha256Hex) {
            this.apkFile = apkFile;
            this.bytes = bytes;
            this.sha256Hex = sha256Hex;
        }
    }

    private OtaDownloader() {
    }

    /**
     * Downloads {@code url} into {@code dir} as {@code update.apk} (verifying against
     * {@code expectedSha256Hex}, case-insensitive). Throws {@link FailureException} with the
     * stable reason on any mismatch; transport errors keep the {@code .part} + sidecar.
     */
    public static DownloadResult download(
            String url,
            String expectedSha256Hex,
            File dir,
            ProgressCallback progress) throws IOException {
        return download(url, expectedSha256Hex, dir, progress, null);
    }

    /**
     * Same as {@link #download(String, String, File, ProgressCallback)} with a cooperative
     * cancel hook checked between stream reads (audit note N3).
     */
    public static DownloadResult download(
            String url,
            String expectedSha256Hex,
            File dir,
            ProgressCallback progress,
            CancelHook cancelHook) throws IOException {
        if (dir != null && !dir.isDirectory()) {
            dir.mkdirs();
        }
        File apkFile = new File(dir, OtaStorage.APK_NAME);
        File partFile = new File(dir, OtaStorage.PART_NAME);
        File metaFile = new File(dir, OtaStorage.META_NAME);
        String expectedSha = expectedSha256Hex == null
                ? "" : expectedSha256Hex.trim().toLowerCase(Locale.US);

        long resumeFrom = 0;
        long resumeTotal = -1;
        if (partFile.isFile() && partFile.length() > 0) {
            Map<String, Object> meta = readMeta(metaFile);
            Long metaBytes = meta == null ? null : (Long) meta.get("bytes");
            String metaSha = meta == null ? null : (String) meta.get("sha256");
            Long metaTotal = meta == null ? null : (Long) meta.get("total");
            // Resume keys on CONTENT identity (sha256), NOT the URL: Core's one-time download
            // tokens mean every retry arrives with a freshly issued URL for the same sha256
            // (N8 / 续传契约). The stored url is debug metadata only. Final integrity is still
            // gated by the full-stream SHA-256 + size rules, so a wrong-sidecar resume can never
            // install wrong bytes.
            if (metaBytes != null && metaBytes.longValue() == partFile.length()
                    && metaSha != null && metaSha.equalsIgnoreCase(expectedSha)
                    && metaBytes.longValue() <= MAX_APK_BYTES) {
                resumeFrom = metaBytes.longValue();
                resumeTotal = metaTotal != null ? metaTotal.longValue() : -1;
            } else {
                // Stale/corrupt sidecar: mandated policy is to delete and start over.
                deleteQuietly(partFile);
                deleteQuietly(metaFile);
            }
        }
        if (resumeFrom > 0 && resumeTotal > 0 && resumeFrom >= resumeTotal) {
            if (resumeFrom == resumeTotal) {
                try {
                    String partSha = sha256Hex(partFile);
                    if (partSha.equalsIgnoreCase(expectedSha)) {
                        if (!partFile.renameTo(apkFile)) {
                            throw new FailureException(REASON_DOWNLOAD_FAILED, "rename failed");
                        }
                        OtaStorage.makeWorldReadable(apkFile);
                        deleteQuietly(metaFile);
                        if (progress != null) {
                            progress.onProgress(100);
                        }
                        return new DownloadResult(apkFile, resumeFrom, partSha);
                    }
                } catch (FailureException fe) {
                    throw fe;
                } catch (IOException ignored) {
                    // Fall through to delete stale partial and restart cleanly.
                }
            }
            deleteQuietly(partFile);
            deleteQuietly(metaFile);
            resumeFrom = 0;
            resumeTotal = -1;
        }

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            if (resumeFrom > 0) {
                conn.setRequestProperty("Range", "bytes=" + resumeFrom + "-");
            }
            int code = conn.getResponseCode();
            if (resumeFrom > 0 && code == 416) {
                // Range Not Satisfiable (e.g. .part reached or exceeded remote length): delete
                // stale partial + sidecar and perform a single clean GET without Range.
                conn.disconnect();
                conn = null;
                deleteQuietly(partFile);
                deleteQuietly(metaFile);
                resumeFrom = 0;
                resumeTotal = -1;

                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                code = conn.getResponseCode();
            }
            if (code < 200 || code >= 300) {
                throw new FailureException(REASON_DOWNLOAD_FAILED, "http_" + code);
            }

            boolean resumed206 = false;
            long total = -1;
            // Whether `total` describes the FULL resource. A 206 whose Content-Range announces
            // an unknown total ("bytes N-M/*") leaves this false: its Content-Length is only the
            // PARTIAL length, so the streaming SHA-256 verdict decides completion instead
            // (audit note N4 — a header-derived total must never delete a sha-valid file).
            boolean headerTotalReliable = false;
            if (resumeFrom > 0 && code == HttpURLConnection.HTTP_PARTIAL) {
                RangeInfo range = parseContentRange(conn.getHeaderField("Content-Range"));
                boolean rangeMismatch = (range == null || range.start != resumeFrom);
                if (!rangeMismatch) {
                    resumed206 = true;
                    total = range.total;
                    if (total >= 0) {
                        headerTotalReliable = true;
                        if (resumeTotal > 0 && total != resumeTotal) {
                            rangeMismatch = true;
                        }
                    }
                }
                if (rangeMismatch) {
                    // Server answered 206 with an unexpected offset or different resource size:
                    // do NOT stream the partial 206 body into offset 0 — close and re-issue a
                    // clean full GET without Range.
                    conn.disconnect();
                    conn = null;
                    resumeFrom = 0;
                    resumeTotal = -1;
                    resumed206 = false;
                    total = -1;
                    headerTotalReliable = true;
                    deleteQuietly(partFile);
                    deleteQuietly(metaFile);

                    conn = (HttpURLConnection) new URL(url).openConnection();
                    conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                    conn.setReadTimeout(READ_TIMEOUT_MS);
                    conn.setInstanceFollowRedirects(true);
                    code = conn.getResponseCode();
                    if (code != HttpURLConnection.HTTP_OK) {
                        throw new FailureException(REASON_DOWNLOAD_FAILED, "http_" + code);
                    }
                }
            } else if (resumeFrom > 0) {
                // Server ignored Range (plain 200): restart clean.
                resumeFrom = 0;
                resumeTotal = -1;
                headerTotalReliable = true;
                deleteQuietly(partFile);
                deleteQuietly(metaFile);
            } else {
                headerTotalReliable = true;
            }
            if (headerTotalReliable && total < 0) {
                total = conn.getContentLength();
            }
            if (total > MAX_APK_BYTES) {
                throw new FailureException(REASON_SIZE_MISMATCH,
                        "total " + total + " exceeds cap " + MAX_APK_BYTES);
            }
            if (total >= 0 && total < resumeFrom) {
                throw new FailureException(REASON_SIZE_MISMATCH, "resume offset beyond total");
            }

            MessageDigest digest = newSha256();
            // Hash the retained prefix so the final digest covers the whole file.
            if (resumeFrom > 0) {
                truncateTo(partFile, resumeFrom);
                hashFile(partFile, digest);
            }

            InputStream in = null;
            FileOutputStream out = null;
            try {
                in = conn.getInputStream();
                out = new FileOutputStream(partFile, resumed206);
                byte[] buf = new byte[STREAM_BUFFER_BYTES];
                long written = 0;
                long sinceMeta = 0;
                int lastPercent = -1;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (cancelHook != null && cancelHook.cancelled()) {
                        throw new FailureException(REASON_DOWNLOAD_FAILED, "cancelled");
                    }
                    written += n;
                    if (resumeFrom + written > MAX_APK_BYTES) {
                        throw new FailureException(REASON_SIZE_MISMATCH, "stream exceeds cap");
                    }
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    sinceMeta += n;
                    if (sinceMeta >= META_REFRESH_INTERVAL_BYTES) {
                        writeMeta(metaFile, url, expectedSha, resumeFrom + written, total);
                        sinceMeta = 0;
                    }
                    if (total > 0 && progress != null) {
                        int pct = (int) ((resumeFrom + written) * 100L / total);
                        if (pct != lastPercent) {
                            lastPercent = pct;
                            progress.onProgress(Math.max(0, Math.min(100, pct)));
                        }
                    }
                }
                long finalSize = resumeFrom + written;
                if (total > 0 && finalSize != total) {
                    throw new FailureException(REASON_SIZE_MISMATCH,
                            "streamed " + finalSize + ", header said " + total);
                }
                String actualSha = toHex(digest.digest());
                if (!actualSha.equalsIgnoreCase(expectedSha)) {
                    throw new FailureException(REASON_SHA_MISMATCH,
                            "expected " + expectedSha + " got " + actualSha);
                }
                out.flush();
                out.getFD().sync();
                if (!partFile.renameTo(apkFile)) {
                    throw new FailureException(REASON_DOWNLOAD_FAILED, "rename failed");
                }
                // Field-proven DAC gate (issue #52, .21 acceptance): the staged apk was written
                // by the app uid under a restrictive umask (0600), and pm's APK parse runs as
                // system — DAC refused the read and pm failed with INSTALL_FAILED_INVALID_APK.
                // A manual chmod 644 on the identical file flipped the exact same detached pm
                // command to Success, so the staged artifact must be world-readable. Best
                // effort via java.io.File (API 22, no shell); applies to whichever root the
                // probe selected (external-cache OR /data/local/tmp fallback). The .part stays
                // restrictive; the manager re-asserts after verify before dispatch.
                OtaStorage.makeWorldReadable(apkFile);
                deleteQuietly(metaFile);
                if (progress != null) {
                    progress.onProgress(100);
                }
                return new DownloadResult(apkFile, finalSize, actualSha);
            } catch (FailureException fe) {
                if (REASON_DOWNLOAD_FAILED.equals(fe.reason)) {
                    // Transport-level interruption: keep the .part + meta for the next resume.
                    writeMeta(metaFile, url, expectedSha, partFile.length(), total);
                    if (out != null) {
                        try {
                            out.flush();
                        } catch (IOException ignored) {
                        }
                    }
                } else {
                    // Content mismatch: mandated policy is delete-and-fail.
                    deleteQuietly(partFile);
                    deleteQuietly(metaFile);
                }
                deleteQuietly(apkFile);
                throw fe;
            } catch (IOException io) {
                // Underlying stream died (or opening partFile failed while out == null):
                // keep any partial bytes + meta for the next resume and surface download_failed.
                if (partFile.isFile() && partFile.length() > 0) {
                    writeMeta(metaFile, url, expectedSha, partFile.length(), total);
                }
                if (out != null) {
                    try {
                        out.flush();
                    } catch (IOException ignored) {
                    }
                }
                throw new FailureException(REASON_DOWNLOAD_FAILED, String.valueOf(io.getMessage()));
            } finally {
                closeQuietly(out);
                closeQuietly(in);
            }
        } catch (FailureException fe) {
            throw fe;
        } catch (IOException io) {
            throw new FailureException(REASON_DOWNLOAD_FAILED, String.valueOf(io.getMessage()));
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** Recomputes the SHA-256 of a file on disk (verify stage, independent of the download). */
    public static String sha256Hex(File file) throws IOException {
        MessageDigest digest = newSha256();
        hashFile(file, digest);
        return toHex(digest.digest());
    }

    public static boolean isValidSha256Hex(String s) {
        if (s == null || s.length() != 64) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ internals

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void hashFile(File file, MessageDigest digest) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[STREAM_BUFFER_BYTES];
            int n;
            while ((n = in.read(buf)) >= 0) {
                digest.update(buf, 0, n);
            }
        } finally {
            closeQuietly(in);
        }
    }

    private static void truncateTo(File file, long length) throws IOException {
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw");
        try {
            if (raf.length() > length) {
                raf.setLength(length);
            }
        } finally {
            closeQuietly(raf);
        }
    }

    private static Map<String, Object> readMeta(File metaFile) {
        if (!metaFile.isFile()) {
            return null;
        }
        try {
            String json = new String(OtaStorage.readFileBytes(metaFile, 4096),
                    java.nio.charset.StandardCharsets.UTF_8);
            Map<String, Object> parsed = MiniJson.parseObject(json);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("url", MiniJson.getString(parsed, "url", null));
            out.put("sha256", MiniJson.getString(parsed, "sha256", null));
            Object bytes = parsed.get("bytes");
            out.put("bytes", bytes instanceof Number ? Long.valueOf(((Number) bytes).longValue()) : null);
            Object total = parsed.get("total");
            out.put("total", total instanceof Number ? Long.valueOf(((Number) total).longValue()) : null);
            return out;
        } catch (Exception bad) {
            return null;
        }
    }

    private static void writeMeta(File metaFile, String url, String sha, long bytes, long total) {
        try {
            Map<String, Object> meta = new LinkedHashMap<String, Object>();
            meta.put("url", url);
            meta.put("sha256", sha);
            meta.put("bytes", Long.valueOf(bytes));
            meta.put("total", Long.valueOf(total));
            byte[] json = MiniJson.stringify(meta).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            FileOutputStream out = new FileOutputStream(metaFile, false);
            try {
                out.write(json);
                out.flush();
                out.getFD().sync();
            } finally {
                closeQuietly(out);
            }
        } catch (IOException ignored) {
            // A failed sidecar write degrades the next attempt to a clean restart, never a
            // corrupt resume (bytes would then disagree with the part length).
        }
    }

    private static RangeInfo parseContentRange(String header) {
        if (header == null) {
            return null;
        }
        // Shape: "bytes <start>-<end>/<total>" ("*" or -1 total = unknown).
        try {
            String s = header.trim().toLowerCase(Locale.US);
            if (!s.startsWith("bytes")) {
                return null;
            }
            String rangePart = s.substring(s.indexOf(' ') + 1);
            int slash = rangePart.indexOf('/');
            if (slash < 0) {
                return null;
            }
            String[] span = rangePart.substring(0, slash).split("-");
            long start = Long.parseLong(span[0].trim());
            long end = span.length > 1 ? Long.parseLong(span[1].trim()) : start;
            String totalText = rangePart.substring(slash + 1).trim();
            long total = "*".equals(totalText) ? -1L : Long.parseLong(totalText);
            RangeInfo info = new RangeInfo();
            info.start = start;
            info.end = end;
            info.total = total;
            return info;
        } catch (Exception bad) {
            return null;
        }
    }

    private static final class RangeInfo {
        long start;
        long end;
        long total;
    }

    static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            sb.append(hex[v >>> 4]);
            sb.append(hex[v & 0x0F]);
        }
        return sb.toString();
    }

    static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            // Best effort; a lingering file surfaces in the next sweep, never blocks the flow.
            f.delete();
        }
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }
}
