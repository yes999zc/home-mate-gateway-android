// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import homes.mymate.gateway.pet.AssetPetSkinProvider;
import homes.mymate.gateway.pet.FloatingPetController;
import homes.mymate.gateway.pet.PetConfigStore;
import homes.mymate.gateway.pet.PetDirective;
import homes.mymate.gateway.pet.PetStateArbitrator;
import homes.mymate.gateway.protocol.AcousticGuard;
import homes.mymate.gateway.protocol.BoundedTwoTierQueue;
import homes.mymate.gateway.protocol.CoreApiClient;
import homes.mymate.gateway.protocol.CoreDiscovery;
import homes.mymate.gateway.protocol.DeviceRoutingPolicy;
import homes.mymate.gateway.protocol.KeywordHitHandler;
import homes.mymate.gateway.protocol.LocalKwsEngine;
import homes.mymate.gateway.protocol.LocalVadEngine;
import homes.mymate.gateway.protocol.MiniJson;
import homes.mymate.gateway.protocol.NorthboundSession;
import homes.mymate.gateway.protocol.LoopbackAdbShell;
import homes.mymate.gateway.protocol.OtaStorage;
import homes.mymate.gateway.protocol.OtaUpgradeManager;
import homes.mymate.gateway.protocol.RetreatGuard;
import homes.mymate.gateway.protocol.SntpClockSync;
import homes.mymate.gateway.protocol.TranscriptStateStore;

/**
 * Persistent 24/7 Foreground Service for Home Mate Android Universal Client (v2.0).
 *
 * v2.0 architectural overhaul:
 * - Dedicated {@code hm-northbound-tx} outbound writer thread with 2-tier bounded queues
 *   (lossless {@code controlQueue} always prioritized ahead of bounded drop-oldest {@code audioQueue})
 *   plus a 4-second TCP write-stall watchdog — completely eliminating audio-capture / TCP deadlocks.
 * - {@link ConnectivityManager.NetworkCallback} for immediate reconnect and LAN-priority failback.
 * - {@code intentionalReconnect} flag prevents manual Core switches from triggering auto-failover.
 * - Background ONNX model unpacking on {@code hm-kws-engine} thread (zero Main-thread ANR).
 * - Strict Android 10-16 FGS type compliance & mute privacy gate.
 * - Bounded {@link ExecutorService} for async control/HTTP calls.
 */
public final class GatewayService extends Service {

    public static final String EXTRA_FROM_BOOT = "extra_from_boot";
    public static final String ACTION_SUMMON_FLOATING_PET = "homes.mymate.gateway.ACTION_SUMMON_FLOATING_PET";
    private static final String CHANNEL_ID = "home_mate_gateway_channel";
    private static final int NOTIFICATION_ID = 8932;
    private static final int MAX_LOG_LINES = 120;
    private static final int AUDIO_TX_QUEUE_CAP = 32;
    private static final long TX_STALL_WATCHDOG_MS = 4000L;

    public interface UiTelemetryListener {
        void onTelemetryUpdated();
    }

    public interface DiscoveryCallback {
        void onCoresDiscovered(List<CoreDiscovery.DiscoveredCore> cores);
    }

    public interface CalibrationCallback {
        void onCalibrationDone(double measuredNoiseFloorDbfs, float recommendedGain);
    }

    public interface ModeApplyCallback {
        void onModeApplied(boolean ok, boolean authRequired);
    }

    public interface RoomSummariesCallback {
        void onRoomSummaries(List<CoreApiClient.RoomNodeSummary> summaries);
    }

    public interface ActionResultCallback {
        void onActionDone(boolean ok, boolean authRequired);
    }

    public interface HistoryCallback {
        void onHistoryLoaded(
                List<CoreApiClient.ChatEntry> messages,
                String currentSessionId,
                boolean authRequired,
                boolean ok);
    }

    public interface TokenVerifyCallback {
        void onTokenVerified(CoreApiClient.TokenVerifyResult result, String sanitizedToken);
    }

    public final class LocalBinder extends Binder {
        public GatewayService getService() {
            return GatewayService.this;
        }
    }

    /**
     * 2-tier non-blocking outbound transport decoupling audio capture from socket flush latency.
     * Backed by {@link BoundedTwoTierQueue} so concurrent producers and writer never leak permits
     * or stall on underflow.
     */
    private final class TwoTierOutboundTransport implements NorthboundSession.FrameTransport {
        private final Socket socket;
        private final BufferedWriter writer;
        private final BoundedTwoTierQueue queue = new BoundedTwoTierQueue(256, AUDIO_TX_QUEUE_CAP);
        private final ThreadLocal<Boolean> orderedControlBurst = new ThreadLocal<Boolean>();
        private final Object writeWatchdogLock = new Object();
        private volatile boolean alive = true;
        private boolean hasWriteStarted = false;
        private long writeStartedNs = 0L;
        private final Thread txThread;

        void beginOrderedBurst() {
            orderedControlBurst.set(Boolean.TRUE);
        }

        void endOrderedBurst() {
            orderedControlBurst.remove();
        }

        TwoTierOutboundTransport(Socket socket, BufferedWriter writer) {
            this.socket = socket;
            this.writer = writer;
            this.txThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runTxLoop();
                }
            }, "hm-northbound-tx");
            this.txThread.setDaemon(true);
            this.txThread.start();
        }

        @Override
        public void sendJsonLine(String jsonLine) throws IOException {
            if (!alive || queue.isClosed()) {
                throw new IOException("Outbound transport closed");
            }
            boolean inOrderedBurst = Boolean.TRUE.equals(orderedControlBurst.get());
            boolean isAudioBulk = !inOrderedBurst
                    && (jsonLine.contains("\"type\":\"audio_chunk\"")
                        || jsonLine.contains("\"type\":\"near_end_presence\""));
            if (!queue.enqueue(jsonLine, isAudioBulk)) {
                throw new IOException("Outbound transport closed");
            }
        }

        void checkWriteStall() {
            boolean stalled = false;
            synchronized (writeWatchdogLock) {
                if (alive && hasWriteStarted
                        && (System.nanoTime() - writeStartedNs) > TX_STALL_WATCHDOG_MS * 1_000_000L) {
                    stalled = true;
                }
            }
            if (stalled) {
                appendLog("NET", "TX write stalled >" + TX_STALL_WATCHDOG_MS + "ms; resetting socket");
                stop();
                try {
                    socket.close();
                } catch (IOException ignored) {
                }
            }
        }

        void stop() {
            alive = false;
            queue.close();
            txThread.interrupt();
        }

        private void runTxLoop() {
            try {
                while (alive && !Thread.currentThread().isInterrupted()) {
                    String line = queue.takeNext(250L);
                    if (line == null) {
                        continue;
                    }
                    synchronized (writeWatchdogLock) {
                        writeStartedNs = System.nanoTime();
                        hasWriteStarted = true;
                    }
                    try {
                        writer.write(line);
                        writer.write('\n');
                        writer.flush();
                    } finally {
                        synchronized (writeWatchdogLock) {
                            hasWriteStarted = false;
                        }
                    }
                }
            } catch (InterruptedException ignored) {
            } catch (IOException e) {
                if (alive) {
                    appendLog("NET", "TX write failed: " + e.getMessage());
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            } finally {
                synchronized (writeWatchdogLock) {
                    hasWriteStarted = false;
                }
                alive = false;
                queue.close();
            }
        }
    }

    private final IBinder binder = new LocalBinder();
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(4);
    private GatewayConfig config;
    private AudioEngine audioEngine;
    private LocalKwsEngine kwsEngine;
    private final AcousticGuard acousticGuard = new AcousticGuard();
    /**
     * Retreat self-hear evidence ring (issue {@code #40}): per-block mic/reference levels over
     * the phrase window, fed on the capture thread, read when the spotter fires. Before this the
     * gateway flushed every retreat unconditionally and reported {@code self_heard=false}.
     */
    private final RetreatGuard retreatGuard = new RetreatGuard();
    /** Gateway-side Silero VAD ({@code vad_speech}); null decisions until the model is published. */
    private LocalVadEngine vadEngine;
    /** Set once the pinned VAD model is verified and the engine published (Hello capability). */
    private volatile boolean gatewayVadReady = false;
    /**
     * OTA self-install orchestrator (loopback-adbd lane). Constructed in onCreate; its presence
     * is what advertises the {@code ota_self_install} Hello capability.
     */
    private OtaUpgradeManager otaManager;
    private SntpClockSync sntpClockSync;
    private HardwareAdapter hardwareAdapter;
    /**
     * Per-class keyword hit executor (issue {@code #40}). The decision is computed pure
     * ({@link KeywordHitHandler#decide}); these are the side effects it may request.
     */
    private final KeywordHitHandler.Host keywordHitHost = new KeywordHitHandler.Host() {
        @Override
        public boolean connected() {
            return GatewayService.this.connected;
        }

        @Override
        public String localState() {
            return assistantState;
        }

        @Override
        public boolean isActiveState(String state) {
            if (state == null) {
                return false;
            }
            String s = state.toLowerCase(Locale.US);
            if ("wake".equals(s) || "listening".equals(s) || "hearing".equals(s) || "thinking".equals(s)) {
                return true;
            }
            NorthboundSession session = activeSession;
            return "speaking".equals(s) && session != null && "full".equalsIgnoreCase(session.getDuplexMode());
        }

        @Override
        public void beginVoiceTurnHint() {
            assistantState = "listening";
            if (hardwareAdapter != null) {
                hardwareAdapter.onVoiceTurnStarted();
            }
            syncHardwareAndMedia();
            notifyUi();
        }

        @Override
        public void sendKeywordFact(
                final LocalKwsEngine.KwsEvent hit,
                final double rmsDbfs,
                final boolean selfHeard,
                final String wireClass,
                final boolean withPrerollFlush) {
            final long now = monotonicMs();
            sendAsync(new Runnable() {
                @Override
                public void run() {
                    NorthboundSession s = activeSession;
                    if (s != null && connected) {
                        TwoTierOutboundTransport tx = activeTxTransport;
                        if (withPrerollFlush && tx != null) {
                            tx.beginOrderedBurst();
                        }
                        try {
                            if (withPrerollFlush) {
                                // Atomically flush full wake-word preroll PCM BEFORE keyword and
                                // reopen live capture ONLY after both are queued (zero seq inversion).
                                s.flushPrerollAndSendKwsKeywordFact(now, hit, rmsDbfs, selfHeard, wireClass);
                            } else {
                                s.sendKwsKeywordFact(hit, rmsDbfs, selfHeard, wireClass);
                            }
                        } catch (IOException ignored) {
                        } finally {
                            if (withPrerollFlush && tx != null) {
                                tx.endOrderedBurst();
                            }
                        }
                    }
                }
            });
        }

        @Override
        public void retreatLocalExit(
                final LocalKwsEngine.KwsEvent hit,
                final double rmsDbfs,
                final boolean selfHeard,
                final String wireClass) {
            final long t0Ns = System.nanoTime();
            final List<String> flushed = audioEngine.stopAndFlush();
            final long latencyMs = Math.max(1L, (System.nanoTime() - t0Ns) / 1_000_000L);
            acousticGuard.onPlaybackStopped();
            if (hardwareAdapter != null) {
                hardwareAdapter.onPlaybackStopped();
                hardwareAdapter.onRetreatTriggered();
            }
            assistantState = "idle";
            syncHardwareAndMedia();
            notifyUi();
            sendAsync(new Runnable() {
                @Override
                public void run() {
                    NorthboundSession s = activeSession;
                    if (s != null && connected) {
                        try {
                            s.sendRetreatFull(hit.keyword, latencyMs, flushed, hit.fedMs, hit.lagMs,
                                    rmsDbfs, selfHeard, wireClass, null);
                        } catch (IOException ignored) {
                        }
                    }
                }
            });
        }

        @Override
        public void retreatFactOnly(
                final LocalKwsEngine.KwsEvent hit,
                final double rmsDbfs,
                final boolean selfHeard,
                final String wireClass) {
            // The guard vetoed the local exit (our own voice output was live and no near-end
            // speech proved itself): forward the fact with the TRUE self_heard and, when our own
            // answer was playing over the keyword window, the playback overlap that lets Core's
            // self_heard_retreat_overlap veto suppress the session exit. Nothing is flushed.
            String voiceOverlapId = null;
            NorthboundSession sNow = activeSession;
            if (audioEngine.hasActiveVoicePlayback() && sNow != null) {
                voiceOverlapId = sNow.currentTaskIdFor("voice");
            }
            final String overlapId = voiceOverlapId;
            sendAsync(new Runnable() {
                @Override
                public void run() {
                    NorthboundSession s = activeSession;
                    if (s != null && connected) {
                        try {
                            s.sendRetreatFull(hit.keyword, 0L, null, hit.fedMs, hit.lagMs,
                                    rmsDbfs, selfHeard, wireClass, overlapId);
                        } catch (IOException ignored) {
                        }
                    }
                }
            });
        }

        @Override
        public void openTranscriptConfirmWindow(long durationMs) {
            NorthboundSession s = activeSession;
            if (s != null) {
                s.openTranscriptConfirmWindow(durationMs);
            }
        }

        @Override
        public void armWakeConfirmRevert(final String preHitState, long delayMs) {
            final long framesBefore = assistantStateFrameCount.get();
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    // Core never answered (older Core that sends no forced state after an
                    // ignored keyword): undo the optimistic hint, resuming external playback.
                    if (GatewayService.this.connected
                            && assistantStateFrameCount.get() == framesBefore
                            && "listening".equals(assistantState)) {
                        revertVoiceTurnHint(preHitState);
                    }
                }
            }, Math.max(0L, delayMs));
        }

        @Override
        public void revertVoiceTurnHint(String preHitState) {
            assistantState = (preHitState != null && !preHitState.isEmpty()) ? preHitState : "idle";
            if (hardwareAdapter != null) {
                hardwareAdapter.onVoiceTurnFinished();
            }
            syncHardwareAndMedia();
            notifyUi();
        }

        @Override
        public void onHandled(KeywordHitHandler.Decision decision, LocalKwsEngine.KwsEvent hit) {
            // Diagnostics already logged in onKeywordDetected.
        }
    };
    /** Bumped on every Core assistant_state frame: whether Core ANSWERED a keyword (revert check). */
    private final java.util.concurrent.atomic.AtomicLong assistantStateFrameCount =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private volatile boolean pendingCoreRoomSync = false;
    private MediaSessionController mediaSessionController;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private ConnectivityManager.NetworkCallback networkCallback;

    private volatile boolean serviceRunning = false;
    private volatile boolean uiForeground = false;
    private volatile boolean fromBootRestricted = false;
    private volatile boolean micFgsGranted = false;
    private volatile boolean captureStartedWhileBootRestricted = false;
    private volatile boolean desiredMuted = false;
    private volatile boolean hasAecDiagLog = false;
    private volatile long lastAecDiagLogMonoMs = 0L;
    private volatile boolean hasAecEchoHealth = false;
    private volatile long lastAecEchoHealthMonoMs = 0L;

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }
    private final AtomicBoolean intentionalReconnect = new AtomicBoolean(false);
    // Dedicated lock guarding all transcriptEpoch, lastRawServerTranscript, localManageTranscripts,
    // localVoiceTurns, manageOnlySessionIds, and coreSnapshot transcript commits atomically (P1-1).
    private final Object transcriptSyncLock = new Object();
    private final TranscriptStateStore transcriptState = new TranscriptStateStore(transcriptSyncLock);
    private Thread connectionThread;
    private Thread apiPollThread;
    private final Object apiPollWakeLock = new Object();
    private boolean apiPollWakeRequested = false;
    private volatile Socket activeSocket;
    private volatile TwoTierOutboundTransport activeTxTransport;
    private volatile NorthboundSession activeSession;
    private volatile UiTelemetryListener uiListener;
    private volatile AudioEngine.EnergyListener uiEnergyListener;
    private volatile FloatingPetController floatingPetController;
    private volatile boolean floatingPetDismissedViaOverlay = false;
    private volatile String lastNotificationStatusText = "Connecting to Home Mate Core...";
    private final Object floatingPetTelemetryLock = new Object();
    private boolean floatingPetBubbleSeeded = false;
    private volatile String lastFloatingPetBubbleKey = "";
    private volatile long lastFloatingPetVoiceActiveWallMs = 0L;
    private volatile boolean hasFloatingPetVoiceActiveMono = false;
    private volatile long lastFloatingPetVoiceActiveMonoNs = 0L;
    private String lastFloatingPetAssistantState = "idle";
    private boolean hasFloatingPetBgRefreshMono = false;
    private long lastFloatingPetBgRefreshMonoNs = 0L;

    // Live telemetry
    private volatile String connectionStatus = "Connecting...";
    private volatile boolean connected = false;
    private volatile boolean voiceAuthRequired = false;
    private volatile boolean apiAuthRequired = false;
    private volatile String assistantState = "idle";
    private volatile double lastRmsDbfs = -72.0;
    private volatile double lastNoiseFloorDbfs = -58.0;
    private volatile double lastSnrDb = 0.0;
    private volatile long blocksSent = 0;
    private volatile boolean hasAudioUiNotify = false;
    private volatile long lastAudioUiNotifyMonoMs = 0L;
    public static final class PendingConfirmation {
        public final String host;
        public final int webPort;
        public final String actionId;
        public final String summary;
        public final String tool;
        public final String expectedState;
        public final long expectedRevision;

        public PendingConfirmation(
                String host,
                int webPort,
                String actionId,
                String summary,
                String tool,
                String expectedState,
                long expectedRevision) {
            this.host = host != null ? host : "";
            this.webPort = webPort;
            this.actionId = actionId != null ? actionId : "";
            this.summary = summary != null ? summary : "";
            this.tool = tool != null ? tool : "";
            this.expectedState = (expectedState != null && !expectedState.isEmpty()) ? expectedState : "pending";
            this.expectedRevision = Math.max(0L, expectedRevision);
        }
    }

    private volatile PendingConfirmation pendingConfirmation = null;

    public PendingConfirmation getPendingConfirmation() {
        return pendingConfirmation;
    }

    public void dismissPendingConfirmation(String actionId) {
        PendingConfirmation cur = pendingConfirmation;
        if (cur != null && (actionId == null || actionId.equals(cur.actionId))) {
            pendingConfirmation = null;
        }
    }

    public void decidePendingConfirmationAsync(
            final PendingConfirmation req,
            final boolean approve,
            final ActionResultCallback callback) {
        if (req == null || req.actionId.isEmpty()) {
            if (callback != null) {
                callback.onActionDone(false, false);
            }
            return;
        }
        final long confCoreEpoch = transcriptState.getCoreSwitchEpoch();
        final long confTranscriptEpoch = transcriptState.getTranscriptEpoch();
        final boolean manageOnly = config.isManageOnly();
        dismissPendingConfirmation(req.actionId);
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String token = config.getBearerTokenForHost(req.host);
                String expectedCoreId = config.getCoreIdForHost(req.host);
                CoreApiClient.ActionOutcome outcome = CoreApiClient.decideConfirmationWithResult(
                        req.host, req.webPort, req.actionId,
                        req.expectedState, req.expectedRevision,
                        approve, token, expectedCoreId);
                boolean ok = outcome.ok;
                if (outcome.authRequired) {
                    noteApiAuthFailure(req.host, true, confCoreEpoch, false);
                }
                String lang = config.getLanguage();
                String feedbackKey = ok
                        ? (approve ? "confirm_action_approved" : "confirm_action_denied")
                        : (approve ? "confirm_action_approve_failed" : "confirm_action_deny_failed");
                transcriptState.appendLocalManageChatEntry(
                        req.host,
                        "assistant",
                        I18n.t(lang, feedbackKey),
                        confCoreEpoch,
                        confTranscriptEpoch,
                        manageOnly);
                notifyUi();
                refreshCoreSnapshotNow();
                if (callback != null) {
                    callback.onActionDone(ok, outcome.authRequired);
                }
            }
        });
    }

    private volatile String lastTransientError = null;
    private final String processBootId = "android-boot-" + System.currentTimeMillis();
    private volatile List<CoreDiscovery.DiscoveredCore> lastDiscoveredCores = java.util.Collections.emptyList();
    private volatile boolean hasAutoScan = false;
    private volatile long lastAutoScanMonoNs = 0L;
    private final AtomicBoolean lanScanInFlight = new AtomicBoolean(false);
    private final Deque<String> protocolLogs = new ArrayDeque<String>(MAX_LOG_LINES);

    @Override
    public void onCreate() {
        super.onCreate();
        config = new GatewayConfig(this);
        desiredMuted = config.isDesiredMuted();
        acquireWakeLock();

        // OTA self-install (loopback-adbd lane): construction advertises ota_self_install on the
        // next Hello. Startup sweep of BOTH storage roots runs on the hm-ota worker thread and
        // resolves any ota.inflight marker left by a previous process BEFORE files are touched.
        File otaPrimaryRoot = OtaStorage.resolveDownloadRoot(getExternalCacheDir(), getCacheDir());
        otaManager = new OtaUpgradeManager(
                otaPrimaryRoot,
                new File(OtaStorage.STAGE_ROOT_PATH),
                new OtaUpgradeManager.EventSink() {
                    @Override
                    public void onOtaProgress(String stage, Long percent, String error, Long versionCode) {
                        NorthboundSession s = activeSession;
                        if (s == null) {
                            return;
                        }
                        try {
                            s.sendOtaProgress(stage, percent, error, versionCode);
                        } catch (IOException ignored) {
                            // Session dropping mid-OTA: Core re-syncs from the reconnect.
                        }
                    }
                },
                new OtaUpgradeManager.ShellRunner() {
                    @Override
                    public String runShell(String command) throws IOException {
                        // LoopbackAdbShell hard-refuses any target other than 127.0.0.1:5555.
                        return LoopbackAdbShell.runShell(command);
                    }
                },
                new OtaUpgradeManager.StagePusher() {
                    @Override
                    public void pushFile(File localFile, String remotePath, int mode) throws IOException {
                        // LoopbackAdbShell hard-refuses any target other than 127.0.0.1:5555.
                        LoopbackAdbShell.syncPush(localFile, remotePath, mode);
                    }
                },
                new OtaUpgradeManager.DiagnosticLog() {
                    @Override
                    public void log(String line) {
                        appendLog("OTA", line);
                    }
                });
        otaManager.onServiceStarted();

        sntpClockSync = new SntpClockSync(new SntpClockSync.DiagnosticLog() {
            @Override
            public void log(String line) {
                appendLog("SNTP", line);
            }
        });
        sntpClockSync.start();

        mediaSessionController = new MediaSessionController(this, new MediaSessionController.MediaActionListener() {
            @Override
            public void onMediaPlayPause(boolean currentlyPlaying) {
                triggerMediaCommand(currentlyPlaying ? "暂停播放" : "继续播放");
            }

            @Override
            public void onMediaNext() {
                triggerMediaCommand("下一首");
            }

            @Override
            public void onMediaPrevious() {
                triggerMediaCommand("上一首");
            }

            @Override
            public void onMediaStop() {
                triggerManualRetreat(null);
            }
        });
        // Defer startInForeground() to onStartCommand() / onBind() so Android 14 boot-restricted
        // intents can set `fromBootRestricted` before requesting FOREGROUND_SERVICE_TYPE_MICROPHONE.

        // Prepare KWS workspace on background hm-kws-engine thread (never blocks Main thread)
        File kwsWorkDir = KwsAssetInstaller.getKwsWorkDir(this);
        String nativeDirPath = getApplicationInfo().nativeLibraryDir;
        File nativeDir = nativeDirPath != null ? new File(nativeDirPath) : null;

        kwsEngine = new LocalKwsEngine(kwsWorkDir, nativeDir, config.getDeviceId(), new LocalKwsEngine.EventListener() {
            @Override
            public void onKwsReady(double threshold, double score, String loadedHash) {
                appendLog("KWS", String.format(Locale.US, "engine=%s ready (thr=%.2f score=%.2f hash=%s)",
                        kwsEngine.getActiveEngineMode(), threshold, score,
                        loadedHash != null ? loadedHash : ""));
                NorthboundSession s = activeSession;
                if (s != null) {
                    s.setLocalOfflineKwsReady(true);
                    if (connected) {
                        try {
                            s.sendKwsReport("running", String.format(Locale.US,
                                    "%s ready (threshold=%.2f score=%.2f)",
                                    kwsEngine.getActiveEngineMode(), threshold, score), loadedHash);
                        } catch (IOException ignored) {
                        }
                    }
                }
                final CoreApiClient.CoreSnapshot snapNow = transcriptState.getSnapshot();
                if (connected && snapNow != null && snapNow.reflexTable != null) {
                    sendAsync(new Runnable() {
                        @Override
                        public void run() {
                            syncReflexTableFromSnapshot(snapNow);
                        }
                    });
                }
                notifyUi();
            }

            @Override
            public void onKeywordDetected(final LocalKwsEngine.KwsEvent hit, final boolean isRetreatWord) {
                final long now = monotonicMs();
                final homes.mymate.gateway.protocol.SoftwareAecFilter.AecTelemetry aecSnap =
                        audioEngine.getActiveAecTelemetry();
                final boolean anyPlayAtHit = audioEngine.hasActiveAnyPlayback();
                final String kwsDiag = String.format(Locale.US,
                        "hit=%s retreat=%s playing=%s lag=%dms %s",
                        hit.keyword, isRetreatWord ? "1" : "0", anyPlayAtHit ? "1" : "0",
                        hit.lagMs, aecSnap.formatCompact());
                appendLog("KWS", kwsDiag);
                android.util.Log.i("HomeMateGateway", "KWS " + kwsDiag);

                // Per-class keyword handling (issue #40, contract v0.33). 2.5.1 treated every
                // non-retreat hit as a wake: it set itself "listening", paused the stock
                // Bluetooth player and flushed the preroll even for a direct command word
                // Core executes without any state change. KeywordHitHandler decides from the
                // deployed intents map + the retreat guard's evidence; the Host below only
                // executes the decision.
                final boolean voiceLiveAtHit = audioEngine.hasActiveVoicePlayback();
                final boolean mediaLiveAtHit = audioEngine.hasActiveMediaPlayback();
                final homes.mymate.gateway.protocol.RetreatGuard.Evidence evidence =
                        retreatGuard.evaluate(voiceLiveAtHit, mediaLiveAtHit, now);
                NorthboundSession sAtHit = activeSession;
                final Map<String, String> intents = sAtHit != null ? sAtHit.getKwsIntents() : null;
                final boolean echoHealthyAtHit = sAtHit != null
                        && "healthy".equalsIgnoreCase(sAtHit.currentEchoHealth());
                final KeywordHitHandler.Decision decision = KeywordHitHandler.decide(
                        hit, intents, isRetreatWord, connected, echoHealthyAtHit, evidence, lastRmsDbfs);
                appendLog("KWS", KeywordHitHandler.describe(decision, hit));
                KeywordHitHandler.apply(decision, hit, keywordHitHost);
            }

            @Override
            public void onVadSpeechChanged(boolean speech) {
                // Local VAD hint handled inside LocalKwsEngine; UI orb reacts directly to live PCM RMS.
            }

            @Override
            public void onKwsStateChanged(String state, String detail) {
                appendLog("KWS", state + ": " + detail);
                NorthboundSession s = activeSession;
                if (s != null) {
                    s.setLocalOfflineKwsReady(kwsEngine != null && kwsEngine.isProcessReady());
                    // onKwsReady already emits the authoritative "running" kws_report; avoid duplicate reports
                    if (!"running".equalsIgnoreCase(state) && connected) {
                        try {
                            s.sendKwsReport(state, detail);
                        } catch (IOException ignored) {
                        }
                    }
                }
                notifyUi();
            }
        });
        kwsEngine.setAssetPreparer(new LocalKwsEngine.AssetPreparer() {
            @Override
            public void prepareWorkspace() {
                KwsAssetInstaller.prepareKwsWorkspace(GatewayService.this, kwsEngine);
                // Gateway Silero VAD loads on this same background thread (never capture/UI).
                // Until published, every block carries no decision and Core falls back to its
                // own energy endpointing = today's behaviour.
                initGatewayVadEngine();
            }
        });
        kwsEngine.setSensitivity(config.getKwsThreshold(), config.getKwsScore());
        // Gateway Silero VAD: engine object exists from boot (decisions null until the model is
        // published on the KWS preparer thread); mode comes from the explicit switch.
        vadEngine = new LocalVadEngine();
        vadEngine.setMode(LocalVadEngine.Mode.fromId(config.getGatewayVadMode(), LocalVadEngine.DEFAULT_MODE));
        kwsEngine.start();

        audioEngine = new AudioEngine(this, new AudioEngine.CaptureCallback() {
            @Override
            public void onAudioBlockCaptured(byte[] pcm16leBytes, byte[] kwsPcm16leBytes, double rmsDbfs, double noiseFloorDbfs, double snrDb, boolean aecActive) {
                lastRmsDbfs = rmsDbfs;
                lastNoiseFloorDbfs = noiseFloorDbfs;
                lastSnrDb = snrDb;

                TwoTierOutboundTransport tx = activeTxTransport;
                if (tx != null) {
                    tx.checkWriteStall();
                }

                // Mute privacy gate: never process KWS, barge-in, or uplink audio while muted
                if (isMuted()) {
                    long nowMuted = monotonicMs();
                    if (!hasAudioUiNotify || (nowMuted - lastAudioUiNotifyMonoMs) >= 300L) {
                        lastAudioUiNotifyMonoMs = nowMuted;
                        hasAudioUiNotify = true;
                        notifyUi();
                    }
                    return;
                }

                long nowMs = monotonicMs();
                if (kwsEngine != null) {
                    byte[] kwsInput = (kwsPcm16leBytes != null) ? kwsPcm16leBytes : pcm16leBytes;
                    kwsEngine.feedPcmBlock(kwsInput, nowMs, snrDb < 5.0);
                }

                NorthboundSession session = activeSession;
                if (session != null) {
                    boolean prevAec = session.isAecActive();
                    session.setAecActive(aecActive);
                    session.setAecTailMs(aecActive ? 160 : 0);
                    if (prevAec != aecActive && connected && session.isHelloAckReceived()) {
                        try {
                            session.sendEchoHealth(session.currentEchoHealth(), 0L, session.currentEchoHealthReason());
                        } catch (IOException ignored) {
                        }
                    }
                }
                boolean anyPlayback = audioEngine.hasActiveVoicePlayback() || audioEngine.hasActiveMediaPlayback();
                if (anyPlayback && (!hasAecDiagLog || (nowMs - lastAecDiagLogMonoMs) >= 2000L)) {
                    lastAecDiagLogMonoMs = nowMs;
                    hasAecDiagLog = true;
                    homes.mymate.gateway.protocol.SoftwareAecFilter.AecTelemetry snap =
                            audioEngine.getActiveAecTelemetry();
                    String diagLine = snap.formatCompact();
                    appendLog("AEC", diagLine);
                    android.util.Log.i("HomeMateGateway", "AEC " + diagLine);
                    if (session != null && connected && session.isHelloAckReceived()
                            && (!hasAecEchoHealth || (nowMs - lastAecEchoHealthMonoMs) >= 5000L)) {
                        lastAecEchoHealthMonoMs = nowMs;
                        hasAecEchoHealth = true;
                        try {
                            String eh = session.currentEchoHealth();
                            String er = session.currentEchoHealthReason() + ";" + snap.formatEchoHealthSuffix();
                            session.sendEchoHealth(eh, 0L, er);
                        } catch (IOException ignored) {
                        }
                    }
                }
                CoreApiClient.CoreSnapshot snapNow = transcriptState.getSnapshot();
                String activeDuplex = session != null ? session.getDuplexMode() : "half";
                boolean coreBargeIn = snapNow != null && snapNow.bargeIn;
                boolean bargeInUplinkAllowed = session != null
                        && DeviceRoutingPolicy.shouldAllowBargeInUplink(activeDuplex, anyPlayback);
                boolean acousticBargeInAllowed = session != null
                        && DeviceRoutingPolicy.shouldAllowAcousticBargeIn(activeDuplex, coreBargeIn, anyPlayback);
                boolean aecRefLocked = audioEngine.isHardwareAecEnabled()
                        || (audioEngine.isSoftwareAecEnabled() && audioEngine.getSoftwareAecErleDb() > 0.5)
                        || (audioEngine.getKwsPlaybackAecErleDb() > 2.0);

                // Gateway Silero VAD (issue #40): the decision is computed for THIS block BEFORE
                // the uplink gate, so a block buffered in the preroll ring carries its own
                // verdict when flushed after a KWS trigger. Default mode TRIGGERED runs the
                // model only while the uplink is actually open (idle CPU unchanged, and no
                // scorerLock contention against flushPrerollInternal's bounded backfill).
                Boolean vadDecision = null;
                LocalVadEngine vad = vadEngine;
                if (vad != null && vad.isReady()) {
                    boolean inferenceWanted = session == null
                            || session.isUplinkAudioOpen(bargeInUplinkAllowed, nowMs);
                    vadDecision = vad.processBlock(pcm16leBytes, nowMs, inferenceWanted);
                }

                // Retreat self-hear evidence ring (issue #40): per-block mic/reference evidence
                // over the phrase window. `cleanedDb` is a level only when a MEASURED and LOCKED
                // canceller is active (mirrors the Linux two-veto rule's trust condition).
                homes.mymate.gateway.protocol.SoftwareAecFilter.AecTelemetry guardSnap =
                        audioEngine.getActiveAecTelemetry();
                double cleanedDb = RetreatGuard.isEchoPathMeasuredLocked(guardSnap.delayLocked, guardSnap.erleDb)
                        ? guardSnap.postAecRmsDbfs
                        : Double.NaN;
                retreatGuard.onCaptureBlock(
                        rmsDbfs,
                        cleanedDb,
                        acousticGuard.currentRefDbfs(),
                        noiseFloorDbfs,
                        anyPlayback,
                        acousticGuard.isReferenceFresh(nowMs),
                        nowMs);

                final AcousticGuard.BargeInFact bargeFact = acousticGuard.pushCaptureBlockAndCheckBargeIn(
                        pcm16leBytes, rmsDbfs, noiseFloorDbfs, acousticBargeInAllowed, aecRefLocked, nowMs);

                Boolean echoGated = "full".equalsIgnoreCase(activeDuplex)
                        ? Boolean.valueOf(acousticGuard.evaluateDuplexEchoGate(
                                rmsDbfs, noiseFloorDbfs, anyPlayback, aecRefLocked, nowMs))
                        : null;

                if (session != null && connected && session.isHelloAckReceived()) {
                    try {
                        if (session.sendAudioChunkWithGate(
                                pcm16leBytes, rmsDbfs, noiseFloorDbfs, bargeInUplinkAllowed, nowMs, echoGated, vadDecision)) {
                            blocksSent++;
                        }
                        if (bargeFact != null) {
                            session.sendBargeInAndStoppedLocally(bargeFact, false, 8L);
                            appendLog("BARGE", String.format(Locale.US,
                                    "barge_in (energy=%.1f ref=%.1f res=%.1fdB)",
                                    bargeFact.energyDb, bargeFact.refDb, bargeFact.residualDb));
                        }
                    } catch (IOException ignored) {
                    }
                }
                if (!hasAudioUiNotify || (nowMs - lastAudioUiNotifyMonoMs) >= 250L) {
                    lastAudioUiNotifyMonoMs = nowMs;
                    hasAudioUiNotify = true;
                    notifyUi();
                }
            }

            @Override
            public void onPlaybackFirstChunk(final String taskId) {
                NorthboundSession s = activeSession;
                if (s != null && connected) {
                    try {
                        s.sendPlayStreaming(taskId);
                    } catch (IOException ignored) {
                    }
                }
            }

            @Override
            public void onPlaybackReferenceChunk(byte[] pcm16leBytes, double effectiveLinearGain, long nowMs) {
                acousticGuard.onPlaybackReferenceChunk(pcm16leBytes, effectiveLinearGain, nowMs);
            }

            @Override
            public void onPlaybackActiveChanged(boolean anyActive) {
                acousticGuard.setPlaybackActive(anyActive);
                if (!anyActive && hardwareAdapter != null) {
                    hardwareAdapter.onPlaybackStopped();
                }
                syncHardwareAndMedia();
            }

            @Override
            public void onPlaybackSuperseded(String supersededTaskId) {
                NorthboundSession s = activeSession;
                if (s != null && connected) {
                    try {
                        s.sendPlaySuperseded(supersededTaskId);
                    } catch (IOException ignored) {
                    }
                }
            }

            @Override
            public void onPlaybackFinished(String taskId, long playedMs, String progressBasis) {
                syncHardwareAndMedia();
                NorthboundSession session = activeSession;
                if (session != null && connected) {
                    try {
                        session.sendPlayFinished(taskId, playedMs, progressBasis);
                    } catch (IOException ignored) {
                    }
                }
            }

            @Override
            public void onPlaybackFailed(String taskId, String detail) {
                if (!audioEngine.hasActiveVoicePlayback() && !audioEngine.hasActiveMediaPlayback()) {
                    acousticGuard.onPlaybackStopped();
                    if ("speaking".equalsIgnoreCase(assistantState) || "music".equalsIgnoreCase(assistantState)) {
                        assistantState = "idle";
                    }
                }
                syncHardwareAndMedia();
                NorthboundSession session = activeSession;
                if (session != null && connected) {
                    try {
                        session.sendPlayFailed(taskId, detail);
                    } catch (IOException ignored) {
                    }
                }
                notifyUi();
            }

            @Override
            public void onAudioFocusGained() {
                ensureCaptureRunningIfPermitted();
            }

            @Override
            public void onAudioFocusLostMedia(
                    final List<String> stoppedTaskIds,
                    final List<NorthboundSession.StopPlaybackResult> stopResults) {
                appendLog("AUDIO", "AUDIOFOCUS_LOSS: paused " + stoppedTaskIds.size() + " media stream(s) cleanly");
                syncHardwareAndMedia();
                notifyUi();
                sendAsync(new Runnable() {
                    @Override
                    public void run() {
                        NorthboundSession session = activeSession;
                        if (session != null && connected) {
                            try {
                                session.sendAudioFocusLostMediaPause(stoppedTaskIds, stopResults);
                            } catch (IOException e) {
                                appendLog("ERR", "sendAudioFocusLostMediaPause failed: " + e.getMessage());
                            }
                        }
                    }
                });
            }

            @Override
            public void onAudioError(String stage, String message) {
                appendLog("AUDIO", stage + ": " + message);
                notifyUi();
            }
        });

        hardwareAdapter = HardwareAdapter.Factory.createAndAttach(
                this,
                config.isR1HookEnabled(),
                new HardwareAdapter.ActionCallback() {
                    @Override
                    public void onHardwareInterruptOrWake() {
                        if (audioEngine.hasActiveAnyPlayback()) {
                            List<String> flushed = audioEngine.stopAndFlush();
                            acousticGuard.onPlaybackStopped();
                            if (hardwareAdapter != null) {
                                hardwareAdapter.onPlaybackStopped();
                            }
                            assistantState = "idle";
                            syncHardwareAndMedia();
                            notifyUi();
                            final List<String> flushedCopy = flushed;
                            sendAsync(new Runnable() {
                                @Override
                                public void run() {
                                    NorthboundSession s = activeSession;
                                    if (s != null && connected) {
                                        try {
                                            s.sendRetreat("top_button", 1L, flushedCopy, 0L, 0L, lastRmsDbfs);
                                        } catch (IOException ignored) {
                                        }
                                    }
                                }
                            });
                        } else {
                            triggerManualWake("你好小瑞");
                        }
                    }

                    @Override
                    public void onHardwareAmbientLightToggled(boolean enabled) {
                        config.setR1AmbientLightEnabled(enabled);
                        appendLog("R1", "Top button toggled ambient light=" + enabled);
                        notifyUi();
                    }

                    @Override
                    public void onHardwareExternalMediaToggled(boolean enabled) {
                        config.setR1ExternalStandbyEnabled(enabled);
                        appendLog("R1", "Top button toggled external media standby=" + enabled);
                        reportBluetoothStateAsync("button", null, true);
                        notifyUi();
                    }

                    @Override
                    public void onHardwareToggleMicMute() {
                        toggleMute();
                    }

                    @Override
                    public void onHardwareStatusChanged() {
                        if (btHardwareReportSuppressDepth.get() == 0) {
                            reportBluetoothStateAsync("hardware", null, false);
                        }
                        notifyUi();
                    }
                },
                config.isR1AmbientLightEnabled(),
                config.isR1AudioReactiveEnabled(),
                config.isR1StockSoundEffectEnabled(),
                config.getR1AmbientLuma(),
                config.getR1AmbientChroma(),
                config.getR1AmbientColorRgb(),
                config.getR1EqPresetId(),
                config.isR1ExternalStandbyEnabled());
        applyDeviceAcousticAndPlaybackProfile();

        audioEngine.setEnergyListener(new AudioEngine.EnergyListener() {
            @Override
            public void onLiveAudioEnergy(double rmsDbfs, double bassDbfs, boolean isMusic) {
                AudioEngine.EnergyListener uiEl = uiEnergyListener;
                if (uiEl != null) {
                    uiEl.onLiveAudioEnergy(rmsDbfs, bassDbfs, isMusic);
                }
                FloatingPetController pet = floatingPetController;
                if (pet != null && pet.isAttached()) {
                    pet.onLiveAudioEnergy(rmsDbfs, bassDbfs, isMusic);
                }
                HardwareAdapter hw = hardwareAdapter;
                if (hw != null && hw.isSpecializedHardwareDetected()) {
                    hw.onLiveAudioEnergy(rmsDbfs, bassDbfs, isMusic);
                }
            }
        });

        registerNetworkCallback();
        // P1-4: Defer startGatewayLoop() (and AudioRecord creation) until onStartCommand() / onBind()
        // inspects EXTRA_FROM_BOOT and establishes the true FGS type (avoiding silenced boot AudioRecord).
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean prevMicFgs = micFgsGranted;
        boolean requestedFromBoot = intent != null && intent.getBooleanExtra(EXTRA_FROM_BOOT, false);
        if (requestedFromBoot) {
            if (!serviceRunning && !micFgsGranted) {
                fromBootRestricted = (Build.VERSION.SDK_INT >= 30);
            }
        } else {
            fromBootRestricted = false;
        }
        startInForeground();
        if (!serviceRunning) {
            startGatewayLoop();
        } else {
            syncCaptureWithFgsState(prevMicFgs);
        }
        if (intent != null && ACTION_SUMMON_FLOATING_PET.equals(intent.getAction())) {
            restoreFloatingPetFromNotification();
        } else {
            syncFloatingPetState();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        boolean prevMicFgs = micFgsGranted;
        fromBootRestricted = false;
        startInForeground();
        if (!serviceRunning) {
            startGatewayLoop();
        } else {
            syncCaptureWithFgsState(prevMicFgs);
        }
        syncFloatingPetState();
        return binder;
    }

    @Override
    public void onRebind(Intent intent) {
        super.onRebind(intent);
        boolean prevMicFgs = micFgsGranted;
        fromBootRestricted = false;
        startInForeground();
        if (!serviceRunning) {
            startGatewayLoop();
        } else {
            syncCaptureWithFgsState(prevMicFgs);
        }
        syncFloatingPetState();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        FloatingPetController pet = floatingPetController;
        if (pet != null) {
            pet.onConfigurationChanged(newConfig);
        }
    }

    @Override
    public void onDestroy() {
        if (floatingPetController != null) {
            floatingPetController.destroy();
            floatingPetController = null;
        }
        // OTA self-install: cancel + drop the manager so the hm-ota worker stops promptly
        // (poll loops exit, the download aborts between reads) and new ota_upgrade frames are
        // dropped (audit note N3). Kept .part/meta resume on a later retry; the next service
        // start runs the mandated sweep + marker resolution.
        OtaUpgradeManager stoppingOta = otaManager;
        otaManager = null;
        if (stoppingOta != null) {
            stoppingOta.cancel();
        }
        SntpClockSync stoppingSntp = sntpClockSync;
        sntpClockSync = null;
        if (stoppingSntp != null) {
            stoppingSntp.stop();
        }
        unregisterNetworkCallback();
        stopGatewayLoop();
        ioExecutor.shutdownNow();
        if (kwsEngine != null) {
            kwsEngine.stop();
        }
        if (hardwareAdapter != null) {
            hardwareAdapter.detach();
        }
        if (mediaSessionController != null) {
            mediaSessionController.release();
        }
        audioEngine.stopCapture();
        audioEngine.stopAndFlush();
        releaseWakeLock();
        super.onDestroy();
    }

    public void setUiTelemetryListener(UiTelemetryListener listener) {
        this.uiListener = listener;
        this.uiForeground = (listener != null);
        if (uiForeground) {
            wakeApiPollLoop();
            refreshCoreSnapshotNow();
        }
    }

    public void setLiveEnergyListener(AudioEngine.EnergyListener listener) {
        this.uiEnergyListener = listener;
    }

    public boolean isFullDuplexActive() {
        NorthboundSession s = activeSession;
        if (s != null) {
            return "full".equalsIgnoreCase(s.getDuplexMode());
        }
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        return snap != null && "full".equalsIgnoreCase(snap.duplexMode);
    }

    private boolean shouldAllowFloatingPetByDevice() {
        if (config == null) {
            return false;
        }
        boolean assetsOk = AssetPetSkinProvider.isPetFeatureAvailable(this);
        DeviceProfile dp = DeviceProfile.resolve(this, config.getDeviceProfileId(), isR1HardwareDetected());
        boolean allowed = PetConfigStore.shouldAllowFloatingPet(
                dp.effectiveFormFactor.id, config.isKioskHomeEnabled(), assetsOk);
        return allowed && FloatingPetController.canDrawOverlays(this);
    }

    private boolean shouldEnableFloatingPet() {
        return shouldAllowFloatingPetByDevice()
                && config != null
                && config.isFloatingPetEnabled();
    }

    public void syncFloatingPetState() {
        syncFloatingPetState(false);
    }

    public void syncFloatingPetState(boolean clearDismissedNotice) {
        if (!shouldEnableFloatingPet()) {
            boolean hadDismissedNotice = floatingPetDismissedViaOverlay;
            if (clearDismissedNotice || !shouldAllowFloatingPetByDevice()) {
                floatingPetDismissedViaOverlay = false;
            }
            if (floatingPetController != null) {
                floatingPetController.setEnabled(false);
            }
            resetFloatingPetBubbleBaseline();
            if (hadDismissedNotice && !floatingPetDismissedViaOverlay) {
                updateNotification(lastNotificationStatusText);
            }
            return;
        }

        boolean hadDismissedNotice = floatingPetDismissedViaOverlay;
        floatingPetDismissedViaOverlay = false;
        boolean wasEnabled = floatingPetController != null && floatingPetController.isEnabled();
        ensureFloatingPetControllerCreated();
        boolean seededNow = true;
        if (!wasEnabled) {
            seededNow = seedFloatingPetBubbleKeyFromSnapshot();
        }
        floatingPetController.setEnabled(true);
        pushFloatingPetTelemetry(true);
        if (hadDismissedNotice) {
            updateNotification(lastNotificationStatusText);
        }
        if (!wasEnabled && !seededNow) {
            refreshCoreSnapshotNow();
        }
    }

    public void notifyFloatingPetConfigChanged() {
        if (floatingPetController != null) {
            floatingPetController.onConfigChangedFromUi();
        }
    }

    public void restoreFloatingPetFromNotification() {
        if (!shouldAllowFloatingPetByDevice()) {
            syncFloatingPetState(true);
            return;
        }
        floatingPetDismissedViaOverlay = false;
        if (config != null && !config.isFloatingPetEnabled()) {
            config.setFloatingPetEnabled(true);
        }
        syncFloatingPetState(true);
        notifyUi();
        updateNotification(lastNotificationStatusText);
    }

    /** Phase-B hook: applies a Core {@code pet_event} directive to the floating pet overlay. */
    public void applyPetDirective(PetDirective directive) {
        FloatingPetController pet = floatingPetController;
        if (pet != null && pet.isAttached()) {
            pet.applyCoreDirective(directive);
        }
    }

    private synchronized void ensureFloatingPetControllerCreated() {
        if (floatingPetController != null) {
            return;
        }
        floatingPetController = new FloatingPetController(this, config, new FloatingPetController.HostCallback() {
            @Override
            public void onTapWakeHalfDuplex() {
                if (connected) {
                    triggerManualWake(resolvePreferredWakeKeyword());
                } else {
                    onOpenMainApp();
                }
            }

            @Override
            public void onSetFullDuplex(final boolean fullDuplex) {
                applyDeviceModeAsync(fullDuplex ? "full" : "half", null, null, null, new ModeApplyCallback() {
                    @Override
                    public void onModeApplied(final boolean ok, boolean authRequired) {
                        if (!ok) {
                            FloatingPetController pet = floatingPetController;
                            if (pet != null) {
                                pet.clearPendingDuplexChange();
                            }
                            pushFloatingPetTelemetry();
                        }
                        new Handler(Looper.getMainLooper()).post(new Runnable() {
                            @Override
                            public void run() {
                                String msg = ok
                                        ? I18n.t(config.getLanguage(), fullDuplex ? "pet_toast_full_on" : "pet_toast_full_off")
                                        : I18n.t(config.getLanguage(), "mode_save_failed");
                                Toast.makeText(GatewayService.this, msg, Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                });
            }

            @Override
            public void onToggleMute() {
                toggleMute();
            }

            @Override
            public void onOpenMainApp() {
                try {
                    Intent launch = new Intent(GatewayService.this, MainActivity.class);
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(launch);
                } catch (Throwable ignored) {
                }
            }

            @Override
            public void onTemporaryHideChanged(boolean hidden) {
                if (hidden) {
                    floatingPetDismissedViaOverlay = true;
                    if (config != null && config.isFloatingPetEnabled()) {
                        config.setFloatingPetEnabled(false);
                    }
                    resetFloatingPetBubbleBaseline();
                    notifyUi();
                } else {
                    floatingPetDismissedViaOverlay = false;
                }
                updateNotification(lastNotificationStatusText);
            }

            @Override
            public boolean isFullDuplexActive() {
                return GatewayService.this.isFullDuplexActive();
            }

            @Override
            public boolean isMuted() {
                return GatewayService.this.isMuted();
            }
        });
    }

    private static boolean isVoiceActiveAssistantState(String state) {
        if (state == null) {
            return false;
        }
        return "listening".equalsIgnoreCase(state)
                || "hearing".equalsIgnoreCase(state)
                || "thinking".equalsIgnoreCase(state)
                || "speaking".equalsIgnoreCase(state);
    }

    private static String buildFloatingPetBubbleKey(CoreApiClient.ChatEntry entry) {
        return entry.role + "|" + entry.tsMs + "|" + entry.text;
    }

    private void resetFloatingPetBubbleBaseline() {
        synchronized (floatingPetTelemetryLock) {
            floatingPetBubbleSeeded = false;
            lastFloatingPetBubbleKey = "";
            lastFloatingPetVoiceActiveWallMs = 0L;
            hasFloatingPetVoiceActiveMono = false;
            lastFloatingPetVoiceActiveMonoNs = 0L;
            lastFloatingPetAssistantState = "idle";
            hasFloatingPetBgRefreshMono = false;
            lastFloatingPetBgRefreshMonoNs = 0L;
        }
    }

    private boolean seedFloatingPetBubbleKeyFromSnapshot() {
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        if (snap == null || !snap.reachable) {
            return false;
        }
        String key = "";
        if (snap.transcript != null && !snap.transcript.isEmpty()) {
            CoreApiClient.ChatEntry last = snap.transcript.get(snap.transcript.size() - 1);
            if (last != null && last.text != null && !last.text.trim().isEmpty()) {
                key = buildFloatingPetBubbleKey(last);
            }
        }
        synchronized (floatingPetTelemetryLock) {
            floatingPetBubbleSeeded = true;
            lastFloatingPetBubbleKey = key;
        }
        return true;
    }

    private void pushFloatingPetTelemetry() {
        pushFloatingPetTelemetry(false);
    }

    private void pushFloatingPetTelemetry(boolean allowPendingEnable) {
        FloatingPetController pet = floatingPetController;
        if (pet == null || (!allowPendingEnable && !pet.isEnabled())) {
            return;
        }
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        boolean musicActive = isLocalMediaPlaying() || (snap != null && snap.musicActive);
        String st = assistantState != null ? assistantState : "idle";
        long wallNow = System.currentTimeMillis();
        long monoNowNs = System.nanoTime();
        boolean voiceActive = isVoiceActiveAssistantState(st);
        boolean shouldWakePoll = false;
        boolean shouldRefreshSnapshot = false;
        String bubbleTextToShow = null;

        synchronized (floatingPetTelemetryLock) {
            boolean wasVoiceActive = isVoiceActiveAssistantState(lastFloatingPetAssistantState);
            boolean stateChanged = !st.equalsIgnoreCase(lastFloatingPetAssistantState);
            lastFloatingPetAssistantState = st;

            if (voiceActive || wasVoiceActive) {
                lastFloatingPetVoiceActiveWallMs = wallNow;
                lastFloatingPetVoiceActiveMonoNs = monoNowNs;
                hasFloatingPetVoiceActiveMono = true;
            }

            if (!uiForeground && pet.isAttached() && config.isFloatingPetBubbleEnabled()) {
                boolean turnStarted = voiceActive && !wasVoiceActive;
                boolean turnEnded = wasVoiceActive && !voiceActive;
                if (turnStarted || turnEnded) {
                    shouldWakePoll = true;
                }
                if (stateChanged) {
                    boolean isSpeakingOrEnd = "speaking".equalsIgnoreCase(st) || turnEnded;
                    boolean isThinking = "thinking".equalsIgnoreCase(st);
                    long minIntervalNs = (isSpeakingOrEnd ? 150L : 500L) * 1_000_000L;
                    if ((isSpeakingOrEnd || isThinking)
                            && (!hasFloatingPetBgRefreshMono || (monoNowNs - lastFloatingPetBgRefreshMonoNs) >= minIntervalNs)) {
                        lastFloatingPetBgRefreshMonoNs = monoNowNs;
                        hasFloatingPetBgRefreshMono = true;
                        shouldRefreshSnapshot = true;
                    }
                }
            }

            // Forward newest assistant/user reply into the floating inward speech bubble
            if (snap != null && snap.reachable && config.isFloatingPetBubbleEnabled()) {
                if (snap.transcript == null || snap.transcript.isEmpty()) {
                    floatingPetBubbleSeeded = true;
                    lastFloatingPetBubbleKey = "";
                } else {
                    CoreApiClient.ChatEntry last = snap.transcript.get(snap.transcript.size() - 1);
                    if (last != null && last.text != null && !last.text.trim().isEmpty()) {
                        String key = buildFloatingPetBubbleKey(last);
                        if (!key.equals(lastFloatingPetBubbleKey)) {
                            boolean show = PetStateArbitrator.shouldShowTranscriptBubble(
                                    floatingPetBubbleSeeded, lastFloatingPetBubbleKey, key, last.role,
                                    last.tsMs, lastFloatingPetVoiceActiveWallMs, wallNow);
                            floatingPetBubbleSeeded = true;
                            lastFloatingPetBubbleKey = key;
                            if (show) {
                                bubbleTextToShow = last.text;
                            }
                        } else if (!floatingPetBubbleSeeded) {
                            floatingPetBubbleSeeded = true;
                        }
                    } else if (!floatingPetBubbleSeeded) {
                        floatingPetBubbleSeeded = true;
                    }
                }
            }
        }

        pet.onTelemetryUpdated(isAnyOnline(), isMuted(), st, musicActive, isFullDuplexActive());
        if (bubbleTextToShow != null) {
            pet.showTranscriptBubble(bubbleTextToShow);
        }
        if (shouldWakePoll) {
            wakeApiPollLoop();
        }
        if (shouldRefreshSnapshot) {
            refreshCoreSnapshotNow();
        }
    }

    private void wakeApiPollLoop() {
        synchronized (apiPollWakeLock) {
            apiPollWakeRequested = true;
            apiPollWakeLock.notifyAll();
        }
    }

    private boolean isFloatingPetBubblePollingNeeded() {
        FloatingPetController pet = floatingPetController;
        if (pet == null || !pet.isAttached() || !config.isFloatingPetBubbleEnabled()) {
            return false;
        }
        return hasFloatingPetVoiceActiveMono
                && (System.nanoTime() - lastFloatingPetVoiceActiveMonoNs) < 18_000_000_000L;
    }

    public boolean isConnected() { return connected; }
    public boolean isManageOnlyMode() { return config != null && config.isManageOnly(); }
    public boolean isAuthRequired() {
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        return voiceAuthRequired || apiAuthRequired || (snap != null && snap.authRequired);
    }
    public boolean isHttpManageOnline() {
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        return snap != null && snap.reachable && !snap.authRequired;
    }
    public boolean isAnyOnline() { return connected || (isManageOnlyMode() && isHttpManageOnline()); }
    public String consumeTransientError() {
        String err = lastTransientError;
        lastTransientError = null;
        return err;
    }
    public List<CoreDiscovery.DiscoveredCore> getLastDiscoveredCores() { return lastDiscoveredCores; }
    public String getAssistantState() { return assistantState; }
    public double getLastRmsDbfs() { return lastRmsDbfs; }
    public double getLastNoiseFloorDbfs() { return lastNoiseFloorDbfs; }
    public double getLastSnrDb() { return lastSnrDb; }
    public long getBlocksSent() { return blocksSent; }
    public CoreApiClient.CoreSnapshot getCoreSnapshot() { return transcriptState.getSnapshot(); }
    public String getKwsEngineMode() { return kwsEngine != null ? kwsEngine.getActiveEngineMode() : LocalKwsEngine.MODE_ASR_HYBRID; }
    public long getKwsDetectionCount() { return kwsEngine != null ? kwsEngine.getDetectionCount() : 0L; }
    public boolean isHardwareAecActive() { return audioEngine != null && audioEngine.isHardwareAecEnabled(); }
    public boolean isSoftwareAecActive() { return audioEngine != null && audioEngine.isSoftwareAecEnabled(); }
    public double getSoftwareAecErleDb() { return audioEngine != null ? audioEngine.getSoftwareAecErleDb() : 0.0; }
    public homes.mymate.gateway.protocol.SoftwareAecFilter.AecTelemetry getActiveAecTelemetry() {
        return audioEngine != null
                ? audioEngine.getActiveAecTelemetry()
                : new homes.mymate.gateway.protocol.SoftwareAecFilter.AecTelemetry(
                        0.0, 0, -1, false, "unlocked", 0.0, 0.0, -96.0, -96.0);
    }
    public boolean isLocalMediaPlaying() { return audioEngine != null && audioEngine.hasActiveMediaPlayback(); }
    public String getOutputRouteName() { return audioEngine != null ? audioEngine.getOutputRouteName() : "Speaker"; }
    public boolean isR1HardwareDetected() { return hardwareAdapter != null && hardwareAdapter.isSpecializedHardwareDetected(); }
    public String getHardwareAdapterName() { return hardwareAdapter != null ? hardwareAdapter.getAdapterName() : "Generic-Android"; }

    public boolean isR1AmbientLightEnabled() {
        return hardwareAdapter != null ? hardwareAdapter.isAmbientLightEnabled() : config.isR1AmbientLightEnabled();
    }

    public void setR1AmbientLightEnabled(boolean enabled) {
        config.setR1AmbientLightEnabled(enabled);
        if (hardwareAdapter != null) {
            hardwareAdapter.setAmbientLightEnabled(enabled);
        }
        appendLog("R1", "ambient_light=" + enabled);
        notifyUi();
    }

    public boolean isR1AudioReactiveLightEnabled() {
        return hardwareAdapter != null ? hardwareAdapter.isAudioReactiveLightEnabled() : config.isR1AudioReactiveEnabled();
    }

    public void setR1AudioReactiveLightEnabled(boolean enabled) {
        config.setR1AudioReactiveEnabled(enabled);
        if (hardwareAdapter != null) {
            hardwareAdapter.setAudioReactiveLightEnabled(enabled);
        }
        appendLog("R1", "audio_reactive_light=" + enabled);
        notifyUi();
    }

    public boolean isR1StockSoundEffectEnabled() {
        return hardwareAdapter != null ? hardwareAdapter.isStockSoundEffectEnabled() : config.isR1StockSoundEffectEnabled();
    }

    public void setR1StockSoundEffectEnabled(boolean enabled) {
        config.setR1StockSoundEffectEnabled(enabled);
        if (hardwareAdapter != null) {
            hardwareAdapter.setStockSoundEffectEnabled(enabled);
        }
        appendLog("R1", "stock_sound_effect=" + enabled);
        notifyUi();
    }

    public String getR1EqPresetId() {
        return hardwareAdapter != null ? hardwareAdapter.getEqPresetId() : config.getR1EqPresetId();
    }

    public void setR1EqPresetId(String presetId) {
        config.setR1EqPresetId(presetId);
        if (hardwareAdapter != null) {
            hardwareAdapter.setEqPresetId(presetId);
        }
        appendLog("R1", "eq_preset=" + config.getR1EqPresetId());
        notifyUi();
    }

    public boolean isR1ExternalMediaActive() {
        return hardwareAdapter != null && hardwareAdapter.isExternalMediaActive();
    }

    public String getR1ExternalMediaStatus() {
        return hardwareAdapter != null ? hardwareAdapter.getExternalMediaStatus() : "Unavailable";
    }

    public void setR1ExternalMediaEnabled(boolean enabled) {
        config.setR1ExternalStandbyEnabled(enabled);
        if (hardwareAdapter != null) {
            btHardwareReportSuppressDepth.incrementAndGet();
            try {
                hardwareAdapter.setBluetoothSinkEnabled(enabled);
            } finally {
                btHardwareReportSuppressDepth.decrementAndGet();
            }
        }
        appendLog("R1", "external_media(BT/DLNA/AirPlay)=" + enabled + " status=" + getR1ExternalMediaStatus());
        reportBluetoothStateAsync("local_ui", null, true);
        notifyUi();
    }

    private final java.util.concurrent.atomic.AtomicInteger btHardwareReportSuppressDepth =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile String lastReportedBtKey = "";

    private void reportBluetoothStateAsync(final String source, final String taskId, final boolean force) {
        final HardwareAdapter hw = hardwareAdapter;
        if (hw == null || !hw.supportsBluetoothSink()) {
            return;
        }
        final boolean enabled = hw.isBluetoothSinkEnabled();
        final boolean btConnected = hw.isBluetoothSinkConnected();
        final String peerName = hw.getBluetoothSinkPeerName();
        final boolean discoverable = hw.isBluetoothSinkDiscoverable();
        final String key = enabled + "|" + btConnected + "|" + peerName + "|" + discoverable;
        if (!force && taskId == null && key.equals(lastReportedBtKey)) {
            return;
        }
        lastReportedBtKey = key;
        sendAsync(new Runnable() {
            @Override
            public void run() {
                NorthboundSession s = activeSession;
                if (s != null && connected) {
                    try {
                        s.sendBluetoothState(enabled, btConnected, peerName, discoverable, source, taskId);
                    } catch (IOException ignored) {
                    }
                }
            }
        });
    }

    public void applyLocalProvisioning(homes.mymate.gateway.protocol.LocalProvisioningPolicy.ProvisionRequest req) {
        if (req == null || !req.valid) {
            return;
        }
        if (!req.language.isEmpty()) {
            config.setLanguage(req.language);
        }
        if (!req.profileId.isEmpty()) {
            config.setDeviceProfileId(req.profileId);
        }
        if (!req.deviceId.isEmpty() || !req.roomName.isEmpty()) {
            config.saveIdentity(
                    req.deviceId.isEmpty() ? config.getDeviceId() : req.deviceId,
                    req.roomName.isEmpty() ? config.getRoomName() : req.roomName);
        }
        if (req.r1AmbientLight != null) {
            setR1AmbientLightEnabled(req.r1AmbientLight.booleanValue());
        }
        if (req.r1AudioReactive != null) {
            setR1AudioReactiveLightEnabled(req.r1AudioReactive.booleanValue());
        }
        if (req.r1StockSoundEffect != null) {
            setR1StockSoundEffectEnabled(req.r1StockSoundEffect.booleanValue());
        }
        if (req.r1EqPreset != null && !req.r1EqPreset.isEmpty()) {
            setR1EqPresetId(req.r1EqPreset);
        }
        if (req.r1ExternalStandby != null) {
            setR1ExternalMediaEnabled(req.r1ExternalStandby.booleanValue());
        }
        if (req.gatewayVadEnabled != null || (req.gatewayVadMode != null && !req.gatewayVadMode.isEmpty())) {
            // A1 audit follow-up: the gateway_vad switch is externally flippable at provision time
            // (tools/provision_r1.py --gateway-vad / --gateway-vad-mode); shipped default stays on/triggered.
            if (req.gatewayVadEnabled != null) {
                config.setGatewayVadEnabled(req.gatewayVadEnabled.booleanValue());
            }
            if (req.gatewayVadMode != null && !req.gatewayVadMode.isEmpty()) {
                config.setGatewayVadMode(req.gatewayVadMode);
            }
            applyGatewayVadSettings();
        }
        String label = !req.roomName.isEmpty() ? ("Core (" + req.roomName + ")") : req.coreHost;
        config.upsertProfileAndSelect(label, req.coreHost, req.gatewayPort, req.webPort, req.bearerToken);
        if (!req.roomName.isEmpty()) {
            pendingCoreRoomSync = true;
        }
        appendLog("PROVISION", "Applied local provisioning host=" + req.coreHost
                + " gw=" + req.gatewayPort + " web=" + req.webPort
                + " room=" + config.getRoomName() + " dev=" + config.getDeviceId()
                + " vad_enabled=" + config.isGatewayVadEnabled()
                + " vad_mode=" + config.getGatewayVadMode());
        reloadConfigAndReconnect();
    }

    public void requestCoreRoomSync() {
        String r = config != null ? config.getRoomName() : "";
        if (r != null && !r.trim().isEmpty()) {
            pendingCoreRoomSync = true;
        }
    }

    private void syncRoomMetaToCoreIfPending() {
        if (!pendingCoreRoomSync) {
            return;
        }
        final String host = config.getCoreHost();
        final int webPort = config.getWebPort();
        final String devId = resolveEffectiveDeviceId();
        final String room = config.getRoomName();
        final String token = config.getBearerToken();
        final String expectedCoreId = config.getActiveCoreId();
        if (host == null || host.trim().isEmpty() || devId == null || devId.trim().isEmpty()
                || room == null || room.trim().isEmpty()) {
            pendingCoreRoomSync = false;
            return;
        }
        sendAsync(new Runnable() {
            @Override
            public void run() {
                CoreApiClient.ActionOutcome out = CoreApiClient.updateDeviceMetaWithResult(
                        host, webPort, devId, null, room.trim(), token, expectedCoreId);
                if (out.ok) {
                    pendingCoreRoomSync = false;
                    appendLog("PROVISION", "Synced room='" + room.trim()
                            + "' to Core /api/v0/device-meta/" + devId);
                    android.util.Log.i("HomeMateProvision", "Synced room='" + room.trim()
                            + "' to Core /api/v0/device-meta/" + devId);
                } else {
                    if (out.httpCode >= 400 && out.httpCode < 500) {
                        // Auth/validation rejection won't heal by itself; avoid retry spam until re-provisioned.
                        pendingCoreRoomSync = false;
                    }
                    appendLog("PROVISION", "Core device-meta room sync skipped/failed (HTTP "
                            + out.httpCode + "); set room in Core Web Console or supply Bearer token");
                    android.util.Log.w("HomeMateProvision", "Core device-meta room sync failed (HTTP "
                            + out.httpCode + ") for " + devId);
                }
            }
        });
    }

    private boolean canStartLiveMicCapture() {
        if (!hasRecordAudioPermission()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            return !fromBootRestricted && micFgsGranted;
        }
        return true;
    }

    private void syncCaptureWithFgsState(boolean prevMicFgsGranted) {
        if (audioEngine == null || !hasRecordAudioPermission()) {
            return;
        }
        if (!canStartLiveMicCapture()) {
            return;
        }
        if (captureStartedWhileBootRestricted || (!prevMicFgsGranted && audioEngine.isCaptureRunning())) {
            captureStartedWhileBootRestricted = false;
            appendLog("AUDIO", "FGS upgraded to MICROPHONE; recreating AudioRecord cleanly");
            audioEngine.restartCapture();
        } else {
            audioEngine.ensureCaptureRunning();
        }
    }

    public void ensureCaptureRunningIfPermitted() {
        if (audioEngine == null || !hasRecordAudioPermission()) {
            return;
        }
        boolean prevMicFgs = micFgsGranted;
        if (Build.VERSION.SDK_INT >= 30 && !fromBootRestricted && !micFgsGranted) {
            startInForeground();
        }
        syncCaptureWithFgsState(prevMicFgs);
    }

    private void noteApiAuthFailure(String host, boolean authFailed, long expectedEpoch, boolean emitTransientToast) {
        if (!authFailed) {
            return;
        }
        if (expectedEpoch >= 0L && transcriptState.getCoreSwitchEpoch() != expectedEpoch) {
            return;
        }
        if (host == null || config.activeProfileMatchesHost(host)) {
            apiAuthRequired = true;
            if (emitTransientToast) {
                lastTransientError = I18n.t(config.getLanguage(), "auth_action_required_toast");
            }
            appendLog("AUTH", "HTTP 401/403 from " + (host != null ? host : config.getCoreHost())
                    + " — pairing token required");
            notifyUi();
        }
    }

    public boolean isMuted() {
        NorthboundSession s = activeSession;
        return s != null ? s.isMuted() : desiredMuted;
    }

    public double getVolumeLinear() {
        if (audioEngine != null) {
            return audioEngine.getCurrentHardwareVolumeLinear();
        }
        NorthboundSession s = activeSession;
        return s != null ? s.getVolumeLinear() : 0.65;
    }

    public synchronized String getProtocolLogText() {
        StringBuilder sb = new StringBuilder();
        for (String line : protocolLogs) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private String resolveEffectiveDeviceId() {
        return DeviceRoutingPolicy.resolveEffectiveDeviceId(
                config.getDeviceId(),
                config.isManageOnly(),
                transcriptState.getSnapshot());
    }

    private void resetCoreSwitchState() {
        transcriptState.resetForCoreSwitch();
        resetFloatingPetBubbleBaseline();
        pendingConfirmation = null;
        resetReflexSyncFailureState();
        voiceAuthRequired = false;
        apiAuthRequired = false;
        assistantState = "idle";
    }

    private boolean isLowPowerOr32BitDevice() {
        boolean is32BitOnly = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                String[] abis64 = Build.SUPPORTED_64_BIT_ABIS;
                is32BitOnly = (abis64 == null || abis64.length == 0);
            } else {
                is32BitOnly = true;
            }
        } catch (Throwable ignored) {
            is32BitOnly = LocalKwsEngine.is32BitArmArchitecture();
        }
        return is32BitOnly || isR1HardwareDetected();
    }

    /**
     * Loads and publishes the gateway Silero VAD (issue {@code #40}). Runs on the KWS
     * asset-preparer thread. The pinned model is verified by SHA-256 before use; a mismatched or
     * missing model simply leaves VAD off (energy endpointing, today's behaviour) — never a
     * wrong model.
     */
    private void initGatewayVadEngine() {
        if (!config.isGatewayVadEnabled()) {
            appendLog("VAD", "disabled by switch (gateway_vad=false)");
            return;
        }
        LocalVadEngine vad = vadEngine;
        if (vad == null) {
            vad = new LocalVadEngine();
            vadEngine = vad;
        }
        vad.setMode(LocalVadEngine.Mode.fromId(config.getGatewayVadMode(), LocalVadEngine.DEFAULT_MODE));
        File modelFile = new File(KwsAssetInstaller.getKwsWorkDir(this), "model/" + LocalVadEngine.MODEL_FILE);
        if (!LocalVadEngine.isPinnedModel(modelFile)) {
            appendLog("VAD", String.format(Locale.US,
                    "model missing or sha256 mismatch (%s); energy VAD stays in use",
                    modelFile.getAbsolutePath()));
            return;
        }
        try {
            // Publish WITH the factory + model file (P1-3): benchmark() then measures on an
            // ISOLATED temporary scorer instead of perturbing this live capture scorer's state.
            LocalVadEngine.ScorerFactory scorerFactory = new LocalVadEngine.SherpaScorerFactory();
            vad.publish(scorerFactory.create(modelFile), scorerFactory, modelFile);
            gatewayVadReady = true;
            appendLog("VAD", String.format(Locale.US,
                    "silero vad published (mode=%s sha256=%s)",
                    vad.getMode().id, LocalVadEngine.MODEL_SHA256.substring(0, 12)));
            NorthboundSession s = activeSession;
            if (s != null) {
                s.setGatewayVadAdvertised(true);
                s.attachLocalVadEngine(vad);
            }
        } catch (Throwable t) {
            gatewayVadReady = false;
            appendLog("VAD", "native VAD unavailable: " + t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : ""));
        }
    }

    /** Pre-verification B hook: measured per-block VAD cost on THIS device (ms per call). */
    public long[] benchmarkGatewayVad(int blocks) {
        LocalVadEngine vad = vadEngine;
        return vad != null ? vad.benchmark(blocks, 2560) : null;
    }

    /**
     * Re-applies the {@code gateway_vad} switch + mode from config WITHOUT a service restart
     * (provisioning-flag flip). Off: the mode still follows config and the CURRENT session stops
     * advertising the capability immediately (a later reconnect keeps it off because
     * {@code gatewayVadReady} is cleared). On: the same gated init runs again — {@code publish()}
     * replaces any previous scorer, so this is idempotent for an already-published engine.
     */
    public void applyGatewayVadSettings() {
        LocalVadEngine vad = vadEngine;
        if (vad != null) {
            vad.setMode(LocalVadEngine.Mode.fromId(config.getGatewayVadMode(), LocalVadEngine.DEFAULT_MODE));
        }
        if (!config.isGatewayVadEnabled()) {
            gatewayVadReady = false;
            NorthboundSession s = activeSession;
            if (s != null) {
                s.setGatewayVadAdvertised(false);
            }
            appendLog("VAD", "switch off applied live (gateway_vad=false)");
            return;
        }
        initGatewayVadEngine();
    }

    /**
     * DEV-ONLY: starts the bounded (30 s) hardware AEC measurement tee (issue {@code #40} §8).
     * Owner-triggered via {@code tools/provision_r1.py --r1-control --aec-probe on}; results are
     * three WAVs + {@code meta.json} under the app's own external files dir for {@code adb pull}
     * and offline analysis with {@code tools/aec_erle.py}. Never runs on its own.
     */
    public synchronized boolean startAecProbe() {
        homes.mymate.gateway.protocol.AecCaptureTee tee = audioEngine != null ? audioEngine.getAecProbeTee() : null;
        if (tee != null && tee.isRunning()) {
            appendLog("AECPROBE", "already running since " + tee.startedAtMs());
            return false;
        }
        File dir = new File(getExternalFilesDir(null), "aec-probe");
        tee = new homes.mymate.gateway.protocol.AecCaptureTee(dir);
        audioEngine.attachAecProbe(tee);
        boolean started = tee.start();
        appendLog("AECPROBE", String.format(Locale.US,
                "start ok=%s dir=%s cap=%dms raw_err=%s",
                started, dir.getAbsolutePath(),
                homes.mymate.gateway.protocol.AecCaptureTee.CAPTURE_MS,
                tee.getRawInitError()));
        return started;
    }

    /** DEV-ONLY: stops a running AEC probe and finalizes the WAVs (idempotent). */
    public synchronized void stopAecProbe(String note) {
        if (audioEngine == null) {
            return;
        }
        homes.mymate.gateway.protocol.AecCaptureTee tee = audioEngine.getAecProbeTee();
        if (tee != null && tee.isRunning()) {
            tee.stop(note);
            appendLog("AECPROBE", "stopped (" + note + ") files="
                    + java.util.Arrays.toString(homes.mymate.gateway.protocol.AecCaptureTee.OUTPUT_FILES));
        }
    }

    private void applyDeviceAcousticAndPlaybackProfile() {
        DeviceProfile dp = DeviceProfile.resolve(this, config.getDeviceProfileId(), isR1HardwareDetected());
        boolean lowPower = isLowPowerOr32BitDevice() || dp.isHeadless;
        if (kwsEngine != null) {
            kwsEngine.setLowPowerDevice(lowPower);
            kwsEngine.setFarFieldSpeaker(dp.isHeadless || isR1HardwareDetected());
        }
        if (audioEngine != null) {
            boolean lanLowLatency = dp.isHeadless
                    && homes.mymate.gateway.protocol.MediaPlaybackBufferPolicy.isRfc1918OrLoopbackHost(config.getCoreHost());
            audioEngine.setLowLatencyLanPlayback(lanLowLatency);
        }
    }

    public void reloadConfigAndReconnect() {
        boolean prevMicFgs = micFgsGranted;
        fromBootRestricted = false;
        startInForeground();
        audioEngine.configure(config.isUseVoiceCommAec(), config.isSoftwareAecEnabled(), config.getUplinkGain());
        applyDeviceAcousticAndPlaybackProfile();
        if (kwsEngine != null) {
            kwsEngine.setSensitivity(config.getKwsThreshold(), config.getKwsScore());
        }
        syncCaptureWithFgsState(prevMicFgs);
        // Advance Core-switch epoch BEFORE resetting snapshot so in-flight HTTP polls for the
        // previous Core cannot overwrite the newly selected Core's snapshot or KWS reflex table.
        resetCoreSwitchState();
        CoreApiClient.clearVerifiedCoreIdentityCache();
        intentionalReconnect.set(true);
        closeActiveSocket();
        Thread ct = connectionThread;
        if (ct != null) {
            ct.interrupt();
        }
        refreshCoreSnapshotNow();
    }

    public void applyAcousticsOnly() {
        audioEngine.configure(config.isUseVoiceCommAec(), config.isSoftwareAecEnabled(), config.getUplinkGain());
        if (kwsEngine != null) {
            kwsEngine.setSensitivity(config.getKwsThreshold(), config.getKwsScore());
        }
        final NorthboundSession s = activeSession;
        if (s != null) {
            boolean prevAec = s.isAecActive();
            boolean aecOn = audioEngine.isHardwareAecEnabled() || config.isSoftwareAecEnabled();
            s.setAecActive(aecOn);
            s.setAecTailMs(aecOn ? 160 : 0);
            s.setKwsSensitivity(config.getKwsThreshold(), config.getKwsScore());
            if (prevAec != aecOn && connected && s.isHelloAckReceived()) {
                sendAsync(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            s.sendEchoHealth(s.currentEchoHealth(), 0L, s.currentEchoHealthReason());
                        } catch (IOException ignored) {
                        }
                    }
                });
            }
        }
        notifyUi();
    }

    private final Object reflexSyncLock = new Object();
    private volatile String lastFailedReflexSyncHash = "";
    private volatile boolean hasReflexRetryAfter = false;
    private volatile long lastFailedReflexRetryAfterNs = 0L;
    private volatile int reflexSyncFailureStreak = 0;

    private static boolean isTransientReflexSyncFailure(String detail) {
        if (detail == null) {
            return false;
        }
        return detail.contains("reload_timeout") || detail.contains("jni_reload_failed");
    }

    private void resetReflexSyncFailureState() {
        lastFailedReflexSyncHash = "";
        hasReflexRetryAfter = false;
        lastFailedReflexRetryAfterNs = 0L;
        reflexSyncFailureStreak = 0;
    }

    private void syncReflexTableFromSnapshot(CoreApiClient.CoreSnapshot snap) {
        if (!connected || snap == null || snap.reflexTable == null || kwsEngine == null) {
            return;
        }
        NorthboundSession liveSession = activeSession;
        if (liveSession != null && !liveSession.shouldAllowHttpReflexSync()) {
            return;
        }
        // Wait until workspace prep & initial JNI/sidecar load finish so we never race KwsAssetInstaller
        // on kw.txt.tmp, never validate against an empty validTokenSet, and never deploy on slim APKs.
        if (!kwsEngine.isProcessReady()) {
            return;
        }
        CoreApiClient.ReflexSyncTable table = snap.reflexTable;
        if (table.compiledKeywordsTxt.isEmpty() || table.hash.isEmpty()) {
            return;
        }
        synchronized (reflexSyncLock) {
            NorthboundSession lockedSession = activeSession;
            if (!connected || !kwsEngine.isProcessReady()
                    || (lockedSession != null && !lockedSession.shouldAllowHttpReflexSync())) {
                return;
            }
            String currentHash = kwsEngine.getCurrentKeywordsHash();
            if (table.hash.equals(currentHash)) {
                // On-disk kw.txt already matches Core, but in-memory retreatWordSet resets on app restart:
                // perform O(1) in-memory sync with zero disk I/O and zero JNI reload.
                kwsEngine.setRetreatWords(table.retreatWords);
                NorthboundSession s = activeSession;
                if (s != null) {
                    s.syncLocalKwsMetadata(currentHash, table.wakeWords, table.retreatWords);
                }
                resetReflexSyncFailureState();
                return;
            }
            if (table.hash.equals(lastFailedReflexSyncHash)) {
                if (!hasReflexRetryAfter || (System.nanoTime() - lastFailedReflexRetryAfterNs) < 0L) {
                    return;
                }
            }
            LocalKwsEngine.ValidationResult vr = kwsEngine.deployKeywords(
                    table.compiledKeywordsTxt,
                    table.retreatWords,
                    config.getKwsThreshold(),
                    config.getKwsScore());
            if (vr.valid) {
                resetReflexSyncFailureState();
                NorthboundSession s = activeSession;
                if (s != null) {
                    s.syncLocalKwsMetadata(kwsEngine.getCurrentKeywordsHash(), table.wakeWords, table.retreatWords);
                }
                appendLog("KWS", "Synced " + vr.keywordCount + " reflex word(s) from Core (hash=" + table.hash + ")");
            } else {
                lastFailedReflexSyncHash = table.hash;
                if (isTransientReflexSyncFailure(vr.detail)) {
                    int streak = Math.min(4, reflexSyncFailureStreak);
                    reflexSyncFailureStreak = streak + 1;
                    long backoffMs = 15_000L << streak; // 15s, 30s, 60s, 120s, 240s
                    lastFailedReflexRetryAfterNs = System.nanoTime() + backoffMs * 1_000_000L;
                    hasReflexRetryAfter = true;
                    appendLog("KWS", "Transient Core reflex sync error (" + vr.detail + "); retrying in " + (backoffMs / 1000L) + "s");
                } else {
                    hasReflexRetryAfter = false;
                    lastFailedReflexRetryAfterNs = 0L; // syntax/token error: wait until Core table hash changes
                    appendLog("KWS", "Skipped Core reflex sync (" + vr.detail + ")");
                }
            }
        }
    }

    public void refreshCoreSnapshotNow() {
        final long epoch = transcriptState.getCoreSwitchEpoch();
        final long tEpoch = transcriptState.getTranscriptEpoch();
        final String host = config.getCoreHost();
        final int webPort = config.getWebPort();
        final boolean manageOnly = config.isManageOnly();
        final String devId = resolveEffectiveDeviceId();
        final String token = config.getBearerToken();
        final String expectedCoreId = config.getActiveCoreId();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                CoreApiClient.CoreSnapshot snap = CoreApiClient.fetchSnapshot(
                        host, webPort, devId, token, true,
                        DeviceRoutingPolicy.allowSiblingMediaFallback(manageOnly),
                        expectedCoreId);
                CoreApiClient.CoreSnapshot committed = transcriptState.commitPolledSnapshot(
                        host, epoch, tEpoch, manageOnly, true, snap);
                if (committed != null) {
                    syncReflexTableFromSnapshot(committed);
                    syncHardwareAndMedia();
                    notifyUi();
                }
            }
        });
    }

    public void applyDeviceModeAsync(
            final String duplex,
            final Boolean bargeIn,
            final Boolean wakeAck,
            final String wakeArbitration,
            final ModeApplyCallback callback) {
        final long epoch = transcriptState.getCoreSwitchEpoch();
        final String host = config.getCoreHost();
        final int webPort = config.getWebPort();
        final boolean manageOnly = config.isManageOnly();
        final String token = config.getBearerToken();
        final String expectedCoreId = config.getActiveCoreId();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String targetDev = resolveEffectiveDeviceId();
                CoreApiClient.ActionOutcome outcome = CoreApiClient.updateDeviceModeWithResult(
                        host, webPort, targetDev,
                        duplex, bargeIn, wakeAck, wakeArbitration, token, expectedCoreId);
                boolean ok = outcome.ok;
                if (outcome.authRequired) {
                    noteApiAuthFailure(host, true, epoch, false);
                } else if (ok && transcriptState.getCoreSwitchEpoch() == epoch) {
                    apiAuthRequired = false;
                    long tEpoch = transcriptState.getTranscriptEpoch();
                    CoreApiClient.CoreSnapshot refreshed = CoreApiClient.fetchSnapshot(
                            host, webPort, targetDev, token, true,
                            DeviceRoutingPolicy.allowSiblingMediaFallback(manageOnly),
                            expectedCoreId);
                    CoreApiClient.CoreSnapshot committed = transcriptState.commitPolledSnapshot(
                            host, epoch, tEpoch, manageOnly, true, refreshed);
                    if (committed != null) {
                        notifyUi();
                    }
                }
                if (callback != null) {
                    callback.onModeApplied(ok, outcome.authRequired);
                }
            }
        });
    }

    public void runAmbientCalibrationAsync(final CalibrationCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                double sum = 0.0;
                int count = 0;
                for (int i = 0; i < 30; i++) {
                    sum += lastRmsDbfs;
                    count++;
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                double avgFloor = count > 0 ? (sum / count) : -58.0;
                float recGain;
                if (avgFloor < -65.0) {
                    recGain = 2.0f;
                } else if (avgFloor < -52.0) {
                    recGain = 1.5f;
                } else if (avgFloor < -42.0) {
                    recGain = 1.15f;
                } else {
                    recGain = 0.85f;
                }
                config.saveAcoustics(
                        config.isUseVoiceCommAec(),
                        config.isSoftwareAecEnabled(),
                        recGain,
                        config.getKwsThreshold(),
                        config.getKwsScore());
                applyAcousticsOnly();
                appendLog("CAL", String.format(Locale.US, "ambient=%.1fdBFS -> gain=%.2fx", avgFloor, recGain));
                if (callback != null) {
                    callback.onCalibrationDone(avgFloor, recGain);
                }
            }
        });
    }

    public void triggerUtterance(final String text) {
        sendUtteranceInternal(text, "android_app", true);
    }

    public void triggerMediaCommand(final String text) {
        sendUtteranceInternal(text, "android_media_session", false);
    }

    private static String mapMediaCommandToAction(String clean) {
        if ("暂停播放".equals(clean) || "暂停".equals(clean)) return "pause";
        if ("继续播放".equals(clean) || "继续".equals(clean)) return "resume";
        if ("下一首".equals(clean)) return "next";
        if ("上一首".equals(clean)) return "previous";
        if ("停止播放".equals(clean)) return "stop";
        return null;
    }

    private void sendUtteranceInternal(final String text, final String source, final boolean prependWake) {
        if (text == null || text.trim().isEmpty()) {
            return;
        }
        final String clean = text.trim();
        final String host = config.getCoreHost();
        final int webPort = config.getWebPort();
        final String token = config.getBearerToken();
        final String expectedCoreId = config.getActiveCoreId();
        final boolean manageOnly = config.isManageOnly();
        final long epoch = transcriptState.getCoreSwitchEpoch();
        final String directAction = "android_media_session".equals(source)
                ? mapMediaCommandToAction(clean) : null;
        if (!manageOnly && (activeSession == null || !connected)) {
            String errMsg = I18n.t(config.getLanguage(), "voice_disconnected_reconnect");
            lastTransientError = errMsg;
            appendLog("CHAT", "Blocked unbound HTTP fallback while Voice Gateway disconnected (" + source + ")");
            syncHardwareAndMedia();
            notifyUi();
            return;
        }
        if (prependWake) {
            assistantState = "thinking";
        }
        syncHardwareAndMedia();
        notifyUi();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                NorthboundSession s = activeSession;
                DeviceRoutingPolicy.UtteranceRoute route = DeviceRoutingPolicy.resolveUtteranceRoute(
                        manageOnly, s != null && connected, directAction != null);
                if (route == DeviceRoutingPolicy.UtteranceRoute.NORTHBOUND_SESSION) {
                    try {
                        s.sendUtterance(clean, source, prependWake);
                        if (prependWake) {
                            transcriptState.appendLocalVoiceTurn(host, "user", clean, epoch, false);
                            notifyUi();
                        }
                        return;
                    } catch (IOException e) {
                        appendLog("ERR", "sendUtterance failed on Voice Gateway (no /api/v0/chat fallback): " + e.getMessage());
                        if (transcriptState.getCoreSwitchEpoch() == epoch) {
                            String errMsg = I18n.t(config.getLanguage(), "voice_disconnected_reconnect");
                            lastTransientError = errMsg;
                            if ("thinking".equalsIgnoreCase(assistantState)) {
                                assistantState = "idle";
                            }
                            syncHardwareAndMedia();
                            notifyUi();
                        }
                        return;
                    }
                }
                if (route == DeviceRoutingPolicy.UtteranceRoute.REJECT_VOICE_DISCONNECTED) {
                    appendLog("CHAT", "Voice Gateway disconnected; refused unbound HTTP /api/v0/chat fallback");
                    if (transcriptState.getCoreSwitchEpoch() == epoch) {
                        String errMsg = I18n.t(config.getLanguage(), "voice_disconnected_reconnect");
                        lastTransientError = errMsg;
                        if ("thinking".equalsIgnoreCase(assistantState)) {
                            assistantState = "idle";
                        }
                        syncHardwareAndMedia();
                        notifyUi();
                    }
                    return;
                }
                if (route == DeviceRoutingPolicy.UtteranceRoute.MANAGE_ONLY_MEDIA_CONTROL) {
                    CoreApiClient.ActionOutcome mediaOutcome = CoreApiClient.controlRemoteMediaWithResult(
                            host, webPort, resolveEffectiveDeviceId(), directAction, token, expectedCoreId);
                    if (mediaOutcome.authRequired) {
                        noteApiAuthFailure(host, true, epoch, true);
                    }
                    refreshCoreSnapshotNow();
                    return;
                }
                // P1-1: Atomically record the user turn, read manageOnlySessionIds, and capture
                // transcriptEpoch BEFORE calling sendChatTextWithReply so a concurrent Clear
                // cleanly discards the stale in-flight SSE reply & reply.sessionId.
                TranscriptStateStore.ManageSendTicket ticket =
                        transcriptState.beginManageOnlyChatTurn(host, clean, epoch, true);
                if (!ticket.accepted) {
                    return;
                }
                notifyUi();
                CoreApiClient.ChatReply reply = CoreApiClient.sendChatTextWithReply(
                        host, webPort, ticket.prevSessionId, token, clean, expectedCoreId);
                if (transcriptState.getCoreSwitchEpoch() == epoch) {
                    if (reply.authRequired) {
                        noteApiAuthFailure(host, true, epoch, true);
                    }
                    String assistantText = null;
                    if (reply.hasConfirmation()) {
                        String lang = config.getLanguage();
                        assistantText = reply.answerText != null && !reply.answerText.isEmpty()
                                ? reply.answerText
                                : (!reply.confirmationSummary.isEmpty()
                                        ? I18n.t(lang, "confirm_action_pending") + reply.confirmationSummary
                                        : I18n.t(lang, "confirm_action_pending_generic"));
                    } else if (reply.answerText != null && !reply.answerText.isEmpty()) {
                        assistantText = reply.answerText;
                    } else if (!reply.ok) {
                        String errText = (reply.error != null && !reply.error.isEmpty()) ? reply.error : "request_failed";
                        appendLog("CHAT", "Manage-Only chat failed: " + errText);
                        assistantText = "(" + errText + ")";
                    }
                    boolean committed = transcriptState.commitManageOnlyChatReply(
                            host, epoch, ticket.transcriptEpoch, true, reply.sessionId, assistantText);
                    if (committed && reply.hasConfirmation()) {
                        pendingConfirmation = new PendingConfirmation(
                                host, webPort, reply.confirmationId,
                                reply.confirmationSummary, reply.confirmationTool,
                                reply.confirmationState, reply.confirmationRevision);
                    }
                    if (!connected && "thinking".equalsIgnoreCase(assistantState)) {
                        assistantState = "idle";
                        syncHardwareAndMedia();
                    }
                    notifyUi();
                    if (committed) {
                        refreshCoreSnapshotNow();
                    }
                }
            }
        });
    }

    private List<String> collectSavedCandidateHosts() {
        List<String> extra = new java.util.ArrayList<String>();
        for (GatewayConfig.ServerProfile p : config.getServerProfiles()) {
            extra.addAll(p.allCandidateHosts());
        }
        return extra;
    }

    public void triggerAutoLanDiscoveryIfNeeded(final boolean force) {
        long nowNs = System.nanoTime();
        if (!force && hasAutoScan && (nowNs - lastAutoScanMonoNs) < 60_000_000_000L) {
            return;
        }
        if (!lanScanInFlight.compareAndSet(false, true)) {
            return;
        }
        lastAutoScanMonoNs = nowNs;
        hasAutoScan = true;
        sendAsync(new Runnable() {
            @Override
            public void run() {
                try {
                    if (CoreDiscovery.detectRfc1918LanPrefixes().isEmpty() && config.getServerProfiles().isEmpty()) {
                        return;
                    }
                    boolean hadCoreBefore = config.hasConfiguredCore();
                    // Security (P0-1): NEVER pass saved Bearer tokens into unauthenticated LAN scans.
                    List<CoreDiscovery.DiscoveredCore> found = CoreDiscovery.scanLan(
                            config.getCoreHost(), collectSavedCandidateHosts(),
                            config.getWebPort(), config.getCorePort(), 450);
                    if (!found.isEmpty() || lastDiscoveredCores.isEmpty()) {
                        lastDiscoveredCores = found;
                    }
                    int added = config.mergeDiscoveredCores(found);
                    if (!found.isEmpty()) {
                        appendLog("DISC", "Auto-scan found " + found.size() + " Core(s) (deduped), merged +" + added);
                        if (!hadCoreBefore && config.hasConfiguredCore()) {
                            reloadConfigAndReconnect();
                        } else {
                            notifyUi();
                        }
                    }
                } finally {
                    lanScanInFlight.set(false);
                }
            }
        });
    }

    public void discoverLanCoresAsync(final boolean autoBindFirst, final DiscoveryCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                boolean hadCoreBefore = config.hasConfiguredCore();
                List<String> savedHosts = collectSavedCandidateHosts();
                String activeHost = config.getCoreHost();
                // Security (P0-1): NEVER pass saved Bearer tokens into unauthenticated LAN scans.
                List<CoreDiscovery.DiscoveredCore> found = CoreDiscovery.scanLan(
                        activeHost, savedHosts,
                        config.getWebPort(), config.getCorePort(), 450);
                if (found.isEmpty()) {
                    List<String> fallbackHosts = new java.util.ArrayList<String>(savedHosts);
                    if (activeHost != null && !activeHost.trim().isEmpty()) {
                        fallbackHosts.add(0, activeHost.trim());
                    }
                    if (!fallbackHosts.isEmpty()) {
                        List<CoreDiscovery.DiscoveredCore> fallbackFound =
                                CoreDiscovery.probeSavedHostsWithFleetFallback(
                                        fallbackHosts, config.getWebPort(), config.getCorePort(), 5000);
                        if (!fallbackFound.isEmpty()) {
                            found = fallbackFound;
                        }
                    }
                }
                if (!found.isEmpty() || lastDiscoveredCores.isEmpty()) {
                    lastDiscoveredCores = found;
                }
                int added = config.mergeDiscoveredCores(found);
                if (!found.isEmpty()) {
                    CoreDiscovery.DiscoveredCore best = found.get(0);
                    appendLog("DISC", "Scan found " + found.size() + " Core(s) (+" + added + "), best=" + best.toString());
                    if (autoBindFirst || (!hadCoreBefore && config.hasConfiguredCore())) {
                        config.upsertProfileAndSelect(
                                best.displayLabel(), best.host, best.gatewayPort, best.webPort,
                                null, best.coreId, best.alternateHosts,
                                Boolean.valueOf(!best.voiceGatewayOpen));
                        reloadConfigAndReconnect();
                    }
                }
                notifyUi();
                if (callback != null) {
                    callback.onCoresDiscovered(found);
                }
            }
        });
    }

    public void fetchAllRoomSummariesAsync(final RoomSummariesCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                List<GatewayConfig.ServerProfile> profiles = config.getServerProfiles();
                java.util.Map<String, GatewayConfig.ServerProfile> targets =
                        new java.util.LinkedHashMap<String, GatewayConfig.ServerProfile>();
                for (GatewayConfig.ServerProfile p : profiles) {
                    if (p.host != null && !p.host.isEmpty()) {
                        String key = !p.coreId.isEmpty()
                                ? ("id:" + p.coreId.toLowerCase(Locale.US))
                                : ("host:" + p.host.toLowerCase(Locale.US));
                        if (!targets.containsKey(key)) {
                            targets.put(key, p);
                        }
                    }
                }
                for (CoreDiscovery.DiscoveredCore c : lastDiscoveredCores) {
                    String key = !c.coreId.isEmpty()
                            ? ("id:" + c.coreId.toLowerCase(Locale.US))
                            : ("host:" + c.host.toLowerCase(Locale.US));
                    boolean alreadyCovered = targets.containsKey(key);
                    if (!alreadyCovered) {
                        for (GatewayConfig.ServerProfile p : targets.values()) {
                            if (p.matchesHost(c.host)) {
                                alreadyCovered = true;
                                break;
                            }
                        }
                    }
                    if (!alreadyCovered) {
                        targets.put(key, new GatewayConfig.ServerProfile(
                                c.displayLabel(), c.host, c.gatewayPort, c.webPort,
                                config.getBearerTokenForHost(c.host), c.coreId, c.alternateHosts));
                    }
                }
                if (targets.isEmpty()) {
                    if (callback != null) {
                        callback.onRoomSummaries(java.util.Collections.<CoreApiClient.RoomNodeSummary>emptyList());
                    }
                    return;
                }
                List<CoreApiClient.RoomTarget> roomTargets =
                        new java.util.ArrayList<CoreApiClient.RoomTarget>(targets.size());
                for (GatewayConfig.ServerProfile p : targets.values()) {
                    String tok = !p.bearerToken.isEmpty() ? p.bearerToken : config.getBearerTokenForHost(p.host);
                    roomTargets.add(new CoreApiClient.RoomTarget(
                            p.host, p.webPort, p.gatewayPort, p.name, tok, p.coreId, p.alternateHosts));
                }
                List<CoreApiClient.RoomNodeSummary> results =
                        CoreApiClient.fetchRoomSummariesConcurrently(roomTargets, 5500L);
                if (callback != null) {
                    callback.onRoomSummaries(results);
                }
            }
        });
    }

    public void sendRemoteRoomCommandAsync(
            final String host, final int webPort, final String text, final ActionResultCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                CoreApiClient.ChatReply reply = CoreApiClient.sendChatTextWithReply(
                        host, webPort, null, config.getBearerTokenForHost(host), text, config.getCoreIdForHost(host));
                if (reply.authRequired) {
                    noteApiAuthFailure(host, true, -1L, false);
                }
                if (callback != null) callback.onActionDone(reply.ok, reply.authRequired);
            }
        });
    }

    public void stopRemoteRoomAsync(
            final String host, final int webPort, final String deviceId, final ActionResultCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String tok = config.getBearerTokenForHost(host);
                String cid = config.getCoreIdForHost(host);
                // MG-P0-01/02: require an explicit target deviceId for remote HTTP stop;
                // never fall back to unbound POST /api/v0/chat.
                CoreApiClient.ActionOutcome outcome = (deviceId != null && !deviceId.isEmpty())
                        ? CoreApiClient.stopRemoteDeviceWithResult(host, webPort, deviceId, tok, cid)
                        : CoreApiClient.ActionOutcome.failure(0);
                if (outcome.authRequired) {
                    noteApiAuthFailure(host, true, -1L, false);
                }
                if (callback != null) callback.onActionDone(outcome.ok, outcome.authRequired);
            }
        });
    }

    public void controlRemoteRoomMediaAsync(
            final String host,
            final int webPort,
            final String deviceId,
            final String action,
            final ActionResultCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String tok = config.getBearerTokenForHost(host);
                String cid = config.getCoreIdForHost(host);
                CoreApiClient.ActionOutcome outcome = (deviceId != null && !deviceId.isEmpty())
                        ? CoreApiClient.controlRemoteMediaWithResult(host, webPort, deviceId, action, tok, cid)
                        : CoreApiClient.ActionOutcome.failure(0);
                if (outcome.authRequired) {
                    noteApiAuthFailure(host, true, -1L, false);
                }
                if (callback != null) callback.onActionDone(outcome.ok, outcome.authRequired);
            }
        });
    }

    public void setRemoteRoomVolumeAsync(
            final String host, final int webPort, final String deviceId, final double linearVol,
            final ActionResultCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String tok = config.getBearerTokenForHost(host);
                String cid = config.getCoreIdForHost(host);
                CoreApiClient.ActionOutcome outcome = (deviceId != null && !deviceId.isEmpty())
                        ? CoreApiClient.setRemoteDeviceVolumeWithResult(host, webPort, deviceId, linearVol, tok, cid)
                        : CoreApiClient.ActionOutcome.failure(0);
                if (outcome.authRequired) {
                    noteApiAuthFailure(host, true, -1L, false);
                }
                if (callback != null) callback.onActionDone(outcome.ok, outcome.authRequired);
            }
        });
    }

    public void triggerManualWake(final String keyword) {
        final NorthboundSession s = activeSession;
        if (s == null || !connected) {
            return;
        }
        final long now = monotonicMs();
        assistantState = "listening";
        if (hardwareAdapter != null) {
            hardwareAdapter.onVoiceTurnStarted();
        }
        syncHardwareAndMedia();
        notifyUi();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                NorthboundSession cur = activeSession;
                if (cur != null && connected) {
                    try {
                        cur.sendWake(keyword, 3.20, "touch");
                        cur.notifyWakeForUplinkAndFlushPreroll(now);
                    } catch (IOException e) {
                        appendLog("ERR", "sendWake failed: " + e.getMessage());
                    }
                }
            }
        });
    }

    public void fetchConversationHistoryNowAsync(final HistoryCallback callback) {
        final long epoch = transcriptState.getCoreSwitchEpoch();
        final long tEpoch = transcriptState.getTranscriptEpoch();
        final String host = config.getCoreHost();
        final int webPort = config.getWebPort();
        final boolean manageOnly = config.isManageOnly();
        final String token = config.getBearerToken();
        final String expectedCoreId = config.getActiveCoreId();
        final String targetDev = resolveEffectiveDeviceId();
        final CoreApiClient.CoreSnapshot snapAtCall = transcriptState.getSnapshot();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                if (host == null || host.isEmpty()) {
                    if (callback != null) {
                        callback.onHistoryLoaded(
                                java.util.Collections.<CoreApiClient.ChatEntry>emptyList(), "", false, false);
                    }
                    return;
                }
                String resolvedDev = targetDev;
                CoreApiClient.ConversationHistoryResult res =
                        CoreApiClient.fetchConversationHistory(host, webPort, targetDev, token, expectedCoreId);

                // In Manage-Only mode ONLY, if initial device has 0 messages, try first online device
                if (manageOnly && res.ok && res.messages.isEmpty()) {
                    String fallbackDev = "";
                    if (snapAtCall != null && snapAtCall.devices != null) {
                        for (CoreApiClient.DeviceInfo d : snapAtCall.devices) {
                            if (d != null && d.connected && d.id != null && !d.id.isEmpty()
                                    && !d.id.equals(targetDev)) {
                                fallbackDev = d.id;
                                break;
                            }
                        }
                    }
                    if (!fallbackDev.isEmpty()) {
                        CoreApiClient.ConversationHistoryResult alt =
                                CoreApiClient.fetchConversationHistory(host, webPort, fallbackDev, token, expectedCoreId);
                        if (alt.authRequired || (alt.ok && !alt.messages.isEmpty())) {
                            res = alt;
                            resolvedDev = fallbackDev;
                        }
                    }
                }

                if (res.authRequired) {
                    noteApiAuthFailure(host, true, epoch, false);
                }

                TranscriptStateStore.HistoryCommitResult hRes = transcriptState.commitConversationHistory(
                        host, epoch, tEpoch, manageOnly, resolvedDev, res);
                if (res.ok && hRes.fresh) {
                    notifyUi();
                }
                if (callback != null) {
                    callback.onHistoryLoaded(
                            hRes.merged,
                            hRes.currentSessionId,
                            res.authRequired,
                            res.ok && hRes.fresh);
                }
            }
        });
    }

    public void clearActiveConversationAsync(
            final String expectedSessionId,
            final ActionResultCallback callback) {
        clearActiveConversationAsync(expectedSessionId, true, callback);
    }

    public void clearActiveConversationAsync(
            final String expectedSessionId,
            final boolean includeArchived,
            final ActionResultCallback callback) {
        final long epoch = transcriptState.getCoreSwitchEpoch();
        final String host = config.getCoreHost();
        final int webPort = config.getWebPort();
        final String token = config.getBearerToken();
        final String expectedCoreId = config.getActiveCoreId();
        final String pinnedDev = transcriptState.getLastHistoryDeviceId();
        final String targetDev = (pinnedDev != null && !pinnedDev.isEmpty())
                ? pinnedDev
                : resolveEffectiveDeviceId();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String sid = expectedSessionId != null ? expectedSessionId.trim() : "";
                boolean ok;
                boolean authRequired = false;
                if (host == null || host.isEmpty() || targetDev == null || targetDev.isEmpty()) {
                    ok = true;
                } else {
                    // If the UI did not yet have a session_id (e.g., cleared before initial
                    // history fetch finished), resolve the live head from Core first so the
                    // optimistic lock succeeds when a Core session exists.
                    if (sid.isEmpty()) {
                        CoreApiClient.ConversationHistoryResult probe =
                                CoreApiClient.fetchConversationHistory(host, webPort, targetDev, token, expectedCoreId);
                        if (probe.authRequired) {
                            noteApiAuthFailure(host, true, epoch, false);
                            if (callback != null) {
                                callback.onActionDone(false, true);
                            }
                            return;
                        }
                        if (probe.ok && probe.currentSessionId != null && !probe.currentSessionId.trim().isEmpty()) {
                            sid = probe.currentSessionId.trim();
                        } else if (!probe.ok && !transcriptState.isLastRawServerTranscriptEmpty()) {
                            if (callback != null) {
                                callback.onActionDone(false, false);
                            }
                            return;
                        }
                    }

                    if (sid.isEmpty() && transcriptState.isLastRawServerTranscriptEmpty()) {
                        // Local-only cached turns with no server session on Core.
                        ok = true;
                    } else {
                        CoreApiClient.ActionOutcome outcome = CoreApiClient.clearDeviceConversation(
                                host, webPort, targetDev, sid, includeArchived, token, expectedCoreId);
                        authRequired = outcome.authRequired;
                        if (outcome.authRequired) {
                            noteApiAuthFailure(host, true, epoch, false);
                        }
                        ok = outcome.ok;
                    }
                }
                boolean cleared = ok && transcriptState.clearConversation(host, epoch);
                if (cleared) {
                    pendingConfirmation = null;
                    notifyUi();
                    refreshCoreSnapshotNow();
                }
                if (callback != null) {
                    callback.onActionDone(cleared, authRequired);
                }
            }
        });
    }

    public void verifyRoomTokenAsync(
            final String host,
            final int webPort,
            final String rawToken,
            final TokenVerifyCallback callback) {
        sendAsync(new Runnable() {
            @Override
            public void run() {
                String clean = CoreApiClient.sanitizeBearerToken(rawToken);
                CoreApiClient.TokenVerifyResult result = CoreApiClient.verifyBearerTokenWithIdentity(host, webPort, clean);
                if (callback != null) {
                    callback.onTokenVerified(result, clean);
                }
            }
        });
    }

    /**
     * Resolve a wake keyword guaranteed to match the active Core's reflex table
     * (preferring "你好小瑞" when present, else first configured wake word, else "你好小瑞").
     */
    public String resolvePreferredWakeKeyword() {
        List<String> candidates = new java.util.ArrayList<String>();
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        if (snap != null && snap.reflexTable != null && snap.reflexTable.wakeWords != null) {
            candidates.addAll(snap.reflexTable.wakeWords);
        }
        if (candidates.isEmpty()) {
            NorthboundSession s = activeSession;
            if (s != null) {
                candidates.addAll(s.getWakeKeywordsSnapshot());
            }
        }
        if (candidates.contains("你好小瑞")) {
            return "你好小瑞";
        }
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty()) {
                return c.trim();
            }
        }
        return "你好小瑞";
    }

    /**
     * Resolve a retreat keyword that is guaranteed to exist in the active Core's
     * reflex table (preferring "退下吧", then "停止播放", then first configured retreat word).
     */
    public String resolvePreferredRetreatKeyword() {
        List<String> candidates = new java.util.ArrayList<String>();
        NorthboundSession s = activeSession;
        if (s != null) {
            candidates.addAll(s.getRetreatKeywordsSnapshot());
        }
        CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
        if (candidates.isEmpty() && snap != null && snap.reflexTable != null && snap.reflexTable.retreatWords != null) {
            candidates.addAll(snap.reflexTable.retreatWords);
        }
        if (candidates.contains("退下吧")) {
            return "退下吧";
        }
        if (candidates.contains("停止播放")) {
            return "停止播放";
        }
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty()) {
                return c.trim();
            }
        }
        return "退下吧";
    }

    public void triggerManualRetreat(final String requestedKeyword) {
        final String keyword = (requestedKeyword != null && !requestedKeyword.trim().isEmpty())
                ? requestedKeyword.trim()
                : resolvePreferredRetreatKeyword();
        final long t0Ns = System.nanoTime();
        final List<String> flushed = audioEngine.stopAndFlush();
        final long latencyMs = Math.max(1L, (System.nanoTime() - t0Ns) / 1_000_000L);
        acousticGuard.onPlaybackStopped();
        if (hardwareAdapter != null) {
            hardwareAdapter.onPlaybackStopped();
            hardwareAdapter.onRetreatTriggered();
        }
        assistantState = "idle";
        syncHardwareAndMedia();
        notifyUi();
        sendAsync(new Runnable() {
            @Override
            public void run() {
                NorthboundSession s = activeSession;
                if (s != null && connected) {
                    try {
                        s.sendRetreat(keyword, latencyMs, flushed, 0L, 0L, lastRmsDbfs);
                    } catch (IOException e) {
                        appendLog("ERR", "sendRetreat failed: " + e.getMessage());
                    }
                }
            }
        });
    }

    public void toggleMute() {
        final boolean nextMuted = !isMuted();
        desiredMuted = nextMuted;
        config.setDesiredMuted(nextMuted);
        final NorthboundSession s = activeSession;
        if (s == null || !connected) {
            if (s != null) {
                s.setInitialMuted(nextMuted);
            }
            syncHardwareAndMedia();
            notifyUi();
            return;
        }
        sendAsync(new Runnable() {
            @Override
            public void run() {
                try {
                    s.setMutedAndReport(nextMuted, "android_ui");
                    syncHardwareAndMedia();
                    notifyUi();
                } catch (IOException e) {
                    appendLog("ERR", "setMuted failed: " + e.getMessage());
                }
            }
        });
    }

    public void setVolumeFromUi(final double linearVolume) {
        final double actual = audioEngine.setHardwareVolume(linearVolume);
        final NorthboundSession s = activeSession;
        if (s != null && connected) {
            sendAsync(new Runnable() {
                @Override
                public void run() {
                    try {
                        s.sendVolumeReceipt("vol:ui:" + System.currentTimeMillis(), actual, "device_confirmed");
                    } catch (IOException ignored) {
                    }
                }
            });
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean lastSyncedVoiceTurnActive =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private void syncHardwareAndMedia() {
        if (hardwareAdapter != null) {
            boolean voiceTurnNow = "wake".equalsIgnoreCase(assistantState)
                    || "listening".equalsIgnoreCase(assistantState)
                    || "hearing".equalsIgnoreCase(assistantState)
                    || "thinking".equalsIgnoreCase(assistantState)
                    || "speaking".equalsIgnoreCase(assistantState);
            boolean wasActive = lastSyncedVoiceTurnActive.getAndSet(voiceTurnNow);
            if (wasActive && !voiceTurnNow) {
                hardwareAdapter.onVoiceTurnFinished();
            }
            String effectiveLedState = assistantState;
            if (("idle".equalsIgnoreCase(effectiveLedState) || effectiveLedState == null || effectiveLedState.isEmpty())
                    && audioEngine.hasActiveMediaPlayback()) {
                effectiveLedState = "music";
            }
            hardwareAdapter.syncAssistantLedState(effectiveLedState, isMuted(), connected);
        }
        if (mediaSessionController != null) {
            CoreApiClient.CoreSnapshot snap = transcriptState.getSnapshot();
            boolean mediaPlaying = audioEngine.hasActiveMediaPlayback()
                    || ((connected || config.isManageOnly()) && snap != null && snap.musicActive);
            String title = snap != null && snap.musicTitle != null && !snap.musicTitle.isEmpty()
                    ? snap.musicTitle
                    : config.getRoomName();
            String sub = snap != null && snap.assistantName != null && !snap.assistantName.isEmpty()
                    ? snap.assistantName
                    : "Home Mate";
            mediaSessionController.updatePlaybackState(mediaPlaying, title, sub);
        }
    }

    private boolean hasRecordAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void registerNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) {
                return;
            }
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    onNetworkTopologyChanged(false);
                }

                @Override
                public void onLost(Network network) {
                    onNetworkTopologyChanged(true);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        onNetworkTopologyChanged(false);
                        triggerAutoLanDiscoveryIfNeeded(false);
                    }
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable ignored) {
        }
    }

    private void unregisterNetworkCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || networkCallback == null) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Throwable ignored) {
        }
        networkCallback = null;
    }

    private void onNetworkTopologyChanged(boolean networkLost) {
        CoreApiClient.clearVerifiedCoreIdentityCache();
        if (!serviceRunning) {
            return;
        }
        if (networkLost && connected && CoreDiscovery.isRfc1918PrivateIp(config.getCoreHost())) {
            // Wi-Fi dropped while on LAN Core: close dead LAN socket immediately for instant Tailscale handoff
            appendLog("NET", "Active network lost while on LAN Core; triggering immediate handoff");
            closeActiveSocket();
            Thread ct = connectionThread;
            if (ct != null) {
                ct.interrupt();
            }
            return;
        }
        if (!connected) {
            Thread ct = connectionThread;
            if (ct != null) {
                ct.interrupt();
            }
            return;
        }
        // LAN-priority failback when returning home onto Wi-Fi while connected over Tailscale (100.64.0.0/10)
        if (config.isAutoFailoverEnabled() && CoreDiscovery.isTailscaleIp(config.getCoreHost())) {
            final String activeHostNow = config.getCoreHost();
            sendAsync(new Runnable() {
                @Override
                public void run() {
                    List<GatewayConfig.ServerProfile> profiles = config.getServerProfiles();
                    // 1. Prioritize RFC1918 LAN routes on the CURRENTLY ACTIVE profile first
                    // Security (P0-1): require pinned coreId and verify /api/v0/auth BEFORE transmitting bearerToken.
                    for (GatewayConfig.ServerProfile p : profiles) {
                        if (!p.matchesHost(activeHostNow) || p.coreId.isEmpty()) {
                            continue;
                        }
                        for (String candidate : p.allCandidateHosts()) {
                            if (CoreDiscovery.isRfc1918PrivateIp(candidate)) {
                                CoreDiscovery.DiscoveredCore probed = CoreDiscovery.probeHost(
                                        candidate, p.webPort, p.gatewayPort, 900, p.bearerToken, p.coreId);
                                if (probed != null && probed.voiceGatewayOpen
                                        && probed.coreId.equalsIgnoreCase(p.coreId)) {
                                    appendLog("NET", "Wi-Fi LAN route on active Core verified; failing back to " + candidate);
                                    config.upsertProfileAndSelect(
                                            p.name, candidate, probed.gatewayPort, p.webPort,
                                            p.bearerToken, p.coreId,
                                            p.allCandidateHosts());
                                    reloadConfigAndReconnect();
                                    return;
                                }
                            }
                        }
                    }
                    // 2. Fallback: scan other saved profiles' LAN routes (only with pinned coreId verification)
                    for (GatewayConfig.ServerProfile p : profiles) {
                        if (p.matchesHost(activeHostNow) || p.coreId.isEmpty()) {
                            continue;
                        }
                        for (String candidate : p.allCandidateHosts()) {
                            if (CoreDiscovery.isRfc1918PrivateIp(candidate)) {
                                CoreDiscovery.DiscoveredCore probed = CoreDiscovery.probeHost(
                                        candidate, p.webPort, p.gatewayPort, 900, p.bearerToken, p.coreId);
                                if (probed != null && probed.voiceGatewayOpen
                                        && probed.coreId.equalsIgnoreCase(p.coreId)) {
                                    appendLog("NET", "Wi-Fi LAN Core verified; failing back to " + candidate);
                                    config.upsertProfileAndSelect(
                                            p.name, candidate, probed.gatewayPort, p.webPort,
                                            p.bearerToken, p.coreId,
                                            p.allCandidateHosts());
                                    reloadConfigAndReconnect();
                                    return;
                                }
                            }
                        }
                    }
                }
            });
        }
    }

    private synchronized void startGatewayLoop() {
        if (serviceRunning) {
            return;
        }
        serviceRunning = true;
        audioEngine.configure(config.isUseVoiceCommAec(), config.isSoftwareAecEnabled(), config.getUplinkGain());
        if (canStartLiveMicCapture()) {
            captureStartedWhileBootRestricted = false;
            audioEngine.startCapture();
        } else if (hasRecordAudioPermission()) {
            // P1-4: On Android 11-14 boot-restricted FGS, do NOT open a silenced AudioRecord
            // before foreground FGS upgrades to FOREGROUND_SERVICE_TYPE_MICROPHONE.
            captureStartedWhileBootRestricted = false;
            appendLog("FGS", "Boot-restricted FGS active; deferring AudioRecord until MICROPHONE upgrade");
        } else {
            appendLog("PERM", "Waiting for RECORD_AUDIO permission");
        }

        connectionThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runConnectionLoop();
            }
        }, "hm-northbound-v2");
        connectionThread.setDaemon(true);
        connectionThread.start();

        apiPollThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runApiPollLoop();
            }
        }, "hm-core-api-poll");
        apiPollThread.setDaemon(true);
        apiPollThread.start();

        triggerAutoLanDiscoveryIfNeeded(false);
    }

    private synchronized void stopGatewayLoop() {
        serviceRunning = false;
        closeActiveSocket();
        if (connectionThread != null) {
            connectionThread.interrupt();
            connectionThread = null;
        }
        if (apiPollThread != null) {
            wakeApiPollLoop();
            apiPollThread.interrupt();
            apiPollThread = null;
        }
    }

    private void closeActiveSocket() {
        TwoTierOutboundTransport tx = activeTxTransport;
        activeTxTransport = null;
        if (tx != null) {
            tx.stop();
        }
        Socket sock = activeSocket;
        activeSocket = null;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void runApiPollLoop() {
        int pollCount = 0;
        while (serviceRunning && !Thread.currentThread().isInterrupted()) {
            try {
                // Keep TX write-stall watchdog alive even when AudioRecord capture is paused/restricted
                TwoTierOutboundTransport tx = activeTxTransport;
                if (tx != null) {
                    tx.checkWriteStall();
                }
                if (uiForeground || audioEngine.hasActiveMediaPlayback() || isFloatingPetBubblePollingNeeded()) {
                    boolean fullFetch = (pollCount % 3 == 0);
                    pollCount++;
                    final long pollEpoch = transcriptState.getCoreSwitchEpoch();
                    final long pollTranscriptEpoch = transcriptState.getTranscriptEpoch();
                    final String pollHost = config.getCoreHost();
                    final int pollWebPort = config.getWebPort();
                    final String pollToken = config.getBearerToken();
                    final String pollExpectedCoreId = config.getActiveCoreId();
                    boolean pollManageOnly = config.isManageOnly();
                    String pollDevId = resolveEffectiveDeviceId();
                    CoreApiClient.CoreSnapshot snap = CoreApiClient.fetchSnapshot(
                            pollHost, pollWebPort, pollDevId,
                            pollToken, fullFetch,
                            DeviceRoutingPolicy.allowSiblingMediaFallback(pollManageOnly),
                            pollExpectedCoreId);
                    CoreApiClient.CoreSnapshot committed = transcriptState.commitPolledSnapshot(
                            pollHost, pollEpoch, pollTranscriptEpoch, pollManageOnly, fullFetch, snap);
                    if (committed != null) {
                        syncReflexTableFromSnapshot(committed);
                        syncHardwareAndMedia();
                        notifyUi();
                    }
                }
                long sleepMs = (uiForeground || isFloatingPetBubblePollingNeeded()) ? 2000L : 8000L;
                synchronized (apiPollWakeLock) {
                    if (!apiPollWakeRequested && serviceRunning) {
                        apiPollWakeLock.wait(sleepMs);
                    }
                    apiPollWakeRequested = false;
                }
            } catch (InterruptedException ignored) {
                break;
            } catch (Throwable ignored) {
            }
        }
    }

    private void tryProfileFailover() {
        if (!config.isAutoFailoverEnabled()) {
            return;
        }
        String currentHost = config.getCoreHost();
        if (DeviceRoutingPolicy.isLoopbackHost(currentHost)) {
            // Standalone speaker pinned to its own local Core (127.0.0.1) must stay on loopback
            // across brief Core restarts / APK upgrades instead of defecting to a remote LAN Core.
            return;
        }
        List<GatewayConfig.ServerProfile> profiles = config.getServerProfiles();
        // 1. First try alternate routes (e.g. Tailscale <-> LAN) on the SAME active Core profile
        // Security (P0-1): verify /api/v0/auth core_id match before transmitting bearerToken or switching.
        for (GatewayConfig.ServerProfile p : profiles) {
            if (p.matchesHost(currentHost) && !p.coreId.isEmpty()) {
                for (String alt : p.allCandidateHosts()) {
                    if (alt.equalsIgnoreCase(currentHost)) {
                        continue;
                    }
                    CoreDiscovery.DiscoveredCore probed = CoreDiscovery.probeHost(
                            alt, p.webPort, p.gatewayPort, 1200, p.bearerToken, p.coreId);
                    if (probed != null && probed.coreId.equalsIgnoreCase(p.coreId)) {
                        appendLog("NET", "Route failover on " + p.name + " -> " + alt);
                        config.upsertProfileAndSelect(
                                p.name, alt, probed.gatewayPort, p.webPort,
                                p.bearerToken, p.coreId,
                                p.allCandidateHosts());
                        resetCoreSwitchState();
                        refreshCoreSnapshotNow();
                        return;
                    }
                }
            }
        }
        // 2. Otherwise try other saved Core profiles via identity-verified HTTP probe only
        for (GatewayConfig.ServerProfile p : profiles) {
            if (p.matchesHost(currentHost) || p.coreId.isEmpty()) {
                continue;
            }
            for (String candidate : p.allCandidateHosts()) {
                CoreDiscovery.DiscoveredCore probed = CoreDiscovery.probeHost(
                        candidate, p.webPort, p.gatewayPort, 1200, p.bearerToken, p.coreId);
                if (probed != null && probed.voiceGatewayOpen
                        && probed.coreId.equalsIgnoreCase(p.coreId)) {
                    appendLog("NET", "Auto-Failover switched to " + p.name + " (" + candidate + ")");
                    config.upsertProfileAndSelect(
                            p.name, candidate, probed.gatewayPort, p.webPort,
                            p.bearerToken, p.coreId,
                            p.allCandidateHosts());
                    resetCoreSwitchState();
                    refreshCoreSnapshotNow();
                    return;
                }
            }
        }
    }

    private void runConnectionLoop() {
        int consecutiveFailures = 0;
        while (serviceRunning) {
            Thread.interrupted(); // clear any stale wakeup interrupt before connecting
            String host = config.getCoreHost();
            int port = config.getCorePort();
            String deviceId = config.getDeviceId();
            String model = config.getDeviceModel();

            if (host == null || host.trim().isEmpty()) {
                connected = false;
                voiceAuthRequired = false;
                connectionStatus = "Unconfigured";
                updateNotification("Waiting for Home Mate Core...");
                notifyUi();
                try {
                    Thread.sleep(5000L);
                } catch (InterruptedException ignored) {
                    Thread.interrupted();
                }
                continue;
            }

            if (config.isManageOnly()) {
                connected = false;
                voiceAuthRequired = false;
                boolean httpReachable = isHttpManageOnline()
                        || CoreApiClient.probeCoreHttp(host, config.getWebPort(), config.getActiveCoreId(), 800);
                if (httpReachable) {
                    connectionStatus = "Manage · " + host;
                    updateNotification("Online (Manage) · " + host);
                } else {
                    connectionStatus = "Offline (" + host + ")";
                    updateNotification("Offline · " + host);
                }
                syncHardwareAndMedia();
                notifyUi();
                try {
                    Thread.sleep(15_000L);
                } catch (InterruptedException ignored) {
                    Thread.interrupted();
                }
                continue;
            }

            connected = false;
            connectionStatus = host + ":" + port;
            notifyUi();

            // H-1: When both bearerToken and pinned core_id exist, verify Core identity via
            // unauthenticated /api/v0/auth BEFORE connecting TCP :8932 and sending hello.auth_token.
            String authToken = CoreApiClient.sanitizeBearerToken(config.getBearerToken());
            String expectedCoreId = config.getActiveCoreId();
            if (!authToken.isEmpty() && !expectedCoreId.isEmpty()) {
                boolean identityOk = CoreApiClient.probeCoreHttp(host, config.getWebPort(), expectedCoreId, 1500);
                if (!identityOk) {
                    consecutiveFailures++;
                    connectionStatus = "Offline (" + host + ")";
                    appendLog("SEC", "Refused :8932 handshake on " + host
                            + " — expected core_id=" + expectedCoreId + " not verified");
                    updateNotification("Offline · " + host);
                    syncHardwareAndMedia();
                    notifyUi();
                    if (consecutiveFailures >= 1) {
                        tryProfileFailover();
                        String afterHost = config.getCoreHost();
                        if (afterHost != null && !afterHost.isEmpty() && !afterHost.equalsIgnoreCase(host)) {
                            consecutiveFailures = 0;
                            continue;
                        }
                    }
                    if (serviceRunning) {
                        if (intentionalReconnect.getAndSet(false)) {
                            Thread.interrupted();
                            continue;
                        }
                        long backoffMs = Math.min(8000L, 1500L + (long) consecutiveFailures * 1000L);
                        try {
                            Thread.sleep(backoffMs);
                        } catch (InterruptedException ignored) {
                            Thread.interrupted();
                        }
                    }
                    continue;
                }
            }

            boolean skipBackoff = false;
            final boolean[] rejectedUnauthorized = new boolean[]{false};
            try (Socket socket = new Socket()) {
                activeSocket = socket;
                try {
                    socket.setReceiveBufferSize(262_144);
                } catch (Throwable ignored) {
                }
                socket.connect(new InetSocketAddress(host, port), 3500);
                socket.setTcpNoDelay(true);
                socket.setKeepAlive(true);
                socket.setSoTimeout(45_000);
                consecutiveFailures = 0;
                intentionalReconnect.set(false);

                final BufferedWriter writer = new BufferedWriter(
                        new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
                final CoreApiClient.BoundedLineReader reader = new CoreApiClient.BoundedLineReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

                final TwoTierOutboundTransport txTransport = new TwoTierOutboundTransport(socket, writer);
                activeTxTransport = txTransport;

                NorthboundSession session = new NorthboundSession(
                        deviceId,
                        model,
                        NorthboundSession.GATEWAY_VERSION + "-android",
                        processBootId,
                        txTransport,
                        new NorthboundSession.BaseListener() {
                            @Override
                            public void onHelloAck(long generation, int negotiatedProtocol) {
                                connected = true;
                                voiceAuthRequired = false;
                                resetReflexSyncFailureState();
                                applyDeviceAcousticAndPlaybackProfile();
                                connectionStatus = host + " · v" + negotiatedProtocol;
                                updateNotification("Online · " + host);
                                syncHardwareAndMedia();
                                syncRoomMetaToCoreIfPending();
                                refreshCoreSnapshotNow();
                                notifyUi();
                            }

                            @Override
                            public void onHelloRejected(String reason, int minProtocol, int maxProtocol) {
                                connected = false;
                                if ("unauthorized".equalsIgnoreCase(reason)) {
                                    voiceAuthRequired = true;
                                }
                                if (NorthboundSession.isBackoffRejectReason(reason)) {
                                    rejectedUnauthorized[0] = true;
                                }
                                connectionStatus = "Rejected: " + reason;
                                appendLog("NET", "hello_reject: " + reason + " (core supports v" + minProtocol + "-v" + maxProtocol + ")");
                                notifyUi();
                                closeActiveSocket();
                            }

                            @Override
                            public void onModeChanged(String duplexMode, boolean lowLatency) {
                                NorthboundSession cur = activeSession;
                                if (cur != null) {
                                    config.setConfigV2StateJson(cur.exportPersistedConfigStateJson());
                                }
                                notifyUi();
                            }

                            @Override
                            public void onAssistantStateChanged(String state) {
                                assistantState = state;
                                assistantStateFrameCount.incrementAndGet();
                                syncHardwareAndMedia();
                                notifyUi();
                            }

                            @Override
                            public double onVolumeChanged(double volume, String taskId) {
                                double actual = audioEngine.setHardwareVolume(volume);
                                notifyUi();
                                return actual;
                            }

                            @Override
                            public void onMuteChanged(boolean muted, String source) {
                                desiredMuted = muted;
                                config.setDesiredMuted(muted);
                                syncHardwareAndMedia();
                                notifyUi();
                            }

                            @Override
                            public void onBluetoothSetRequested(boolean enabled, String taskId) {
                                config.setR1ExternalStandbyEnabled(enabled);
                                HardwareAdapter hw = hardwareAdapter;
                                boolean actualEnabled = false;
                                boolean btConnected = false;
                                String peerName = "";
                                boolean discoverable = false;
                                btHardwareReportSuppressDepth.incrementAndGet();
                                try {
                                    if (hw != null && hw.supportsBluetoothSink()) {
                                        hw.setBluetoothSinkEnabled(enabled);
                                        actualEnabled = hw.isBluetoothSinkEnabled();
                                        btConnected = hw.isBluetoothSinkConnected();
                                        peerName = hw.getBluetoothSinkPeerName();
                                        discoverable = hw.isBluetoothSinkDiscoverable();
                                    }
                                    lastReportedBtKey = actualEnabled + "|" + btConnected + "|" + peerName + "|" + discoverable;
                                } finally {
                                    btHardwareReportSuppressDepth.decrementAndGet();
                                }
                                appendLog("R1", "core bluetooth_set=" + enabled + " -> actual=" + actualEnabled
                                        + " status=" + getR1ExternalMediaStatus());
                                NorthboundSession cur = activeSession;
                                if (cur != null) {
                                    try {
                                        cur.sendBluetoothState(actualEnabled, btConnected, peerName, discoverable, "core_set", taskId);
                                    } catch (IOException ignored) {
                                    }
                                }
                                notifyUi();
                            }

                            @Override
                            public void onPlayWav(String taskId, String channel, byte[] wavBytes) {
                                if (!"media".equalsIgnoreCase(channel) && !"music".equalsIgnoreCase(channel)) {
                                    assistantState = "speaking";
                                }
                                audioEngine.playWav(taskId, channel, wavBytes);
                                syncHardwareAndMedia();
                                notifyUi();
                            }

                            @Override
                            public void onPlayStreamBegin(String taskId, String channel, int sampleRate, int channels, String format) {
                                if (!"media".equalsIgnoreCase(channel) && !"music".equalsIgnoreCase(channel)) {
                                    assistantState = "speaking";
                                }
                                audioEngine.beginStream(taskId, channel, sampleRate, channels);
                                syncHardwareAndMedia();
                                notifyUi();
                            }

                            @Override
                            public void onPlayStreamChunk(String taskId, long seq, byte[] pcmBytes) {
                                audioEngine.writeStreamChunk(taskId, pcmBytes);
                            }

                            @Override
                            public void onPlayStreamEnd(String taskId) {
                                audioEngine.endStream(taskId);
                            }

                            @Override
                            public NorthboundSession.StopPlaybackResult onStopPlayback(String taskId, boolean flush, String reason) {
                                NorthboundSession.StopPlaybackResult res = audioEngine.stopStream(taskId);
                                if (!audioEngine.hasActiveMediaPlayback() && !audioEngine.hasActiveVoicePlayback()) {
                                    acousticGuard.onPlaybackStopped();
                                    assistantState = "idle";
                                }
                                syncHardwareAndMedia();
                                notifyUi();
                                return res;
                            }

                            @Override
                            public void onKwsConfigUpdated(double threshold, double score, List<String> keywords) {
                                // P1-2: Mobile KWS sensitivity guard already executed inside NorthboundSession
                                // BEFORE JNI reload, persistence, and receipt emission (single JNI reload).
                                float nextThr = (float) threshold;
                                float nextSc = (float) score;
                                if (Math.abs(nextThr - config.getKwsThreshold()) > 0.005f
                                        || Math.abs(nextSc - config.getKwsScore()) > 0.02f) {
                                    config.saveAcoustics(
                                            config.isUseVoiceCommAec(),
                                            config.isSoftwareAecEnabled(),
                                            config.getUplinkGain(),
                                            nextThr,
                                            nextSc);
                                }
                                NorthboundSession cur = activeSession;
                                if (cur != null) {
                                    config.setConfigV2StateJson(cur.exportPersistedConfigStateJson());
                                }
                                notifyUi();
                            }

                            @Override
                            public void onConfigBlockApplied(String block, Map<String, Object> values) {
                                NorthboundSession cur = activeSession;
                                if (cur != null) {
                                    config.setConfigV2StateJson(cur.exportPersistedConfigStateJson());
                                }
                                if ("kws".equals(block)) {
                                    // P1-2: Guarded effective threshold/score already applied to LocalKwsEngine,
                                    // session state, configBlocks["kws"], and config_receipt by NorthboundSession.
                                    float nextThr = (float) MiniJson.getDouble(values, "threshold", config.getKwsThreshold());
                                    float nextSc = (float) MiniJson.getDouble(values, "score", config.getKwsScore());
                                    if (Math.abs(nextThr - config.getKwsThreshold()) > 0.005f
                                            || Math.abs(nextSc - config.getKwsScore()) > 0.02f) {
                                        config.saveAcoustics(
                                                config.isUseVoiceCommAec(),
                                                config.isSoftwareAecEnabled(),
                                                config.getUplinkGain(),
                                                nextThr,
                                                nextSc);
                                    }
                                    notifyUi();
                                }
                                // Note: "acoustics" (config_block_acoustics) is intentionally NOT advertised by
                                // NorthboundSession — Android manages local AEC/uplink gain via GatewayConfig, while
                                // hm-core owns per-unit volume_cap clamping and mic_gain_offset_db wake calibration.
                            }

                            @Override
                            public NorthboundSession.AudioEqApplyResult onAudioEqRequested(
                                    String curve, List<Object> bands, String source) {
                                // Core's output tone reaches the device ONLY through an honest
                                // device application (issue #40): the receipt's active_values say
                                // what really renders; no fake confirmations.
                                HardwareAdapter hw = hardwareAdapter;
                                if (hw == null) {
                                    return NorthboundSession.AudioEqApplyResult.failure(
                                            "audio_eq_unsupported", "no hardware adapter");
                                }
                                NorthboundSession.AudioEqApplyResult res = hw.applyCoreAudioEq(curve, bands);
                                appendLog("EQ", String.format(Locale.US,
                                        "core audio_eq curve=%s source=%s applied=%s%s",
                                        curve, source, res.applied,
                                        res.detail != null ? " detail=" + res.detail : ""));
                                notifyUi();
                                return res;
                            }

                            @Override
                            public void onOtaUpgradeRequested(String url, String sha256Hex, long versionCode) {
                                // Enqueue on the hm-ota worker (never blocks the reader thread);
                                // validation + busy guard + all ota_progress reporting live there.
                                OtaUpgradeManager mgr = otaManager;
                                if (mgr != null) {
                                    mgr.onCommand(url, sha256Hex, versionCode);
                                } else {
                                    appendLog("OTA", "dropped ota_upgrade (manager not constructed)");
                                }
                            }

                            @Override
                            public void onProtocolFrameLog(String direction, String frameType, String rawJson) {
                                if ("audio_chunk".equals(frameType) || "near_end_presence".equals(frameType) || "play_chunk".equals(frameType)) {
                                    return;
                                }
                                String safeJson = NorthboundSession.redactSensitiveFrameJson(rawJson);
                                String summary = safeJson.length() > 140 ? safeJson.substring(0, 140) + "..." : safeJson;
                                appendLog(direction, frameType + " " + summary);
                            }
                        });

                // Restore persisted config_apply_v2 state_revision, per-block block_generation,
                // active_values, and duplex mode across reconnects BEFORE sending hello/config_state.
                session.restorePersistedConfigStateJson(config.getConfigV2StateJson());
                boolean aecOn = audioEngine.isHardwareAecEnabled() || config.isSoftwareAecEnabled();
                session.setAecActive(aecOn);
                session.setAecTailMs(aecOn ? 160 : 0);
                session.setInitialMuted(desiredMuted);
                session.setInitialVolumeLinear(audioEngine.getCurrentHardwareVolumeLinear());
                HardwareAdapter hwForHello = hardwareAdapter;
                if (hwForHello != null && hwForHello.supportsBluetoothSink()) {
                    session.setBluetoothSinkSupported(true);
                    session.setInitialBluetoothState(
                            hwForHello.isBluetoothSinkEnabled(),
                            hwForHello.isBluetoothSinkConnected(),
                            hwForHello.getBluetoothSinkPeerName(),
                            hwForHello.isBluetoothSinkDiscoverable());
                } else {
                    session.setBluetoothSinkSupported(false);
                }
                if (session.getBlockGeneration("kws") == 0L
                        || DeviceRoutingPolicy.isDot2DefaultKwsSensitivity(
                                session.getKwsThreshold(), session.getKwsScore())) {
                    session.setKwsSensitivity(config.getKwsThreshold(), config.getKwsScore());
                }
                session.setAuthToken(authToken);
                session.setLocalOfflineKwsReady(kwsEngine != null && kwsEngine.isProcessReady());
                session.attachLocalKwsEngine(kwsEngine);
                // gateway_vad capability + facts ride the hello only when the pinned model is
                // verified and the engine is published; a connect before that honestly omits it.
                if (gatewayVadReady && vadEngine != null) {
                    session.setGatewayVadAdvertised(true);
                    session.attachLocalVadEngine(vadEngine);
                }
                // ota_self_install rides the Hello whenever the OTA manager exists (constructed
                // in onCreate); Core gates ota_upgrade on this, same advertisement pattern as
                // gateway_vad.
                session.setOtaSelfInstallAdvertised(otaManager != null);
                // Contract v0.36: the numeric gateway package versionCode rides the Hello
                // (gateway_version_code, additive optional integer). Core derives OTA "done"
                // from this readback on the post-install reconnect; without it the loop can
                // install+reboot but never leaves awaiting_reboot. Same PackageManager query
                // the updater uses.
                session.setGatewayVersionCode(AppUpdater.getCurrentVersionCode(this));
                boolean isLoopbackCore = DeviceRoutingPolicy.isLoopbackHost(host)
                        || (socket.getInetAddress() != null && socket.getInetAddress().isLoopbackAddress());
                session.setSameHostLoopback(isLoopbackCore);
                session.setSntpClockSync(sntpClockSync);
                activeSession = session;
                session.sendHello();

                while (serviceRunning && !socket.isClosed()) {
                    try {
                        String line = reader.readLine(CoreApiClient.MAX_NORTHBOUND_FRAME_CHARS);
                        if (line == null) {
                            break;
                        }
                        try {
                            session.handleIncomingLine(line);
                        } catch (IllegalArgumentException badJson) {
                            appendLog("WARN", "Ignored malformed frame: " + badJson.getMessage());
                        }
                    } catch (SocketTimeoutException idleTimeout) {
                        // Check half-open TX write stall even when mic capture is inactive
                        TwoTierOutboundTransport tx = activeTxTransport;
                        if (tx != null) {
                            tx.checkWriteStall();
                        }
                        if (socket.isClosed()) {
                            break;
                        }
                        // Send honest lightweight keepalive probe to verify half-open socket
                        try {
                            String kh = session.currentEchoHealth();
                            String kr = "healthy".equals(kh) ? "keepalive_ok" : "aec_disabled";
                            session.sendEchoHealth(kh, 0L, kr);
                        } catch (IOException probeErr) {
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                boolean wasIntentional = intentionalReconnect.getAndSet(false);
                connected = false;
                if (!wasIntentional) {
                    // MG-P0-01/02: A Voice Gateway profile (!config.isManageOnly()) MUST stay in
                    // Voice Gateway reconnect mode on transient :8932 disconnect and NEVER silently
                    // morph into Manage-Only mode or hijack a sibling speaker.
                    consecutiveFailures++;
                    connectionStatus = "Reconnecting (" + host + ")";
                    appendLog("NET", "Disconnected [" + host + ":" + port + "]: " + e.getClass().getSimpleName());
                    updateNotification("Reconnecting...");
                    syncHardwareAndMedia();
                    notifyUi();

                    if (consecutiveFailures >= 1) {
                        tryProfileFailover();
                        String afterHost = config.getCoreHost();
                        if (afterHost != null && !afterHost.isEmpty() && !afterHost.equalsIgnoreCase(host)) {
                            consecutiveFailures = 0;
                            skipBackoff = true;
                        }
                    }
                } else {
                    skipBackoff = true;
                    appendLog("NET", "Reconnecting to " + config.getCoreHost() + ":" + config.getCorePort());
                }
            } finally {
                connected = false;
                activeSession = null;
                closeActiveSocket();
                audioEngine.stopAndFlush();
                acousticGuard.reset();
            }

            if (serviceRunning) {
                if (skipBackoff || intentionalReconnect.getAndSet(false)) {
                    Thread.interrupted(); // clear interrupt flag from reloadConfigAndReconnect()
                    continue; // Immediate reconnect on explicit user switch
                }
                long backoffMs = rejectedUnauthorized[0]
                        ? 60_000L
                        : Math.min(8000L, 1500L + (long) consecutiveFailures * 1000L);
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ignored) {
                    // Interrupted intentionally to reconnect immediately
                    Thread.interrupted();
                }
            }
        }
    }

    private void sendAsync(Runnable task) {
        try {
            ioExecutor.execute(task);
        } catch (Throwable ignored) {
        }
    }

    private synchronized void appendLog(String tag, String message) {
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
        String entry = sdf.format(new Date()) + " [" + tag + "] " + message;
        while (protocolLogs.size() >= MAX_LOG_LINES) {
            protocolLogs.pollFirst();
        }
        protocolLogs.addLast(entry);
    }

    private void notifyUi() {
        UiTelemetryListener l = uiListener;
        if (l != null) {
            l.onTelemetryUpdated();
        }
        pushFloatingPetTelemetry();
    }

    private void startInForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel chan = new NotificationChannel(
                    CHANNEL_ID,
                    "Home Mate Voice Gateway",
                    NotificationManager.IMPORTANCE_LOW);
            chan.setDescription("Keeps Home Mate offline KWS and voice gateway active");
            nm.createNotificationChannel(chan);
        }
        Notification notification = buildNotification(
                connected ? ("Online · " + config.getCoreHost()) : "Connecting to Home Mate Core...");
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                boolean wantsMicFgs = hasRecordAudioPermission() && !fromBootRestricted;
                int fgsType = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (wantsMicFgs) {
                    fgsType |= android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIFICATION_ID, notification, fgsType);
                micFgsGranted = wantsMicFgs;
            } else if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                micFgsGranted = hasRecordAudioPermission();
            } else {
                startForeground(NOTIFICATION_ID, notification);
                micFgsGranted = hasRecordAudioPermission();
            }
        } catch (SecurityException se) {
            micFgsGranted = false;
            appendLog("FGS", "Microphone FGS restricted (" + se.getMessage() + "), falling back to mediaPlayback");
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notification,
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
            } catch (Throwable fatal) {
                appendLog("FGS", "Unable to enter foreground: " + fatal.getMessage());
                stopSelf();
            }
        } catch (Throwable t) {
            micFgsGranted = false;
            appendLog("FGS", "startForeground failed: " + t.getMessage());
            stopSelf();
        }
    }

    public void refreshNotificationLanguage() {
        updateNotification(lastNotificationStatusText);
    }

    private void updateNotification(String statusText) {
        lastNotificationStatusText = statusText != null ? statusText : lastNotificationStatusText;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            try {
                nm.notify(NOTIFICATION_ID, buildNotification(lastNotificationStatusText));
            } catch (Throwable ignored) {
            }
        }
    }

    private Notification buildNotification(String statusText) {
        lastNotificationStatusText = statusText != null ? statusText : lastNotificationStatusText;
        Intent launchIntent = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, launchIntent, flags);

        Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setContentTitle("Home Mate")
                .setContentText(lastNotificationStatusText)
                .setSmallIcon(R.drawable.ic_stat_home_mate)
                .setContentIntent(contentIntent)
                .setOngoing(true);

        if (floatingPetDismissedViaOverlay && shouldAllowFloatingPetByDevice()) {
            Intent summonIntent = new Intent(this, GatewayService.class);
            summonIntent.setAction(ACTION_SUMMON_FLOATING_PET);
            PendingIntent summonPi = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ? PendingIntent.getForegroundService(this, 8933, summonIntent, flags)
                    : PendingIntent.getService(this, 8933, summonIntent, flags);
            String summonLabel = I18n.t(config != null ? config.getLanguage() : I18n.LANG_ZH, "pet_notif_summon");
            builder.addAction(R.drawable.ic_stat_home_mate, summonLabel, summonPi);
        }

        if (mediaSessionController != null && mediaSessionController.getSessionToken() != null
                && (audioEngine != null && audioEngine.hasActiveMediaPlayback())) {
            builder.setStyle(new Notification.MediaStyle()
                    .setMediaSession(mediaSessionController.getSessionToken()));
        }
        return builder.build();
    }

    @SuppressWarnings("deprecation")
    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HomeMateGateway:VoiceLoop");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Throwable ignored) {
        }
        try {
            Context appCtx = getApplicationContext();
            WifiManager wm = appCtx != null
                    ? (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE)
                    : null;
            if (wm != null && wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "HomeMateGateway:WifiPerf");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        } finally {
            wakeLock = null;
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        } finally {
            wifiLock = null;
        }
    }
}
