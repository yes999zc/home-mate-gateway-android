// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;

/**
 * OTA storage discipline (owner-mandated).
 *
 * <p>Downloads go to the app external cache dir ({@code getExternalCacheDir()/ota/}); if a
 * writability probe fails there, the fallback root is {@code /data/local/tmp/hm-ota/} (probed by
 * creating + deleting a file; the {@code pm} step runs as the shell user so it can read either
 * location).</p>
 *
 * <p>{@link #sweep} deletes ALL {@code *.apk}, {@code *.part}, {@code *.part.meta} sidecars and
 * any {@code *.out}/{@code *.rc} pm-result leftovers (including provisioning-tool residue such as
 * {@code hm-core.apk.rc}) plus in-flight markers in BOTH roots. It runs on
 * service start AND after a completed/failed install: no zombie packages, ever (this also cleans
 * packages staged by the provisioning tool).</p>
 */
public final class OtaStorage {

    public static final String OTA_DIR_NAME = "ota";
    /**
     * TOP-priority stage root (issue #52 BLOCKER A): pm's APK parse runs as a different uid via
     * the shell boundary and can traverse {@code /data/local/tmp} natively, while the app's
     * internal cache is 0700 app-private (any file-level chmod there is unreachable) and the
     * external cache dir does not exist on stock R1 units. Usable only when the directory
     * exists or can be created by this app (e.g. pre-created 0777 by the provisioning tool).
     */
    public static final String STAGE_ROOT_PATH = "/data/local/tmp/hm-ota";
    public static final String APK_NAME = "update.apk";
    public static final String PART_NAME = "update.apk.part";
    public static final String META_NAME = "update.apk.part.meta";
    public static final String MARKER_NAME = "ota.inflight";
    public static final String PM_OUT_NAME = "pm.out";
    public static final String PM_RC_NAME = "pm.rc";

    private OtaStorage() {
    }

    /**
     * Resolves the download/install stage root. Probe order (issue #52 BLOCKER A, field-proven):
     * <ol>
     *   <li>{@code /data/local/tmp/hm-ota} — the shell-reachable candidate WINS over every
     *       app-private location whenever it is usable (exists or creatable by this app, then a
     *       create+delete write probe): pm's reader traverses {@code /data/local/tmp} natively,
     *       so the staged file is actually reachable after {@code setReadable(true,false)}.</li>
     *   <li>the app external cache {@code ota/} dir (writability probe).</li>
     * </ol>
     * Best effort: returns the external-cache root even when no probe passes (downloads then
     * fail loudly with {@code download_failed} instead of silently choosing an unknown path).
     */
    public static File resolveDownloadRoot(File externalCacheDir) {
        return resolveDownloadRoot(externalCacheDir, null);
    }

    /**
     * Resolves the download root with an app-private internal cache fallback for stock R1 units
     * that lack external storage and cannot write {@code /data/local/tmp} directly as app uid.
     * When the resolved root is app-private, {@link OtaUpgradeManager} transfers the verified APK
     * into {@link #STAGE_ROOT_PATH} via {@link LoopbackAdbShell#syncPush} before invoking {@code pm}.
     */
    public static File resolveDownloadRoot(File externalCacheDir, File internalCacheDir) {
        return resolveDownloadRootInOrder(
                new File(STAGE_ROOT_PATH), externalCacheDir, internalCacheDir);
    }

    /**
     * Pure probe-order resolution over an injected candidate table (JVM fixture seam for the
     * fake-root table test): usable shell-reachable stage root beats external cache, which beats
     * internal cache; an unusable candidate falls through fail-soft.
     */
    static File resolveDownloadRootInOrder(File shellStageCandidate, File externalCacheDir) {
        return resolveDownloadRootInOrder(shellStageCandidate, externalCacheDir, null);
    }

    static File resolveDownloadRootInOrder(
            File shellStageCandidate, File externalCacheDir, File internalCacheDir) {
        File externalOta = externalCacheDir != null
                ? new File(externalCacheDir, OTA_DIR_NAME)
                : null;
        File internalOta = internalCacheDir != null
                ? new File(internalCacheDir, OTA_DIR_NAME)
                : null;
        if (shellStageCandidate != null && isWritableDir(shellStageCandidate)) {
            return shellStageCandidate;
        }
        if (externalOta != null && isWritableDir(externalOta)) {
            return externalOta;
        }
        if (internalOta != null && isWritableDir(internalOta)) {
            return internalOta;
        }
        if (externalOta != null) {
            return externalOta;
        }
        return internalOta != null ? internalOta : shellStageCandidate;
    }

    /**
     * Writability probe per the owner contract: create + delete a file inside the directory.
     * Also returns true when the directory already exists and the probe file round-trips.
     */
    public static boolean isWritableDir(File dir) {
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) {
                if (!dir.isDirectory()) {
                    return false;
                }
            }
            File probe = new File(dir, ".write-probe-" + System.nanoTime());
            try {
                if (!probe.createNewFile()) {
                    return false;
                }
                java.io.FileOutputStream out = new java.io.FileOutputStream(probe);
                try {
                    out.write(1);
                } finally {
                    out.close();
                }
                return probe.delete();
            } catch (IOException denied) {
                probe.delete();
                return false;
            }
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Whether {@code /data/local/tmp/hm-ota} is usable as the pm result dir: it either already
     * exists (e.g. created by the provisioning tool; the app itself never needs to write there —
     * pm.out/pm.rc are created by the shell-side pm and read back over the adb {@code cat}) or
     * the app can create it.
     */
    public static boolean isResultDirUsable(File dir) {
        if (dir.isDirectory()) {
            return true;
        }
        return isWritableDir(dir);
    }

    /**
     * Best-effort world-read on a staged artifact (java.io.File, API 22 — NO shell needed).
     *
     * <p>Field-proven DAC requirement (issue #52, .21 acceptance run): the gateway app writes
     * the staged apk under its own uid with a restrictive umask (0600), while pm's APK parse
     * runs as the system uid — DAC refused the read and the detached pm install failed with
     * {@code INSTALL_FAILED_INVALID_APK}. A manual {@code chmod 644} on the identical file
     * flipped the exact same detached pm command to {@code Success}, so the staged artifact
     * must be world-readable before dispatch. Returns false when the platform refuses the
     * mode change; the caller logs and the install poll still surfaces any real pm failure
     * honestly.</p>
     */
    public static boolean makeWorldReadable(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        try {
            return file.setReadable(true, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Best-effort traverse permission (o+rx) on an OTA directory so the system-uid pm can
     * reach a staged file inside it. Cheap defense for app-created roots under restrictive
     * umasks; always safe to call.
     */
    public static boolean makeDirTraversable(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return false;
        }
        try {
            boolean read = dir.setReadable(true, false);
            boolean exec = dir.setExecutable(true, false);
            return read && exec;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Deletes every OTA artifact in the given roots (non-recursive): {@code *.apk},
     * {@code *.part}, {@code *.part.meta}, {@code pm.out}, {@code pm.rc}, {@code ota.inflight}.
     * Unrelated files are preserved. Returns the number of files deleted.
     */
    public static int sweep(File... roots) {
        int deleted = 0;
        if (roots == null) {
            return 0;
        }
        for (File root : roots) {
            if (root == null) {
                continue;
            }
            File[] entries = root.listFiles();
            if (entries == null) {
                continue;
            }
            for (File f : entries) {
                if (f.isFile() && isSweepTarget(f.getName()) && f.delete()) {
                    deleted++;
                }
            }
        }
        return deleted;
    }

    public static boolean isSweepTarget(String name) {
        if (name == null) {
            return false;
        }
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".apk")
                || n.endsWith(".part")
                || n.endsWith(".part.meta")
                // Any pm-result-style .rc residue (e.g. the provisioning tool's hm-core.apk.rc)
                // must not survive a sweep — audit note N2.
                || n.endsWith(".rc")
                || n.endsWith(".out")
                || PM_OUT_NAME.equals(n)
                || PM_RC_NAME.equals(n)
                || MARKER_NAME.equals(n);
    }

    public static File markerFile(File root) {
        return new File(root, MARKER_NAME);
    }

    /** Writes the in-flight marker atomically enough for its purpose (write + fsync + rename). */
    public static void writeMarker(File root, Map<String, Object> data) throws IOException {
        File marker = markerFile(root);
        File tmp = new File(root, MARKER_NAME + ".tmp");
        byte[] json = MiniJson.stringify(data).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.FileOutputStream out = new java.io.FileOutputStream(tmp, false);
        try {
            out.write(json);
            out.flush();
            out.getFD().sync();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(marker)) {
            tmp.delete();
            throw new IOException("marker_rename_failed");
        }
    }

    public static Map<String, Object> readMarker(File root) {
        File marker = markerFile(root);
        if (!marker.isFile()) {
            return null;
        }
        try {
            String json = new String(readFileBytes(marker, 4096),
                    java.nio.charset.StandardCharsets.UTF_8);
            return MiniJson.parseObject(json);
        } catch (Exception bad) {
            return null;
        }
    }

    public static void deleteMarker(File root) {
        File marker = markerFile(root);
        if (marker.exists()) {
            marker.delete();
        }
        File tmp = new File(root, MARKER_NAME + ".tmp");
        if (tmp.exists()) {
            tmp.delete();
        }
    }

    /** Reads at most {@code maxBytes} from a file (small JSON/state files only). */
    public static byte[] readFileBytes(File file, int maxBytes) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[maxBytes];
            int read = 0;
            while (read < maxBytes) {
                int n = in.read(buf, read, maxBytes - read);
                if (n < 0) {
                    break;
                }
                read += n;
            }
            byte[] out = new byte[read];
            System.arraycopy(buf, 0, out, 0, read);
            return out;
        } finally {
            in.close();
        }
    }
}
