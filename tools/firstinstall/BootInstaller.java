// Home Mate R1 HTTP-driven Bootstrap Installer Agent (Android 5.1.1 / API 22).
//
// WHY THIS EXISTS:
//   Stock Phicomm R1 (V30.1.1.3448) has a single-threaded Wi-Fi adbd that stalls for 1-3 minutes
//   under large `adb push`/`adb pull` transfers or repeated `adb shell` polling. Instead of
//   driving dozens of ADB commands, `provision_r1.py` uses ADB for ~1 second to push this tiny
//   DEX and launch `BootInstaller` detached. As soon as `BootInstaller` posts `phase=hello` to
//   the host's local HTTP server, the host immediately runs `adb disconnect` and the entire
//   installation (resumable HTTP APK pull, SHA-256 verification, chmod 644, sequential
//   `pm install`, optional signature-mismatch self-heal, privileged provision intent, Core
//   startup, process verification, and cleanup) runs 100% over plain LAN HTTP with ZERO ADB.
//
// Constraints honored:
//   - Pure java.io / java.net / java.security / java.util only (zero android.* imports).
//   - Strictly Android 5.1 (API 22) safe: no java.nio.file, no StandardCharsets, no lambdas,
//     no streams, no Map.getOrDefault, no InputStream.transferTo, no String.isBlank/strip.
//   - Streams APKs to disk with HTTP Range resume while computing SHA-256 on the final file.
package homes.mymate.firstinstall;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class BootInstaller {
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MAX_DOWNLOAD_RETRIES = 6;
    private static final long PROGRESS_INTERVAL_MS = 1500L;
    private static final long DF_HEADROOM_BYTES = 256L * 1024L * 1024L;

    private static final String OTA_DIR = "/data/local/tmp/hm-ota";
    private static final String DEX_PATH = "/data/local/tmp/hm-dl.dex";
    private static final String PKG_CORE = "homes.mymate.core";
    private static final String PKG_GATEWAY = "homes.mymate.gateway";
    private static final String GLOBAL_NONCE_KEY = "hm_provision_nonce";
    private static final String GLOBAL_DEVICE_ID_KEY = "hm_provision_device_id";
    private static final String ACTION_LOCAL_PROVISION = "homes.mymate.gateway.ACTION_LOCAL_PROVISION";
    private static final String[] CONFLICTING_PACKAGES = new String[] {
        "com.phicomm.speaker.device",
        "com.unisound.vui"
    };

    private final String baseUrl;
    private final String eventUrl;
    private final String manifestUrl;
    private final boolean dryRunExec;

    private BootInstaller(String baseUrl, String manifestUrl, String eventUrl, boolean dryRunExec) {
        this.baseUrl = baseUrl;
        this.manifestUrl = manifestUrl;
        this.eventUrl = eventUrl;
        this.dryRunExec = dryRunExec;
    }

    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("Usage: BootInstaller <base_url> <manifest_url> <event_url> [--dry-run]");
            System.exit(2);
            return;
        }
        String baseUrl = args[0];
        String manifestUrl = args[1];
        String eventUrl = args[2];
        boolean dryRun = args.length >= 4 && "--dry-run".equals(args[3]);
        BootInstaller agent = new BootInstaller(baseUrl, manifestUrl, eventUrl, dryRun);
        int rc = agent.run();
        System.exit(rc);
    }

    private int run() {
        boolean keepOnFailure = false;
        boolean ok = false;
        String workDir = OTA_DIR;
        try {
            // 1. Phone home immediately so host knows we are alive and can `adb disconnect`.
            Map<String, String> hello = new LinkedHashMap<String, String>();
            hello.put("phase", "hello");
            hello.put("pid", readSelfPid());
            postEvent(hello);

            // 2. Fetch job manifest from host HTTP server.
            Map<String, String> manifest = fetchManifest();
            keepOnFailure = "1".equals(getOrEmpty(manifest, "keep_on_failure"));
            String customWorkDir = getOrEmpty(manifest, "work_dir");
            if (customWorkDir.length() > 0) {
                workDir = customWorkDir;
            }
            boolean doPrep = "1".equals(getOrEmpty(manifest, "prep"));
            boolean skipInstall = "1".equals(getOrEmpty(manifest, "skip_install"));
            boolean uninstallOnSigMismatch = "1".equals(getOrEmpty(manifest, "uninstall_on_sig_mismatch"));
            int pkgCount = parseIntSafe(getOrEmpty(manifest, "pkg_count"), 0);

            File dir = new File(workDir);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("mkdir_failed:" + workDir);
            }

            // 3. System prep (Wi-Fi never sleep, NTP, non-market apps, hide conflicting stock ASR).
            if (doPrep && !dryRunExec) {
                postPhase("prep", "Configuring Wi-Fi, NTP, and hiding conflicting stock ASR packages");
                runShellSilent(new String[] {"settings", "put", "global", "wifi_sleep_policy", "2"});
                runShellSilent(new String[] {"settings", "put", "global", "ntp_server", "ntp.aliyun.com"});
                runShellSilent(new String[] {"settings", "put", "secure", "install_non_market_apps", "1"});
                for (int i = 0; i < CONFLICTING_PACKAGES.length; i++) {
                    runPm(new String[] {"hide", CONFLICTING_PACKAGES[i]});
                }
            }

            // 4. Resolve & persist stable device_id (survives uninstall/reinstall).
            String deviceId = getOrEmpty(manifest, "device_id");
            if (!dryRunExec) {
                if (deviceId.length() == 0) {
                    String stored = normalizeSetting(runExec(new String[] {"settings", "get", "global", GLOBAL_DEVICE_ID_KEY}).output);
                    if (isValidDeviceId(stored)) {
                        deviceId = stored;
                    } else {
                        String mac = readFileText("/sys/class/net/wlan0/address");
                        String derived = deriveDeviceIdFromMac(mac);
                        if (derived.length() > 0) {
                            deviceId = derived;
                        }
                    }
                }
                if (deviceId.length() > 0 && isValidDeviceId(deviceId)) {
                    runShellSilent(new String[] {"settings", "put", "global", GLOBAL_DEVICE_ID_KEY, deviceId});
                }
            }

            // 5. Force-stop existing packages for RAM headroom & check /data free space.
            if (!skipInstall && pkgCount > 0) {
                if (!dryRunExec) {
                    postPhase("force_stop", "Stopping existing Home Mate processes for RAM headroom");
                    runShellSilent(new String[] {"am", "force-stop", PKG_GATEWAY});
                    runShellSilent(new String[] {"am", "force-stop", PKG_CORE});
                }
                long maxApkBytes = 0L;
                for (int i = 0; i < pkgCount; i++) {
                    long sz = parseLongSafe(getOrEmpty(manifest, "pkg." + i + ".size"), 0L);
                    if (sz > maxApkBytes) {
                        maxApkBytes = sz;
                    }
                }
                File spaceTarget = dryRunExec ? dir : new File("/data");
                long freeBytes = spaceTarget.getUsableSpace();
                long neededBytes = 2L * maxApkBytes + DF_HEADROOM_BYTES;
                if (!dryRunExec && freeBytes > 0L && freeBytes < neededBytes) {
                    throw new IOException("low_space:free=" + freeBytes + ":needed=" + neededBytes);
                }
                Map<String, String> spaceEv = new LinkedHashMap<String, String>();
                spaceEv.put("phase", "space_ok");
                spaceEv.put("free_bytes", String.valueOf(freeBytes));
                spaceEv.put("needed_bytes", String.valueOf(neededBytes));
                postEvent(spaceEv);

                // 6. Sequential per-package: resumable HTTP download -> SHA-256 -> chmod 644 -> pm install.
                for (int i = 0; i < pkgCount; i++) {
                    String prefix = "pkg." + i + ".";
                    String key = getOrEmpty(manifest, prefix + "key");
                    String pkgName = getOrEmpty(manifest, prefix + "package");
                    String relUrl = getOrEmpty(manifest, prefix + "url");
                    String expectedSha = getOrEmpty(manifest, prefix + "sha256").toLowerCase();
                    long expectedSize = parseLongSafe(getOrEmpty(manifest, prefix + "size"), -1L);
                    String fullUrl = relUrl.startsWith("http://") || relUrl.startsWith("https://")
                        ? relUrl
                        : joinUrl(baseUrl, relUrl);
                    File apkFile = new File(dir, "hm-" + key + ".apk");

                    downloadResumable(key, fullUrl, apkFile, expectedSha, expectedSize);
                    if (!dryRunExec) {
                        // PMS runs as system uid; 0644 prevents DAC INSTALL_FAILED_INVALID_APK.
                        apkFile.setReadable(true, false);
                        runShellSilent(new String[] {"chmod", "644", apkFile.getAbsolutePath()});
                        installPackage(key, pkgName, apkFile.getAbsolutePath(), uninstallOnSigMismatch);
                        apkFile.delete();
                    }
                }
            }

            // 7. Inject configuration via privileged nonce intent.
            String coreHost = getOrEmpty(manifest, "core_host");
            String coreVersion = "";
            String gatewayVersion = "";
            boolean gatewayRunning = false;
            boolean coreRunning = false;
            String vadEnabled = "";
            String vadMode = "";

            if (!dryRunExec && coreHost.length() > 0) {
                postPhase("provision", "Applying configuration to Home Mate Gateway");
                sendProvisionIntent(manifest, deviceId);

                boolean coreInstalled = isPackageInstalled(PKG_CORE);
                if (coreInstalled) {
                    postPhase("start_core", "Starting standalone Home Mate Core");
                    runShellSilent(new String[] {"am", "start", "-n", PKG_CORE + "/.CoreMainActivity"});
                }

                // Poll ps for gateway and (if installed) libhmcore.so up to 25 seconds (monotonic).
                postPhase("verify", "Verifying installed versions and running processes");
                long deadlineNs = System.nanoTime() + 25_000_000_000L;
                boolean refiredCore = false;
                while ((System.nanoTime() - deadlineNs) < 0L) {
                    String psOut = runExec(new String[] {"ps"}).output;
                    if (!gatewayRunning) {
                        gatewayRunning = containsProcessLine(psOut, PKG_GATEWAY, null);
                    }
                    if (coreInstalled && !coreRunning) {
                        coreRunning = containsProcessLine(psOut, "libhmcore.so", PKG_CORE);
                    }
                    if (gatewayRunning && (!coreInstalled || coreRunning)) {
                        break;
                    }
                    if (coreInstalled && !coreRunning && !refiredCore
                            && (deadlineNs - System.nanoTime()) < 12_000_000_000L) {
                        runShellSilent(new String[] {"am", "start", "-n", PKG_CORE + "/.CoreMainActivity"});
                        refiredCore = true;
                    }
                    sleepQuiet(2000L);
                }

                coreVersion = readPackageVersion(PKG_CORE);
                gatewayVersion = readPackageVersion(PKG_GATEWAY);

                if (getOrEmpty(manifest, "gateway_vad").length() > 0
                        || getOrEmpty(manifest, "gateway_vad_mode").length() > 0) {
                    String logOut = runExec(new String[] {"logcat", "-d", "-s", "HomeMateProvision:I"}).output;
                    vadEnabled = extractLastToken(logOut, "vad_enabled=");
                    vadMode = extractLastToken(logOut, "vad_mode=");
                }

                if (!gatewayRunning) {
                    throw new IOException("gateway_not_running_after_provision");
                }
                if (coreInstalled && !coreRunning) {
                    throw new IOException("core_libhmcore_not_running_after_am_start");
                }
            }

            ok = true;
            Map<String, String> done = new LinkedHashMap<String, String>();
            done.put("phase", "done");
            done.put("device_id", deviceId);
            done.put("core_version", coreVersion);
            done.put("gateway_version", gatewayVersion);
            done.put("gateway_running", gatewayRunning ? "1" : "0");
            done.put("core_running", coreRunning ? "1" : "0");
            done.put("vad_enabled", vadEnabled);
            done.put("vad_mode", vadMode);
            postEvent(done);
            return 0;
        } catch (Throwable t) {
            Map<String, String> err = new LinkedHashMap<String, String>();
            err.put("phase", "error");
            err.put("error", t.getClass().getSimpleName() + ":" + safeSingleLine(t.getMessage()));
            postEvent(err);
            return 1;
        } finally {
            if (ok || !keepOnFailure) {
                if (!dryRunExec) {
                    deleteRecursive(new File(workDir));
                    new File(DEX_PATH).delete();
                }
            }
        }
    }

    private void downloadResumable(String key, String url, File outFile, String expectedSha, long expectedSize)
            throws IOException {
        File partFile = new File(outFile.getAbsolutePath() + ".part");
        if (partFile.exists()) {
            partFile.delete();
        }
        if (outFile.exists()) {
            outFile.delete();
        }

        long downloaded = 0L;
        long lastReportNs = System.nanoTime() - (PROGRESS_INTERVAL_MS * 1_000_000L);
        IOException lastError = null;

        for (int attempt = 1; attempt <= MAX_DOWNLOAD_RETRIES; attempt++) {
            HttpURLConnection conn = null;
            OutputStream fileOut = null;
            try {
                downloaded = partFile.exists() ? partFile.length() : 0L;
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestMethod("GET");
                if (downloaded > 0L) {
                    conn.setRequestProperty("Range", "bytes=" + downloaded + "-");
                }
                int status = conn.getResponseCode();
                boolean append;
                if (status == 206 && downloaded > 0L) {
                    append = true;
                } else if (status >= 200 && status < 300) {
                    append = false;
                    downloaded = 0L;
                } else {
                    throw new IOException("http_" + status);
                }

                long contentLength = conn.getContentLength();
                long totalBytes = expectedSize > 0L ? expectedSize : (append ? downloaded + contentLength : contentLength);

                InputStream in = new BufferedInputStream(conn.getInputStream(), BUFFER_SIZE);
                fileOut = new FileOutputStream(partFile, append);
                byte[] buf = new byte[BUFFER_SIZE];
                while (true) {
                    int n = in.read(buf);
                    if (n < 0) {
                        break;
                    }
                    fileOut.write(buf, 0, n);
                    downloaded += n;
                    long nowNs = System.nanoTime();
                    if ((nowNs - lastReportNs) >= PROGRESS_INTERVAL_MS * 1_000_000L) {
                        lastReportNs = nowNs;
                        postDownloadProgress(key, downloaded, totalBytes, attempt);
                    }
                }
                fileOut.flush();
                fileOut.close();
                fileOut = null;

                if (downloaded == 0L) {
                    throw new IOException("empty_body");
                }
                if (expectedSize > 0L && downloaded < expectedSize) {
                    throw new IOException("short_read:got=" + downloaded + ":expected=" + expectedSize);
                }
                postDownloadProgress(key, downloaded, totalBytes, attempt);
                lastError = null;
                break;
            } catch (IOException e) {
                lastError = e;
                if (fileOut != null) {
                    try {
                        fileOut.close();
                    } catch (IOException ignored) {
                    }
                }
                if (attempt < MAX_DOWNLOAD_RETRIES) {
                    sleepQuiet(1000L * attempt);
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        if (lastError != null) {
            partFile.delete();
            throw new IOException("download_failed:" + key + ":" + safeSingleLine(lastError.getMessage()));
        }

        postPhase("verifying", "Verifying SHA-256 for " + key);
        String actualSha = computeSha256(partFile);
        if (expectedSha.length() == 64 && !actualSha.equals(expectedSha)) {
            partFile.delete();
            throw new IOException("sha256_mismatch:" + key + ":expected=" + expectedSha + ":actual=" + actualSha);
        }
        if (!partFile.renameTo(outFile)) {
            partFile.delete();
            throw new IOException("rename_failed:" + outFile.getAbsolutePath());
        }
    }

    private void installPackage(String key, String pkgName, String apkPath, boolean uninstallOnSigMismatch)
            throws IOException {
        Map<String, String> ev = new LinkedHashMap<String, String>();
        ev.put("phase", "installing");
        ev.put("pkg", key);
        ev.put("package", pkgName);
        postEvent(ev);

        ExecResult res = runPm(new String[] {"install", "-r", apkPath});
        if (res.exitCode == 0 && res.output.indexOf("Success") >= 0) {
            Map<String, String> okEv = new LinkedHashMap<String, String>();
            okEv.put("phase", "installed");
            okEv.put("pkg", key);
            okEv.put("package", pkgName);
            postEvent(okEv);
            return;
        }
        if (res.output.indexOf("INSTALL_FAILED_UPDATE_INCOMPATIBLE") >= 0) {
            if (!uninstallOnSigMismatch) {
                throw new IOException("INSTALL_FAILED_UPDATE_INCOMPATIBLE:" + pkgName);
            }
            Map<String, String> mmEv = new LinkedHashMap<String, String>();
            mmEv.put("phase", "sig_mismatch_recover");
            mmEv.put("pkg", key);
            mmEv.put("package", pkgName);
            postEvent(mmEv);

            runPm(new String[] {"uninstall", pkgName});
            ExecResult retry = runPm(new String[] {"install", "-r", apkPath});
            if (retry.exitCode == 0 && retry.output.indexOf("Success") >= 0) {
                Map<String, String> okEv = new LinkedHashMap<String, String>();
                okEv.put("phase", "installed");
                okEv.put("pkg", key);
                okEv.put("package", pkgName);
                okEv.put("recovered_sig_mismatch", "1");
                postEvent(okEv);
                return;
            }
            throw new IOException("pm_install_failed_after_uninstall:" + pkgName + ":rc=" + retry.exitCode
                + ":" + safeSingleLine(retry.output));
        }
        throw new IOException("pm_install_failed:" + pkgName + ":rc=" + res.exitCode
            + ":" + safeSingleLine(res.output));
    }

    private void sendProvisionIntent(Map<String, String> manifest, String deviceId) throws IOException {
        String nonce = randomHex(16);
        runShellSilent(new String[] {"settings", "put", "global", GLOBAL_NONCE_KEY, nonce});
        try {
            List<String> cmd = new ArrayList<String>();
            cmd.add("am");
            cmd.add("start");
            cmd.add("-n");
            cmd.add(PKG_GATEWAY + "/.MainActivity");
            cmd.add("-a");
            cmd.add(ACTION_LOCAL_PROVISION);
            cmd.add("--activity-single-top");
            cmd.add("--es");
            cmd.add("provision_nonce");
            cmd.add(nonce);
            cmd.add("--es");
            cmd.add("core_host");
            cmd.add(getOrEmpty(manifest, "core_host"));
            cmd.add("--ei");
            cmd.add("gateway_port");
            cmd.add(getOrDefault(manifest, "gateway_port", "8932"));
            cmd.add("--ei");
            cmd.add("web_port");
            cmd.add(getOrDefault(manifest, "web_port", "8930"));
            cmd.add("--es");
            cmd.add("room");
            cmd.add(getOrDefault(manifest, "room", "客厅"));
            cmd.add("--es");
            cmd.add("lang");
            cmd.add(getOrDefault(manifest, "lang", "zh"));
            cmd.add("--es");
            cmd.add("profile");
            cmd.add("headless_speaker");

            addOptionalStringExtra(cmd, "bearer_token", getOrEmpty(manifest, "bearer_token"));
            addOptionalStringExtra(cmd, "device_id", deviceId);
            addOptionalBoolExtra(cmd, "gateway_vad", getOrEmpty(manifest, "gateway_vad"));
            addOptionalStringExtra(cmd, "gateway_vad_mode", getOrEmpty(manifest, "gateway_vad_mode"));
            addOptionalBoolExtra(cmd, "r1_ambient_light", getOrEmpty(manifest, "r1_ambient_light"));
            addOptionalBoolExtra(cmd, "r1_audio_reactive", getOrEmpty(manifest, "r1_audio_reactive"));
            addOptionalBoolExtra(cmd, "r1_stock_sound_effect", getOrEmpty(manifest, "r1_stock_sound_effect"));
            addOptionalBoolExtra(cmd, "r1_external_standby", getOrEmpty(manifest, "r1_external_standby"));
            addOptionalStringExtra(cmd, "r1_eq_preset", getOrEmpty(manifest, "r1_eq_preset"));

            runExec(cmd.toArray(new String[cmd.size()]));
            sleepQuiet(2500L);
        } finally {
            runShellSilent(new String[] {"settings", "put", "global", GLOBAL_NONCE_KEY, ""});
        }
    }

    private static void addOptionalStringExtra(List<String> cmd, String key, String value) {
        if (value != null && value.length() > 0) {
            cmd.add("--es");
            cmd.add(key);
            cmd.add(value);
        }
    }

    private static void addOptionalBoolExtra(List<String> cmd, String key, String value) {
        if ("true".equals(value) || "false".equals(value)) {
            cmd.add("--ez");
            cmd.add(key);
            cmd.add(value);
        }
    }

    private Map<String, String> fetchManifest() throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(manifestUrl).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("manifest_http_" + status);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
            Map<String, String> out = new LinkedHashMap<String, String>();
            String line;
            while ((line = reader.readLine()) != null) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    out.put(line.substring(0, eq).trim(), line.substring(eq + 1));
                }
            }
            return out;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private void postDownloadProgress(String key, long done, long total, int attempt) {
        Map<String, String> ev = new LinkedHashMap<String, String>();
        ev.put("phase", "downloading");
        ev.put("pkg", key);
        ev.put("done", String.valueOf(done));
        ev.put("total", String.valueOf(total));
        ev.put("attempt", String.valueOf(attempt));
        postEvent(ev);
    }

    private void postPhase(String phase, String detail) {
        Map<String, String> ev = new LinkedHashMap<String, String>();
        ev.put("phase", phase);
        ev.put("detail", detail);
        postEvent(ev);
    }

    private void postEvent(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            sb.append(entry.getKey()).append('=').append(safeSingleLine(entry.getValue())).append('\n');
        }
        byte[] body;
        try {
            body = sb.toString().getBytes("UTF-8");
        } catch (IOException e) {
            return;
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(eventUrl).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
                conn.setFixedLengthStreamingMode(body.length);
                OutputStream os = conn.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    return;
                }
            } catch (IOException ignored) {
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
            sleepQuiet(400L);
        }
    }

    private ExecResult runPm(String[] pmArgs) throws IOException {
        List<String> cmd = new ArrayList<String>();
        cmd.add("app_process");
        cmd.add("/system/bin");
        cmd.add("com.android.commands.pm.Pm");
        for (int i = 0; i < pmArgs.length; i++) {
            cmd.add(pmArgs[i]);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("CLASSPATH", "/system/framework/pm.jar");
        pb.redirectErrorStream(true);
        return executeProcess(pb);
    }

    private ExecResult runExec(String[] cmd) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        return executeProcess(pb);
    }

    private void runShellSilent(String[] cmd) {
        try {
            runExec(cmd);
        } catch (IOException ignored) {
        }
    }

    private static ExecResult executeProcess(ProcessBuilder pb) throws IOException {
        Process proc = pb.start();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        InputStream in = proc.getInputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (baos.size() < 64 * 1024) {
                baos.write(buf, 0, n);
            }
        }
        int exit;
        try {
            exit = proc.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            exit = -1;
        }
        return new ExecResult(exit, new String(baos.toByteArray(), "UTF-8"));
    }

    private boolean isPackageInstalled(String pkgName) {
        try {
            String out = runExec(new String[] {"dumpsys", "package", pkgName}).output;
            return out.indexOf("versionName=") >= 0 && out.indexOf("Unable to find package") < 0;
        } catch (IOException e) {
            return false;
        }
    }

    private String readPackageVersion(String pkgName) {
        try {
            String out = runExec(new String[] {"dumpsys", "package", pkgName}).output;
            return extractFirstToken(out, "versionName=");
        } catch (IOException e) {
            return "";
        }
    }

    private static String computeSha256(File file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("sha256_unavailable");
        }
        InputStream in = new BufferedInputStream(new FileInputStream(file), BUFFER_SIZE);
        try {
            byte[] buf = new byte[BUFFER_SIZE];
            int n;
            while ((n = in.read(buf)) >= 0) {
                digest.update(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        return toHex(digest.digest());
    }

    private static boolean containsProcessLine(String psOut, String needle1, String needle2) {
        if (psOut == null) {
            return false;
        }
        String[] lines = psOut.replace('\r', '\n').split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.indexOf(needle1) >= 0 && (needle2 == null || line.indexOf(needle2) >= 0)) {
                return true;
            }
        }
        return false;
    }

    private static String extractFirstToken(String text, String prefix) {
        if (text == null) {
            return "";
        }
        int idx = text.indexOf(prefix);
        if (idx < 0) {
            return "";
        }
        int start = idx + prefix.length();
        int end = start;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (c <= ' ') {
                break;
            }
            end++;
        }
        return text.substring(start, end);
    }

    private static String extractLastToken(String text, String prefix) {
        if (text == null) {
            return "";
        }
        int idx = text.lastIndexOf(prefix);
        if (idx < 0) {
            return "";
        }
        int start = idx + prefix.length();
        int end = start;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (c <= ' ') {
                break;
            }
            end++;
        }
        return text.substring(start, end);
    }

    private static String readSelfPid() {
        try {
            File self = new File("/proc/self").getCanonicalFile();
            return self.getName();
        } catch (IOException e) {
            return "";
        }
    }

    private static String readFileText(String path) {
        File f = new File(path);
        if (!f.isFile()) {
            return "";
        }
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[256];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, "UTF-8").trim() : "";
        } catch (IOException e) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static String deriveDeviceIdFromMac(String mac) {
        if (mac == null) {
            return "";
        }
        String clean = mac.trim().toLowerCase().replace(":", "");
        if (clean.length() != 12) {
            return "";
        }
        for (int i = 0; i < 12; i++) {
            char c = clean.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return "";
            }
        }
        return "r1-" + clean.substring(6);
    }

    private static String normalizeSetting(String raw) {
        if (raw == null) {
            return "";
        }
        String t = raw.trim();
        return ("null".equalsIgnoreCase(t) || t.length() == 0) ? "" : t;
    }

    private static boolean isValidDeviceId(String id) {
        if (id == null || id.length() == 0 || id.length() > 64) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    deleteRecursive(children[i]);
                }
            }
        }
        f.delete();
    }

    private static String joinUrl(String base, String rel) {
        if (base.endsWith("/") && rel.startsWith("/")) {
            return base.substring(0, base.length() - 1) + rel;
        }
        if (!base.endsWith("/") && !rel.startsWith("/")) {
            return base + "/" + rel;
        }
        return base + rel;
    }

    private static String getOrEmpty(Map<String, String> map, String key) {
        String v = map.get(key);
        return v == null ? "" : v.trim();
    }

    private static String getOrDefault(Map<String, String> map, String key, String fallback) {
        String v = getOrEmpty(map, key);
        return v.length() > 0 ? v : fallback;
    }

    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLongSafe(String s, long fallback) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String randomHex(int numBytes) {
        byte[] b = new byte[numBytes];
        new SecureRandom().nextBytes(b);
        return toHex(b);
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

    private static String safeSingleLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class ExecResult {
        final int exitCode;
        final String output;

        ExecResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }
}
