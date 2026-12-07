// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OTA self-install orchestrator for the Android gateway (Phicomm R1, stock UNROOTED 5.1.1).
 *
 * <p>Flow mandated by the owner:</p>
 * <ol>
 *   <li>Core sends {@code ota_upgrade{url, sha256, version_code}} over the northbound session;
 *       the session forwards it here (Core gates on the {@code ota_self_install} capability).</li>
 *   <li>Download via {@link OtaDownloader} with streaming SHA-256 and resume
 *       ({@code ota_progress downloading} with percent).</li>
 *   <li>Verify: recompute SHA-256 of the file on disk, case-insensitive compare
 *       ({@code ota_progress verifying}).</li>
 *   <li>Dispatch a DETACHED silent install through the device's own adbd
 *       ({@code 127.0.0.1:5555} only) using {@code app_process} + {@code Pm install -r}
 *       ({@code ota_progress installing}). The subshell is backgrounded with HUP trapped and all
 *       std streams redirected off the adb session, because adbd sessions die mid-{@code pm
 *       install} when the client connection closes — the root cause of this morning's failed
 *       installs. Exactly:
 *       <pre>
 *       trap '' HUP; ( CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm install -r &lt;apk_path&gt; &gt; &lt;resultdir&gt;/pm.out 2&gt;&amp;1; echo $? &gt; &lt;resultdir&gt;/pm.rc ) &lt;/dev/null &gt;/dev/null 2&gt;&amp;1 &amp;
 *       </pre></li>
 *   <li>Poll {@code pm.rc}/{@code pm.out} over short-lived loopback adb connections every 3 s.
 *       {@code Success} or rc 0 stops polling — the package replace kills this app moments
 *       later, {@code BootReceiver} restarts {@code GatewayService}, which reconnects and the
 *       new {@code version_code} tells Core "done". The gateway NEVER reports a done stage.</li>
 *   <li>{@code Failure [...]} / rc != 0 → {@code ota_progress failed} with
 *       {@code install_failed:&lt;pm reason&gt;} and a full sweep.</li>
 * </ol>
 *
 * <p>Concurrency guard: while an OTA is in flight (runtime flag, or the {@code ota.inflight}
 * marker file across process restarts — the marker IS the in-flight signal) a new
 * {@code ota_upgrade} command is REJECTED with {@code ota_progress failed(busy)} and logged.
 * A second {@code pm install} is never issued while the marker exists and {@code pm.rc} is
 * absent. At service start a marker from a previous process is resolved by a bounded poll
 * (conclusive outcome handled; inconclusive ⇒ marker removed + sweep, because the mandated
 * startup sweep already deleted the staged apk, making the previous install untrackable).</p>
 */
public final class OtaUpgradeManager {

    public static final long DEFAULT_POLL_INTERVAL_MS = 3000L;
    /** Matches Core's 900s installing timeout with wide headroom over RK3229 ~300s pm install. */
    public static final long DEFAULT_INSTALL_POLL_WINDOW_MS = 900_000L;
    public static final long DEFAULT_STARTUP_RESOLVE_WINDOW_MS = 20_000L;
    public static final int DEFAULT_ADB_RETRY_ATTEMPTS = 3;
    public static final long DEFAULT_ADB_RETRY_BACKOFF_MS = 1500L;

    public static final String STAGE_DOWNLOADING = "downloading";
    public static final String STAGE_VERIFYING = "verifying";
    public static final String STAGE_INSTALLING = "installing";
    public static final String STAGE_FAILED = "failed";

    public static final String REASON_BUSY = "busy";
    public static final String REASON_INVALID_COMMAND = "invalid_command";
    public static final String REASON_ADB_UNREACHABLE = "adb_unreachable";
    public static final String REASON_VERIFY_FAILED = "verify_failed";
    public static final String REASON_INSTALL_TIMEOUT = "install_failed:timeout";

    /** Dispatched command shape — EXACTLY as mandated (owner contract, do not reformat). */
    public static final String PM_INSTALL_COMMAND_TEMPLATE =
            "trap '' HUP; ( CLASSPATH=/system/framework/pm.jar app_process /system/bin"
                    + " com.android.commands.pm.Pm install -r <apk_path>"
                    + " > <resultdir>/pm.out 2>&1; echo $? > <resultdir>/pm.rc )"
                    + " </dev/null >/dev/null 2>&1 &";

    public static final String POLL_COMMAND_TEMPLATE =
            "echo RC=$(cat <resultdir>/pm.rc 2>/dev/null); echo OUT_BEGIN;"
                    + " cat <resultdir>/pm.out 2>/dev/null";

    /**
     * Pure mksh probe of {@code /proc/[0-9]*&#47;cmdline} (zero grep/tr dependency; stock Android
     * 5.1 toolbox {@code ps} only prints {@code argv[0]} = {@code app_process} without class args).
     */
    public static final String PM_ACTIVE_PROBE_COMMAND =
            "for f in /proc/[0-9]*/cmdline; do cat \"$f\" 2>/dev/null; echo; done";

    /** Progress + failure events ride the northbound session ({@code ota_progress}). */
    public interface EventSink {
        void onOtaProgress(String stage, Long percent, String error, Long versionCode);
    }

    /** Runs a shell command through the device's own loopback adbd ({@link LoopbackAdbShell}). */
    public interface ShellRunner {
        String runShell(String command) throws IOException;
    }

    /**
     * Pushes a locally verified APK into the shell-owned stage directory via ADB {@code sync:SEND}
     * ({@link LoopbackAdbShell#syncPush}), bypassing app-private 0700 / SELinux {@code app_data_file}
     * barriers on stock R1 units.
     */
    public interface StagePusher {
        void pushFile(File localFile, String remotePath, int mode) throws IOException;
    }

    /** Free-form diagnostic log line (service logcat ring, or a test collector). */
    public interface DiagnosticLog {
        void log(String line);
    }

    public static final String REASON_STAGE_TRANSFER_FAILED = "install_failed:stage_transfer";
    public static final String REASON_STAGE_SIZE_MISMATCH = "install_failed:stage_size_mismatch";

    private final Object lock = new Object();
    private final File downloadRoot;
    private final File fallbackRoot;
    private final EventSink sink;
    private final ShellRunner shell;
    private final StagePusher stagePusher;
    private final DiagnosticLog diagLog;
    private final long pollIntervalMs;
    private final long installWindowMs;
    private final long startupResolveWindowMs;
    private final ExecutorService worker;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final AtomicBoolean startupResolving = new AtomicBoolean(false);
    /**
     * Cancel-on-destroy flag (audit note N3): set by {@link #cancel()} from
     * {@code GatewayService.onDestroy} and checked at every stage boundary, between download
     * stream reads (via the {@link OtaDownloader.CancelHook}) and in both poll loops, so a
     * destroyed service stops OTA work promptly. A cancelled run emits NO events (neither
     * failed nor done): Core re-syncs after the BootReceiver restart, and kept download state
     * resumes on a later retry.
     */
    private volatile boolean cancelled = false;

    /** Stops any in-flight OTA work promptly (service destroy). */
    public void cancel() {
        this.cancelled = true;
        worker.shutdownNow();
    }

    public boolean isCancelled() {
        return cancelled;
    }

    public OtaUpgradeManager(
            File downloadRoot,
            File fallbackRoot,
            EventSink sink,
            ShellRunner shell,
            DiagnosticLog log) {
        this(downloadRoot, fallbackRoot, sink, shell, null, log,
                DEFAULT_POLL_INTERVAL_MS,
                DEFAULT_INSTALL_POLL_WINDOW_MS,
                DEFAULT_STARTUP_RESOLVE_WINDOW_MS);
    }

    public OtaUpgradeManager(
            File downloadRoot,
            File fallbackRoot,
            EventSink sink,
            ShellRunner shell,
            StagePusher stagePusher,
            DiagnosticLog log) {
        this(downloadRoot, fallbackRoot, sink, shell, stagePusher, log,
                DEFAULT_POLL_INTERVAL_MS,
                DEFAULT_INSTALL_POLL_WINDOW_MS,
                DEFAULT_STARTUP_RESOLVE_WINDOW_MS);
    }

    public OtaUpgradeManager(
            File downloadRoot,
            File fallbackRoot,
            EventSink sink,
            ShellRunner shell,
            DiagnosticLog log,
            long pollIntervalMs,
            long installWindowMs,
            long startupResolveWindowMs) {
        this(downloadRoot, fallbackRoot, sink, shell, null, log,
                pollIntervalMs, installWindowMs, startupResolveWindowMs);
    }

    public OtaUpgradeManager(
            File downloadRoot,
            File fallbackRoot,
            EventSink sink,
            ShellRunner shell,
            StagePusher stagePusher,
            DiagnosticLog log,
            long pollIntervalMs,
            long installWindowMs,
            long startupResolveWindowMs) {
        this.downloadRoot = downloadRoot;
        this.fallbackRoot = fallbackRoot;
        this.sink = sink;
        this.shell = shell;
        this.stagePusher = stagePusher;
        this.diagLog = log;
        this.pollIntervalMs = Math.max(1L, pollIntervalMs);
        this.installWindowMs = Math.max(this.pollIntervalMs, installWindowMs);
        this.startupResolveWindowMs = Math.max(this.pollIntervalMs, startupResolveWindowMs);
        ThreadFactory tf = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "hm-ota");
                t.setDaemon(true);
                return t;
            }
        };
        this.worker = Executors.newSingleThreadExecutor(tf);
    }

    // ------------------------------------------------------------------ entry points

    /**
     * Core {@code ota_upgrade} command. Invalid commands fail with {@code invalid_command}; a
     * command while another OTA is in flight fails with {@code busy} (logged + emitted — the
     * chosen policy so Core can surface it).
     */
    public void onCommand(final String url, final String sha256Hex, final long versionCode) {
        if (cancelled || worker.isShutdown()) {
            return;
        }
        if (!isValidCommand(url, sha256Hex, versionCode)) {
            emit(STAGE_FAILED, null, REASON_INVALID_COMMAND, versionCode);
            log("rejected invalid ota_upgrade command (url/sha256/version_code)");
            return;
        }
        if (isBusy()) {
            log("ignored ota_upgrade for version_code=" + versionCode + ": another OTA in flight");
            emit(STAGE_FAILED, null, REASON_BUSY, versionCode);
            return;
        }
        synchronized (lock) {
            if (cancelled || worker.isShutdown()) {
                return;
            }
            if (!inFlight.compareAndSet(false, true)) {
                log("ignored ota_upgrade for version_code=" + versionCode + ": racing in-flight OTA");
                emit(STAGE_FAILED, null, REASON_BUSY, versionCode);
                return;
            }
        }
        final String sha = sha256Hex.trim().toLowerCase(Locale.US);
        final String urlTrimmed = url.trim();
        try {
            worker.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        runUpgrade(urlTrimmed, sha, versionCode);
                    } catch (Throwable t) {
                        // The worker must never die: every path below already emits failed, but a
                        // truly unexpected crash still has to release the in-flight guard.
                        String cls = sanitizeUnexpectedClass(t);
                        log("ota worker crashed: " + cls
                                + (t.getMessage() != null ? (": " + t.getMessage()) : ""));
                        emit(STAGE_FAILED, null, "install_failed:unexpected:" + cls, versionCode);
                    } finally {
                        inFlight.set(false);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            inFlight.set(false);
        }
    }

    /**
     * Service start: mandated full sweep of BOTH roots; a marker left by a previous process is
     * resolved first by a bounded poll so a still-live detached install can conclude before any
     * file is touched.
     */
    public void onServiceStarted() {
        if (cancelled || worker.isShutdown()) {
            return;
        }
        startupResolving.set(true);
        try {
            worker.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        runStartupResolution();
                    } catch (Throwable t) {
                        log("ota startup resolution crashed: " + t.getClass().getSimpleName());
                    } finally {
                        startupResolving.set(false);
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            startupResolving.set(false);
        }
    }

    // ------------------------------------------------------------------ worker jobs

    private void runUpgrade(String url, String sha, long versionCode) {
        if (cancelled) {
            // Service destroyed before this queued job started: stop quietly (N3).
            return;
        }
        emit(STAGE_DOWNLOADING, Long.valueOf(0), null, versionCode);
        OtaDownloader.DownloadResult dl;
        try {
            dl = OtaDownloader.download(url, sha, downloadRoot, new OtaDownloader.ProgressCallback() {
                @Override
                public void onProgress(int percent) {
                    emit(STAGE_DOWNLOADING, Long.valueOf(percent), null, versionCode);
                }
            }, new OtaDownloader.CancelHook() {
                @Override
                public boolean cancelled() {
                    return cancelled; // checked between stream reads (N3 cancel-on-destroy)
                }
            });
        } catch (OtaDownloader.FailureException fe) {
            if (cancelled) {
                // Cancelled by service destroy: neither failed nor done — Core re-syncs after
                // the BootReceiver restart; the kept .part + meta resume on a later retry.
                log("ota cancelled by service destroy during download");
                return;
            }
            if (OtaDownloader.REASON_DOWNLOAD_FAILED.equals(fe.reason)) {
                // Part + meta intentionally retained for the retried command's resume.
                log("ota download failed (kept resume part): " + fe.getMessage());
                emit(STAGE_FAILED, null, OtaDownloader.REASON_DOWNLOAD_FAILED, versionCode);
            } else {
                log("ota download rejected: " + fe.getMessage());
                sweepAll();
                emit(STAGE_FAILED, null, fe.reason, versionCode);
            }
            return;
        } catch (IOException io) {
            if (cancelled) {
                log("ota cancelled by service destroy during download");
                return;
            }
            log("ota download transport failed: " + io.getMessage());
            emit(STAGE_FAILED, null, OtaDownloader.REASON_DOWNLOAD_FAILED, versionCode);
            return;
        }
        if (cancelled) {
            log("ota cancelled by service destroy after download");
            return;
        }

        emit(STAGE_VERIFYING, null, null, versionCode);
        String onDiskSha;
        try {
            if (dl.apkFile.length() <= 0 || dl.apkFile.length() > OtaDownloader.MAX_APK_BYTES) {
                throw new IOException("size out of range: " + dl.apkFile.length());
            }
            onDiskSha = OtaDownloader.sha256Hex(dl.apkFile);
        } catch (IOException io) {
            sweepAll();
            log("ota verify failed to read apk: " + io.getMessage());
            emit(STAGE_FAILED, null, REASON_VERIFY_FAILED, versionCode);
            return;
        }
        if (!onDiskSha.equalsIgnoreCase(sha)) {
            sweepAll();
            log("ota verify sha mismatch (expected " + sha + " got " + onDiskSha + ")");
            emit(STAGE_FAILED, null, OtaDownloader.REASON_SHA_MISMATCH, versionCode);
            return;
        }

        // Issue #52 DAC gate: pm's APK parse runs as the system uid; the staged file must be
        // world-readable (and its dir traversable) or pm is DAC-refused
        // (INSTALL_FAILED_INVALID_APK). Re-asserted here even though the downloader already set
        // it, so a staged file from any producer/older run is covered before dispatch.
        if (!OtaStorage.makeWorldReadable(dl.apkFile)) {
            log("ota WARNING: could not set world-read on staged apk "
                    + dl.apkFile.getAbsolutePath() + "; pm (system uid) may be DAC-refused");
        }
        OtaStorage.makeDirTraversable(dl.apkFile.getParentFile());

        File resultDir = resolveResultDir(dl.apkFile);
        String apkPath = dl.apkFile.getAbsolutePath();

        // Shell-owned stage transfer via ADB sync:SEND: when the downloaded APK lives in an
        // app-private directory (0700 + SELinux app_data_file), push it into /data/local/tmp/hm-ota
        // as the shell user (0644, shell_data_file), verify its remote byte count via ls -l,
        // atomically rename into place, and free the app-private copy before pm/dex2oat runs.
        if (stagePusher != null && !isUnderStageRoot(apkPath)) {
            String stageDir = OtaStorage.STAGE_ROOT_PATH;
            String remotePart = stageDir + "/" + OtaStorage.PART_NAME;
            String remoteApk = stageDir + "/" + OtaStorage.APK_NAME;
            String remoteOut = stageDir + "/" + OtaStorage.PM_OUT_NAME;
            String remoteRc = stageDir + "/" + OtaStorage.PM_RC_NAME;
            long expectedBytes = dl.apkFile.length();
            long retryBackoffMs = Math.min(DEFAULT_ADB_RETRY_BACKOFF_MS, pollIntervalMs);
            boolean staged = false;
            for (int attempt = 1; attempt <= DEFAULT_ADB_RETRY_ATTEMPTS; attempt++) {
                if (cancelled) {
                    log("ota cancelled by service destroy during remote stage");
                    return;
                }
                try {
                    shell.runShell("mkdir -p " + stageDir + " && rm -f "
                            + remoteApk + " " + remotePart + " " + remoteOut + " " + remoteRc);
                    stagePusher.pushFile(dl.apkFile, remotePart, LoopbackAdbShell.MODE_REGULAR_0644);
                    String lsOut = shell.runShell("ls -l " + remotePart);
                    long remoteBytes = parseLsFileSize(lsOut);
                    if (remoteBytes != expectedBytes) {
                        sweepRemoteStage();
                        sweepAll();
                        log("ota remote stage size mismatch: expected=" + expectedBytes
                                + " got=" + remoteBytes + " ls=" + lsOut);
                        emit(STAGE_FAILED, null, REASON_STAGE_SIZE_MISMATCH, versionCode);
                        return;
                    }
                    shell.runShell("mv " + remotePart + " " + remoteApk);
                    staged = true;
                    break;
                } catch (IOException io) {
                    if (attempt < DEFAULT_ADB_RETRY_ATTEMPTS && !cancelled
                            && isRetryableAdbFailure(io)) {
                        log("ota adb sync stage attempt " + attempt + "/"
                                + DEFAULT_ADB_RETRY_ATTEMPTS + " failed (" + io.getMessage()
                                + "); retrying in " + retryBackoffMs + " ms");
                        sleepQuietly(retryBackoffMs);
                        continue;
                    }
                    sweepRemoteStage();
                    sweepAll();
                    log("ota adb sync stage failed after " + attempt + " attempt(s): "
                            + io.getMessage());
                    String reason = (io.getMessage() != null
                            && io.getMessage().startsWith(REASON_ADB_UNREACHABLE))
                            ? REASON_ADB_UNREACHABLE
                            : REASON_STAGE_TRANSFER_FAILED;
                    emit(STAGE_FAILED, null, reason, versionCode);
                    return;
                }
            }
            if (!staged) {
                return;
            }
            // Free the 24 MB app-private cache copy before pm install / dex2oat runs.
            dl.apkFile.delete();
            apkPath = remoteApk;
            resultDir = new File(stageDir);
        }

        if (!isShellSafePath(apkPath) || !isShellSafePath(resultDir.getAbsolutePath())) {
            sweepAll();
            log("ota refused unsafe install path: " + apkPath);
            emit(STAGE_FAILED, null, "install_failed:unsafe_path", versionCode);
            return;
        }

        if (cancelled) {
            log("ota cancelled by service destroy before install dispatch");
            return;
        }
        Map<String, Object> marker = new LinkedHashMap<String, Object>();
        marker.put("url", url);
        marker.put("sha256", sha);
        marker.put("version_code", Long.valueOf(versionCode));
        marker.put("apk_path", apkPath);
        marker.put("result_dir", resultDir.getAbsolutePath());
        marker.put("dispatched_at_ms", Long.valueOf(System.currentTimeMillis()));
        try {
            OtaStorage.writeMarker(downloadRoot, marker);
        } catch (IOException io) {
            sweepAll();
            log("ota marker write failed: " + io.getMessage());
            emit(STAGE_FAILED, null, "install_failed:marker_write", versionCode);
            return;
        }

        emit(STAGE_INSTALLING, null, null, versionCode);
        String dispatchCommand = PM_INSTALL_COMMAND_TEMPLATE
                .replace("<apk_path>", apkPath)
                .replace("<resultdir>", resultDir.getAbsolutePath());
        long dispatchBackoffMs = Math.min(DEFAULT_ADB_RETRY_BACKOFF_MS, pollIntervalMs);
        boolean dispatched = false;
        for (int attempt = 1; attempt <= DEFAULT_ADB_RETRY_ATTEMPTS; attempt++) {
            if (cancelled) {
                log("ota cancelled by service destroy during install dispatch");
                return;
            }
            try {
                shell.runShell(dispatchCommand);
                dispatched = true;
                break;
            } catch (IOException io) {
                // For mid-stream EOF / ambiguous failures (including on the final attempt!),
                // check whether the detached pm already started or wrote pm.rc/pm.out before
                // retrying or sweeping — sweeping an active pm would unlink its APK mid-install.
                if (!cancelled && isRetryableAdbFailure(io) && !isPreConnectAdbFailure(io)
                        && isPmAlreadyActiveOrDone(resultDir)) {
                    log("ota adb dispatch returned " + io.getMessage()
                            + " on attempt " + attempt
                            + " but pm install is already active/finished; skipping duplicate dispatch");
                    dispatched = true;
                    break;
                }
                if (attempt < DEFAULT_ADB_RETRY_ATTEMPTS && !cancelled
                        && isRetryableAdbFailure(io)) {
                    log("ota adb dispatch attempt " + attempt + "/"
                            + DEFAULT_ADB_RETRY_ATTEMPTS + " failed (" + io.getMessage()
                            + "); retrying in " + dispatchBackoffMs + " ms");
                    sleepQuietly(dispatchBackoffMs);
                    continue;
                }
                OtaStorage.deleteMarker(downloadRoot);
                sweepAll();
                log("ota adb dispatch failed after " + attempt + " attempt(s): "
                        + io.getMessage());
                emit(STAGE_FAILED, null, REASON_ADB_UNREACHABLE, versionCode);
                return;
            }
        }
        if (!dispatched) {
            return;
        }

        long deadlineNs = System.nanoTime() + installWindowMs * 1_000_000L;
        while ((System.nanoTime() - deadlineNs) < 0L) {
            if (cancelled) {
                // Service destroyed mid-poll: stop quietly; the next service start resolves the
                // marker via the normal startup resolution (N3).
                log("ota cancelled by service destroy during install polling");
                return;
            }
            sleepQuietly(pollIntervalMs);
            InstallResult r = pollInstallResult(resultDir);
            if (r != null && r.success) {
                // The device will kill this app for the package replace; per contract nothing
                // more is emitted. Best-effort cleanup; the BootReceiver restart sweeps again.
                OtaStorage.deleteMarker(downloadRoot);
                sweepAll();
                log("ota pm install success for version_code=" + versionCode
                        + "; awaiting package replace");
                return;
            }
            if (r != null && !r.success) {
                String reason = "install_failed:" + r.reason;
                OtaStorage.deleteMarker(downloadRoot);
                sweepAll();
                log("ota pm install failed: " + r.reason);
                emit(STAGE_FAILED, null, reason, versionCode);
                return;
            }
            // Inconclusive (pm still running, or the poll transport hiccupped): keep polling.
        }
        // Do NOT delete the staged APK or inflight marker and do NOT emit STAGE_FAILED here:
        // on slow RK3229 units pm install/dex2oat may still be running, so sweeping would delete
        // the APK under pm and emitting failed would clobber Core's 900s late-completion recovery.
        // The marker stays intact so startup resolution resolves or clears it on next start.
        log("ota install poll window elapsed without pm.rc for version_code=" + versionCode
                + "; preserving staged apk and inflight marker for late completion");
    }

    private void runStartupResolution() {
        if (cancelled) {
            return;
        }
        // Issue #52 DAC gate: keep both candidate roots traversable (o+rx) so the system-uid
        // pm can reach a staged file inside whichever root the runtime probe selected.
        OtaStorage.makeDirTraversable(downloadRoot);
        if (!fallbackRoot.getAbsolutePath().equals(downloadRoot.getAbsolutePath())) {
            OtaStorage.makeDirTraversable(fallbackRoot);
        }
        Map<String, Object> marker = OtaStorage.readMarker(downloadRoot);
        if (marker == null) {
            marker = OtaStorage.readMarker(fallbackRoot);
        }
        if (marker == null) {
            int swept = sweepAll();
            log("startup sweep removed " + swept + " stale OTA file(s)");
            return;
        }
        Long vc = marker.get("version_code") instanceof Number
                ? Long.valueOf(((Number) marker.get("version_code")).longValue()) : null;
        String resultDirPath = MiniJson.getString(marker, "result_dir",
                OtaStorage.STAGE_ROOT_PATH);
        File resultDir = new File(resultDirPath);
        log("resolving ota.inflight marker from a previous process (version_code="
                + vc + ")");
        long deadlineNs = System.nanoTime() + startupResolveWindowMs * 1_000_000L;
        while ((System.nanoTime() - deadlineNs) < 0L) {
            if (cancelled) {
                return;
            }
            sleepQuietly(pollIntervalMs);
            InstallResult r = pollInstallResult(resultDir);
            if (r != null && r.success) {
                OtaStorage.deleteMarker(downloadRoot);
                OtaStorage.deleteMarker(fallbackRoot);
                sweepAll();
                log("previous ota install concluded with success; version readback is Core's signal");
                return;
            }
            if (r != null && !r.success) {
                OtaStorage.deleteMarker(downloadRoot);
                OtaStorage.deleteMarker(fallbackRoot);
                sweepAll();
                log("previous ota install concluded with failure: " + r.reason);
                emit(STAGE_FAILED, null, "install_failed:" + r.reason, vc);
                return;
            }
        }
        // Inconclusive. The mandated startup sweep deletes the staged apk, so the previous
        // install is no longer trackable — clear the marker (with it gone, the in-flight guard
        // opens again) and wipe everything. A still-live detached pm simply finishes later and
        // the resulting package replace is reported through the normal version_code readback.
        OtaStorage.deleteMarker(downloadRoot);
        OtaStorage.deleteMarker(fallbackRoot);
        int swept = sweepAll();
        log("previous ota install inconclusive; marker cleared, sweep removed " + swept
                + " file(s)");
    }

    // ------------------------------------------------------------------ helpers

    /** Polls pm.rc/pm.out through the loopback adb shell; null = inconclusive. */
    InstallResult pollInstallResult(File resultDir) {
        String dir = resultDir.getAbsolutePath();
        String command = POLL_COMMAND_TEMPLATE.replace("<resultdir>", dir);
        String out;
        try {
            out = shell.runShell(command);
        } catch (IOException io) {
            return null; // transport hiccup; the next poll round retries
        }
        return parsePollOutput(out);
    }

    /** Pure parser for the poll command output (visible for tests). */
    static InstallResult parsePollOutput(String output) {
        if (output == null) {
            return null;
        }
        String rc = null;
        String pmOut = "";
        int outBegin = output.indexOf("OUT_BEGIN");
        String head = outBegin >= 0 ? output.substring(0, outBegin) : output;
        for (String line : head.split("\n")) {
            String t = line.trim();
            if (t.startsWith("RC=")) {
                rc = t.substring(3).trim();
            }
        }
        if (outBegin >= 0) {
            pmOut = output.substring(outBegin + "OUT_BEGIN".length()).trim();
        }
        boolean failureKnown = (rc != null && !rc.isEmpty() && !"0".equals(rc))
                || pmOut.contains("Failure");
        boolean success = "0".equals(rc) && pmOut.contains("Success") && !failureKnown;
        if (!success && !failureKnown) {
            return null;
        }
        if (failureKnown) {
            String reason = extractPmFailureReason(pmOut);
            if (reason == null && rc != null && !rc.isEmpty()) {
                reason = "rc_" + rc;
            }
            return new InstallResult(false, reason != null ? reason : "unknown");
        }
        return new InstallResult(true, "success");
    }

    /** Extracts and shell-sanitizes the lowercased reason inside pm's {@code Failure [...]} marker. */
    static String extractPmFailureReason(String pmOut) {
        if (pmOut == null) {
            return null;
        }
        int open = pmOut.indexOf("Failure [");
        if (open < 0) {
            return null;
        }
        int close = pmOut.indexOf(']', open);
        if (close < 0) {
            return "unspecified";
        }
        String raw = pmOut.substring(open + "Failure [".length(), close).trim();
        if (raw.isEmpty()) {
            return "unspecified";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = Character.toLowerCase(raw.charAt(i));
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.';
            sb.append(ok ? c : '_');
        }
        return sb.toString();
    }

    /**
     * Result dir for pm.out/pm.rc: {@code /data/local/tmp/hm-ota} when usable (exists already —
     * e.g. created by the provisioning tool — or creatable by this app), else the apk's own
     * directory (the shell user can read both mandated locations).
     */
    private File resolveResultDir(File apkFile) {
        File preferred = new File(OtaStorage.STAGE_ROOT_PATH);
        if (OtaStorage.isResultDirUsable(preferred)) {
            return preferred;
        }
        return apkFile.getParentFile() != null ? apkFile.getParentFile() : downloadRoot;
    }

    /** Rejects paths that would need shell quoting (dispatch template uses bare paths). */
    static boolean isShellSafePath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 32 || c >= 127) {
                return false;
            }
            if ("\"'`$;|&<>\\*?~#(){}!".indexOf(c) >= 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidCommand(String url, String sha256Hex, long versionCode) {
        if (url == null || url.trim().isEmpty() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            return false;
        }
        if (!OtaDownloader.isValidSha256Hex(sha256Hex)) {
            return false;
        }
        return versionCode >= 0 && versionCode <= 0xFFFFFFFFL;
    }

    /**
     * Runtime in-flight flag, active startup resolution, or a non-stale marker left by a
     * previous process. When a marker has exceeded {@code installWindowMs} while not in flight,
     * probes {@code pm.rc}/{@code pm.out} and {@code /proc/[0-9]*&#47;cmdline} to self-heal stale
     * markers left by a killed {@code pm} process without clearing anything if ADB is unreachable
     * or {@code pm} is still alive.
     */
    private boolean isBusy() {
        if (inFlight.get() || startupResolving.get()) {
            return true;
        }
        boolean clearedStale = false;
        File[] roots = new File[] { downloadRoot, fallbackRoot };
        for (File root : roots) {
            if (root == null) {
                continue;
            }
            Map<String, Object> marker = OtaStorage.readMarker(root);
            if (marker == null) {
                continue;
            }
            long dispatchedAtMs = MiniJson.getLong(marker, "dispatched_at_ms", 0L);
            long nowMs = System.currentTimeMillis();
            boolean windowElapsed = dispatchedAtMs <= 0L
                    || nowMs < dispatchedAtMs
                    || (nowMs - dispatchedAtMs) >= installWindowMs;
            if (!windowElapsed) {
                return true;
            }
            if (shell == null) {
                return true;
            }
            String resultDirPath = MiniJson.getString(marker, "result_dir",
                    OtaStorage.STAGE_ROOT_PATH);
            File resultDir = new File(resultDirPath);
            InstallResult concluded = pollInstallResult(resultDir);
            if (concluded != null) {
                OtaStorage.deleteMarker(root);
                clearedStale = true;
                log("cleared concluded stale ota.inflight marker in " + root.getAbsolutePath()
                        + " (success=" + concluded.success + ", reason=" + concluded.reason + ")");
                continue;
            }
            try {
                String cmdlines = shell.runShell(PM_ACTIVE_PROBE_COMMAND);
                if (cmdlines != null && cmdlines.contains("com.android.commands.pm.Pm")) {
                    return true;
                }
                InstallResult postProbe = pollInstallResult(resultDir);
                if (postProbe != null) {
                    OtaStorage.deleteMarker(root);
                    clearedStale = true;
                    log("cleared newly concluded stale ota.inflight marker in "
                            + root.getAbsolutePath() + " (success=" + postProbe.success
                            + ", reason=" + postProbe.reason + ")");
                } else {
                    OtaStorage.deleteMarker(root);
                    clearedStale = true;
                    log("self-healed dead-pm stale ota.inflight marker in "
                            + root.getAbsolutePath());
                }
            } catch (IOException io) {
                log("adb probe failed while checking stale ota.inflight marker ("
                        + io.getMessage() + "); preserving busy state");
                return true;
            }
        }
        if (clearedStale) {
            sweepAll();
        }
        return false;
    }

    /** Mandated full sweep: both roots, apk/part/meta/pm.out/pm.rc/marker + shell-owned stage. */
    int sweepAll() {
        OtaStorage.deleteMarker(downloadRoot);
        OtaStorage.deleteMarker(fallbackRoot);
        int localDeleted = OtaStorage.sweep(downloadRoot, fallbackRoot);
        if (stagePusher != null) {
            sweepRemoteStage();
        }
        return localDeleted;
    }

    /**
     * Best-effort cleanup of shell-owned files in {@code /data/local/tmp/hm-ota} (app uid
     * {@code u0_a18} cannot unlink files created by {@code adbd} under SELinux Enforcing).
     * Mirrors {@link OtaStorage#isSweepTarget(String)} so provisioning and OTA leftovers
     * ({@code *.apk}, {@code *.part}, {@code *.part.meta}, {@code *.out}, {@code *.rc},
     * {@code ota.inflight}) are all removed while unrelated files stay intact.
     */
    private void sweepRemoteStage() {
        String d = OtaStorage.STAGE_ROOT_PATH;
        String cmd = "rm -f "
                + d + "/*.apk "
                + d + "/*.part "
                + d + "/*.part.meta "
                + d + "/*.out "
                + d + "/*.rc "
                + d + "/" + OtaStorage.MARKER_NAME;
        IOException lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                shell.runShell(cmd);
                return;
            } catch (IOException io) {
                lastErr = io;
                if (attempt == 0 && !cancelled) {
                    sleepQuietly(Math.min(500L, pollIntervalMs));
                }
            }
        }
        if (lastErr != null) {
            log("ota remote stage sweep failed: " + lastErr.getMessage());
        }
    }

    private static boolean isUnderStageRoot(String path) {
        return path != null && path.startsWith(OtaStorage.STAGE_ROOT_PATH + "/");
    }

    /**
     * Transient loopback {@code adbd} failures worth retrying (single-threaded stock Android 5.1
     * {@code adbd} occasionally wedges on a stale/idle loopback socket and recovers on a fresh
     * connect). Permanent errors ({@code adb_auth_required}, {@code adb_sync_failed:*}, protocol
     * corruption) abort immediately without retrying.
     */
    static boolean isRetryableAdbFailure(IOException io) {
        if (io == null || io.getMessage() == null) {
            return false;
        }
        String msg = io.getMessage();
        return msg.startsWith(REASON_ADB_UNREACHABLE)
                || msg.startsWith("adb_stream_eof")
                || msg.startsWith("adb_open_refused")
                || msg.startsWith("adb_sync_closed_early");
    }

    /** True when the failure definitely occurred before adbd could spawn the shell command. */
    static boolean isPreConnectAdbFailure(IOException io) {
        if (io == null || io.getMessage() == null) {
            return false;
        }
        String msg = io.getMessage();
        return msg.startsWith("adb_unreachable:connection_refused")
                || msg.startsWith("adb_unreachable:handshake_timeout")
                || msg.startsWith("adb_open_refused");
    }

    /**
     * Checks whether a detached {@code Pm install} already produced output or is currently
     * running via {@code /proc/[0-9]*&#47;cmdline}, guarding against double-dispatch or
     * premature sweep after an ambiguous ADB error on stock Android 5.1 toolbox.
     */
    private boolean isPmAlreadyActiveOrDone(File resultDir) {
        if (pollInstallResult(resultDir) != null) {
            return true;
        }
        try {
            String cmdlines = shell.runShell(PM_ACTIVE_PROBE_COMMAND);
            if (cmdlines != null && cmdlines.contains("com.android.commands.pm.Pm")) {
                return true;
            }
        } catch (IOException ignored) {
            // Fall through to normal retry path if probe itself fails.
        }
        return false;
    }

    /**
     * Parses byte count from {@code ls -l <file>} output. Handles both stock Android 5.1 toolbox
     * 4-column output ({@code -rw-r--r-- shell shell 24123456 2026-12-05 19:30 update.apk.part},
     * size at token 3) and POSIX/busybox 5-column output (with link count, size at token 4).
     */
    static long parseLsFileSize(String lsOutput) {
        if (lsOutput == null) {
            return -1L;
        }
        String normalized = lsOutput.replace('\r', '\n');
        for (String rawLine : normalized.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty() || !line.startsWith("-")) {
                continue;
            }
            String[] tokens = line.split("\\s+");
            if (tokens.length >= 4 && isAsciiDigits(tokens[3])) {
                try {
                    return Long.parseLong(tokens[3]);
                } catch (NumberFormatException ignored) {
                    return -1L;
                }
            }
            if (tokens.length >= 5 && isAsciiDigits(tokens[4])) {
                try {
                    return Long.parseLong(tokens[4]);
                } catch (NumberFormatException ignored) {
                    return -1L;
                }
            }
        }
        return -1L;
    }

    private static boolean isAsciiDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private void emit(String stage, Long percent, String error, Long versionCode) {
        if (sink == null) {
            return;
        }
        try {
            sink.onOtaProgress(stage, percent, error, versionCode);
        } catch (Throwable ignored) {
            // A dead session must never take the OTA worker down; Core re-syncs on reconnect.
        }
    }

    public static final String DIAG_LOG_NAME = "ota-diag.log";
    private static final long DIAG_LOG_MAX_BYTES = 16L * 1024L;

    private static String sanitizeUnexpectedClass(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String name = t.getClass().getSimpleName();
        if (name == null || name.isEmpty()) {
            return "throwable";
        }
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length() && sb.length() < 48; i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_') {
                sb.append(c);
            }
        }
        return sb.length() > 0 ? sb.toString() : "throwable";
    }

    private void log(String line) {
        persistDiagLog(line);
        if (diagLog == null) {
            return;
        }
        try {
            diagLog.log(line);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Best-effort persistent diagnostic log inside {@code downloadRoot} (capped at 16 KiB, not
     * swept by {@link OtaStorage#isSweepTarget}) so noisy HAL logcat buffers (e.g. R1 UNI_4MIC)
     * never erase OTA failure traces.
     */
    private void persistDiagLog(String line) {
        if (downloadRoot == null || line == null) {
            return;
        }
        try {
            if (!downloadRoot.isDirectory()) {
                downloadRoot.mkdirs();
            }
            File logFile = new File(downloadRoot, DIAG_LOG_NAME);
            boolean append = logFile.length() < DIAG_LOG_MAX_BYTES;
            java.io.FileOutputStream out = new java.io.FileOutputStream(logFile, append);
            try {
                String entry = System.currentTimeMillis() + " " + line + "\n";
                out.write(entry.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /** One conclusive poll outcome. */
    static final class InstallResult {
        final boolean success;
        final String reason;

        InstallResult(boolean success, String reason) {
            this.success = success;
            this.reason = reason;
        }
    }
}
