// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Phicomm R1 Bluetooth A2DP Sink, DLNA Media Renderer, and AirPlay Receiver Controller.
 *
 * Reuses the stock {@code com.phicomm.speaker.player} ({@code EchoService}) system process via
 * {@link R1MsgCenterBus} so Bluetooth 4.2 A2DP Sink, Platinum DLNA Renderer, and Shairport AirPlay
 * all work out-of-the-box without root or duplicating heavyweight media stacks, while adding:
 * - One-tap / triple-click / API toggle for BT + DLNA + AirPlay discovery & playback
 * - Optional standby mode (event-driven re-arm only if EchoService actually stops, avoiding 70s restart blips)
 * - Clean audio-focus coordination with Home Mate voice wake, TTS replies, and local retreat words
 */
public final class R1ExternalMediaController {

    private static final String TAG = "HomeMateR1ExtMedia";
    private static final String ACTION_A2DP_SINK_CONN =
            "android.bluetooth.a2dp.sink.profile.action.CONNECTION_STATE_CHANGED";
    private static final String ACTION_A2DP_SINK_PLAY =
            "android.bluetooth.a2dp.sink.profile.action.PLAYING_STATE_CHANGED";
    private static final long SCAN_MODE_WATCHDOG_MS = 30_000L;

    public interface StatusListener {
        void onExternalMediaStateChanged(String modeSummary);
        void onExternalStandbyArmed();
        void onBluetoothSinkStateChanged(boolean enabled, boolean connected, String peerName, boolean discoverable);
    }

    private final R1MsgCenterBus bus;
    private final R1LightingMath.ExternalMediaState state = new R1LightingMath.ExternalMediaState();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Context appContext;
    private StatusListener statusListener;
    private boolean receiverRegistered = false;
    private final Object carrierGraceLock = new Object();
    private volatile boolean internalVisualizerCarrierActive = false;
    private boolean visualizerCarrierGraceActive = false;
    private long visualizerCarrierGraceUntilNs = 0L;

    private static long monotonicMs() {
        return System.nanoTime() / 1_000_000L;
    }

    private boolean isIgnoringCarrierEchoEvents() {
        if (internalVisualizerCarrierActive) {
            return true;
        }
        synchronized (carrierGraceLock) {
            if (!visualizerCarrierGraceActive) {
                return false;
            }
            if ((visualizerCarrierGraceUntilNs - System.nanoTime()) > 0L) {
                return true;
            }
            visualizerCarrierGraceActive = false;
            return false;
        }
    }

    /**
     * Passive Bluetooth scan-mode watchdog (runs every 30s while standby is enabled).
     *
     * Never restarts an active receiver: if BluetoothAdapter reports
     * SCAN_MODE_CONNECTABLE_DISCOVERABLE (23), this is a zero-cost no-op. If EchoService's
     * 90s timer or BtMonitor dropped Bluetooth back to SCAN_MODE_NONE (20) while no external
     * client is connected/playing, schedules an event-driven re-arm so Phicomm_R1_xxxx stays
     * reliably discoverable alongside AirPlay & DLNA.
     */
    private final Runnable scanModeWatchdogTask = new Runnable() {
        @Override
        public void run() {
            boolean shouldCheck;
            synchronized (state) {
                shouldCheck = state.standbyEnabled
                        && !internalVisualizerCarrierActive
                        && !state.bluetoothConnected
                        && !state.externalClientBusy
                        && !state.externalPlayerPlaying
                        && !state.pausedForVoiceTurn;
            }
            if (shouldCheck) {
                try {
                    BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
                    if (ba != null && ba.isEnabled()) {
                        int mode = ba.getScanMode();
                        if (mode != BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                            Log.i(TAG, "Watchdog detected BT scanMode=" + mode + " (!=23); scheduling standby re-arm");
                            synchronized (state) {
                                state.receiverActive = false;
                                state.discoveryActive = false;
                            }
                            scheduleStandbyRearmIfNeeded();
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            synchronized (state) {
                if (state.standbyEnabled) {
                    handler.postDelayed(this, SCAN_MODE_WATCHDOG_MS);
                }
            }
        }
    };

    /**
     * Event-driven standby re-arm task.
     *
     * Runs ONLY after stock {@code EchoService} reports that its external receiver actually stopped
     * ({@code DOMAIN_DEVICE_STATUS_SYNC / arg1=52 -> false}), BT scan mode dropped from 23, or after
     * A2DP disconnect — never tearing down an active BT/AirPlay/DLNA session.
     */
    private final Runnable rearmStandbyTask = new Runnable() {
        @Override
        public void run() {
            long now = monotonicMs();
            synchronized (state) {
                if (internalVisualizerCarrierActive || !state.shouldRearmNow(now)) {
                    return;
                }
                state.markArmAttempt(now);
            }
            boolean ok = bus.sendMessage(
                    R1LightingMath.DOMAIN_BLUETOOTH_EXTERNAL,
                    R1LightingMath.EXTERNAL_CMD_START_WAIT,
                    -1);
            if (ok) {
                synchronized (state) {
                    state.discoveryActive = true;
                    state.receiverActive = true;
                }
                notifyStandbyArmed();
            }
            Log.i(TAG, "Re-armed external BT/DLNA/AirPlay receiver after EchoService stop -> " + ok);
            notifyStatusChanged();
        }
    };

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) {
                return;
            }
            String action = intent.getAction();
            if (ACTION_A2DP_SINK_CONN.equals(action)) {
                int btState = intent.getIntExtra("android.bluetooth.profile.extra.STATE", -1);
                BluetoothDevice dev = intent.getParcelableExtra("android.bluetooth.device.extra.DEVICE");
                String devName = "";
                try {
                    devName = (dev != null && dev.getName() != null) ? dev.getName() : "";
                } catch (SecurityException ignored) {
                }
                if (btState == 2) { // STATE_CONNECTED
                    state.onBluetoothConnected(devName);
                    handler.removeCallbacks(rearmStandbyTask);
                    Log.i(TAG, "Bluetooth A2DP Sink connected: " + devName);
                } else if (btState == 0) { // STATE_DISCONNECTED
                    state.onBluetoothDisconnected();
                    Log.i(TAG, "Bluetooth A2DP Sink disconnected");
                    scheduleStandbyRearmIfNeeded();
                }
                notifyStatusChanged();
            } else if (ACTION_A2DP_SINK_PLAY.equals(action)) {
                int playState = intent.getIntExtra("android.bluetooth.profile.extra.STATE", -1);
                // BluetoothA2dpSink.STATE_PLAYING == 10
                boolean playing = (playState == 10);
                state.onBluetoothPlayingChanged(playing);
                if (playing) {
                    handler.removeCallbacks(rearmStandbyTask);
                }
                notifyStatusChanged();
            } else if (BluetoothAdapter.ACTION_SCAN_MODE_CHANGED.equals(action)) {
                int scanMode = intent.getIntExtra(BluetoothAdapter.EXTRA_SCAN_MODE, -1);
                if (scanMode != BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
                    boolean needsRearm = false;
                    synchronized (state) {
                        if (state.standbyEnabled && !internalVisualizerCarrierActive
                                && !state.bluetoothConnected && !state.externalClientBusy
                                && !state.externalPlayerPlaying && !state.pausedForVoiceTurn) {
                            state.receiverActive = false;
                            state.discoveryActive = false;
                            needsRearm = true;
                        }
                    }
                    if (needsRearm) {
                        Log.i(TAG, "BT scanMode changed to " + scanMode + " while standby active; scheduling re-arm");
                        scheduleStandbyRearmIfNeeded();
                    }
                }
                notifyStatusChanged();
            }
        }
    };

    public R1ExternalMediaController(R1MsgCenterBus bus) {
        this.bus = bus;
    }

    public void attach(Context context, boolean keepStandby, StatusListener listener) {
        this.appContext = context != null ? context.getApplicationContext() : null;
        this.statusListener = listener;
        synchronized (state) {
            state.standbyEnabled = keepStandby;
        }

        if (appContext != null && !receiverRegistered) {
            try {
                IntentFilter filter = new IntentFilter();
                filter.addAction(ACTION_A2DP_SINK_CONN);
                filter.addAction(ACTION_A2DP_SINK_PLAY);
                filter.addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED);
                appContext.registerReceiver(btReceiver, filter);
                receiverRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to register A2DP Sink receiver: " + t.getMessage());
            }
        }

        bus.registerReceiver(R1LightingMath.DOMAIN_DEVICE_STATUS_SYNC, new R1MsgCenterBus.MsgListener() {
            @Override
            public void onMessage(int what, int arg1, int arg2, Object unwrappedPayload) {
                Boolean boolPayload = unwrapBooleanPayload(unwrappedPayload);
                if (boolPayload == null) {
                    return;
                }
                if (arg1 == R1LightingMath.DEVICE_STATUS_MUSIC_STATE) {
                    if (isIgnoringCarrierEchoEvents()) {
                        return;
                    }
                    boolean playing = boolPayload.booleanValue();
                    state.onEchoMusicStateChanged(playing);
                    if (playing) {
                        handler.removeCallbacks(rearmStandbyTask);
                    }
                    notifyStatusChanged();
                } else if (arg1 == R1LightingMath.DEVICE_STATUS_EXTERNAL_WAIT_STATE) {
                    boolean active = boolPayload.booleanValue();
                    state.onEchoExternalWaitChanged(active);
                    if (active) {
                        handler.removeCallbacks(rearmStandbyTask);
                        notifyStandbyArmed();
                    } else if (!internalVisualizerCarrierActive) {
                        scheduleStandbyRearmIfNeeded();
                    }
                    notifyStatusChanged();
                }
            }
        });

        bus.registerReceiver(R1LightingMath.DOMAIN_PLAYER_RESPONSE, new R1MsgCenterBus.MsgListener() {
            @Override
            public void onMessage(int what, int arg1, int arg2, Object unwrappedPayload) {
                if (isIgnoringCarrierEchoEvents()) {
                    return;
                }
                if (arg1 == 18 && unwrappedPayload instanceof String) {
                    String json = (String) unwrappedPayload;
                    if (json.contains(":1")) {
                        state.onEchoMusicStateChanged(true);
                        handler.removeCallbacks(rearmStandbyTask);
                    } else if (json.contains(":0") || json.contains(":2")) {
                        state.onEchoMusicStateChanged(false);
                    }
                    notifyStatusChanged();
                } else if (arg1 == 4) {
                    state.onEchoMusicStateChanged(false);
                    notifyStatusChanged();
                }
            }
        });

        // Observe EchoService EasyPlayer enterBusy/exitBusy (DOMAIN_LIGHT 255 OPEN/CLOSE).
        // Home Mate never opens 255 itself, so 255 is exclusively EchoService's active external
        // client indicator across BT, DLNA, and AirPlay (covering preparing, playing, and paused).
        bus.registerReceiver(R1LightingMath.DOMAIN_LIGHT, new R1MsgCenterBus.MsgListener() {
            @Override
            public void onMessage(int what, int arg1, int arg2, Object unwrappedPayload) {
                if (arg1 != R1LightingMath.LIGHT_ID_EXTERNAL_CONNECT_PLAYING) {
                    return;
                }
                if (arg2 == R1LightingMath.LIGHT_ACTION_OPEN) {
                    state.onEchoExternalClientBusyChanged(true);
                    handler.removeCallbacks(rearmStandbyTask);
                    Log.i(TAG, "EchoService external client active (DLNA/AirPlay/BT); suppressing standby re-arm");
                    notifyStatusChanged();
                } else if (arg2 == R1LightingMath.LIGHT_ACTION_CLOSE) {
                    state.onEchoExternalClientBusyChanged(false);
                    Log.i(TAG, "EchoService external client exited; scheduling standby re-arm if idle");
                    scheduleStandbyRearmIfNeeded();
                    notifyStatusChanged();
                }
            }
        });

        if (keepStandby) {
            startExternalConnect(true);
        }
    }

    private static Boolean unwrapBooleanPayload(Object payload) {
        if (payload instanceof Boolean) {
            return (Boolean) payload;
        }
        if (payload instanceof Integer) {
            return Boolean.valueOf(((Integer) payload).intValue() != 0);
        }
        return null;
    }

    /**
     * Activates Phicomm R1 Bluetooth A2DP Sink + DLNA Media Renderer + AirPlay Receiver
     * through stock {@code EchoService}.
     *
     * Avoids tearing down/restarting an already-active external receiver so BT/DLNA/AirPlay
     * sessions and idle LEDs stay blip-free.
     */
    public boolean startExternalConnect(boolean keepStandby) {
        handler.removeCallbacks(rearmStandbyTask);
        handler.removeCallbacks(scanModeWatchdogTask);
        if (keepStandby) {
            handler.postDelayed(scanModeWatchdogTask, SCAN_MODE_WATCHDOG_MS);
        }
        synchronized (state) {
            state.standbyEnabled = keepStandby;
            if (state.receiverActive || state.bluetoothConnected || state.externalClientBusy || state.externalPlayerPlaying) {
                Log.i(TAG, "startExternalConnect(standby=" + keepStandby + ") skipped restart: receiver already active");
                notifyStatusChanged();
                return true;
            }
            state.markArmAttempt(monotonicMs());
        }
        boolean ok = bus.sendMessage(
                R1LightingMath.DOMAIN_BLUETOOTH_EXTERNAL,
                R1LightingMath.EXTERNAL_CMD_START_WAIT,
                -1);
        synchronized (state) {
            state.discoveryActive = ok;
            state.receiverActive = ok;
        }
        if (ok) {
            notifyStandbyArmed();
        }
        Log.i(TAG, "startExternalConnect(BT+DLNA+AirPlay, standby=" + keepStandby + ") -> " + ok);
        notifyStatusChanged();
        return ok;
    }

    /** Stops Bluetooth A2DP Sink / DLNA / AirPlay playback & discovery and releases audio. */
    public boolean stopExternalConnect() {
        state.onExternalStopped();
        handler.removeCallbacks(rearmStandbyTask);
        handler.removeCallbacks(scanModeWatchdogTask);
        boolean ok = bus.sendMessage(
                R1LightingMath.DOMAIN_BLUETOOTH_EXTERNAL,
                R1LightingMath.EXTERNAL_CMD_STOP,
                -1);
        Log.i(TAG, "stopExternalConnect -> " + ok);
        notifyStatusChanged();
        return ok;
    }

    public boolean toggleExternalConnect() {
        if (isExternalModeActive()) {
            return stopExternalConnect();
        }
        return startExternalConnect(true);
    }

    private void scheduleStandbyRearmIfNeeded() {
        if (!state.canScheduleStandbyRearm()) {
            return;
        }
        handler.removeCallbacks(rearmStandbyTask);
        handler.postDelayed(rearmStandbyTask, R1LightingMath.EXTERNAL_REARM_DELAY_MS);
    }

    public boolean isKeepStandbyEnabled() {
        synchronized (state) {
            return state.standbyEnabled;
        }
    }

    public void setInternalVisualizerCarrierActive(boolean active) {
        this.internalVisualizerCarrierActive = active;
        if (active) {
            synchronized (carrierGraceLock) {
                this.visualizerCarrierGraceActive = false;
                this.visualizerCarrierGraceUntilNs = 0L;
            }
            handler.removeCallbacks(rearmStandbyTask);
        } else {
            // Suppress late NetPlayer4 stop/state IPC events for 1.5s after stopping the silent carrier.
            synchronized (carrierGraceLock) {
                this.visualizerCarrierGraceUntilNs = System.nanoTime() + 1_500_000_000L;
                this.visualizerCarrierGraceActive = true;
            }
            synchronized (state) {
                state.receiverActive = false;
                state.discoveryActive = false;
                state.externalPlayerPlaying = false;
                state.clearArmAttempt();
            }
            // Home Mate music ended; if Bluetooth standby toggle is ON, re-arm BT/DLNA/AirPlay cleanly.
            scheduleStandbyRearmIfNeeded();
        }
    }

    public boolean isBluetoothSinkEnabled() {
        synchronized (state) {
            return state.standbyEnabled || state.bluetoothConnected;
        }
    }

    public boolean isBluetoothSinkConnected() {
        synchronized (state) {
            return state.bluetoothConnected;
        }
    }

    public String getBluetoothSinkPeerName() {
        synchronized (state) {
            return state.connectedBtDeviceName != null ? state.connectedBtDeviceName : "";
        }
    }

    public boolean isBluetoothSinkDiscoverable() {
        synchronized (state) {
            if (!state.standbyEnabled && !state.discoveryActive) {
                return false;
            }
        }
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba != null && ba.isEnabled()) {
                return ba.getScanMode() == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
            }
        } catch (Throwable ignored) {
        }
        synchronized (state) {
            return state.discoveryActive;
        }
    }

    public boolean isExternalModeActive() {
        return state.isExternalModeActive();
    }

    public boolean isExternalPlaybackActive() {
        return state.isExternalPlaybackActive();
    }

    public void pauseExternalForVoice() {
        boolean shouldPause = false;
        synchronized (state) {
            if (state.isExternalPlaybackActive()) {
                state.pausedForVoiceTurn = true;
                shouldPause = true;
            }
        }
        if (shouldPause) {
            bus.sendMessage(R1LightingMath.DOMAIN_PLAYER, R1LightingMath.PLAYER_CMD_PAUSE, -1);
            Log.i(TAG, "Paused external BT/DLNA/AirPlay playback for Home Mate voice turn");
        }
    }

    public void resumeExternalAfterVoice() {
        boolean shouldResume = false;
        synchronized (state) {
            if (state.pausedForVoiceTurn) {
                state.pausedForVoiceTurn = false;
                shouldResume = true;
            }
        }
        if (shouldResume) {
            bus.sendMessage(R1LightingMath.DOMAIN_PLAYER, R1LightingMath.PLAYER_CMD_RESUME, -1);
            Log.i(TAG, "Resumed external BT/DLNA/AirPlay playback after Home Mate voice turn");
        }
    }

    public void stopExternalPlayback() {
        boolean shouldStop = false;
        synchronized (state) {
            state.pausedForVoiceTurn = false;
            if (state.isExternalPlaybackActive()) {
                state.externalPlayerPlaying = false;
                state.bluetoothPlaying = false;
                shouldStop = true;
            }
        }
        if (shouldStop) {
            bus.sendMessage(R1LightingMath.DOMAIN_PLAYER, R1LightingMath.PLAYER_CMD_STOP, -1);
            notifyStatusChanged();
        }
    }

    public String getStatusSummary() {
        String btName = "";
        try {
            BluetoothAdapter ba = BluetoothAdapter.getDefaultAdapter();
            if (ba != null && ba.getName() != null) {
                btName = ba.getName();
            }
        } catch (Throwable ignored) {
        }
        return state.formatStatusSummary(btName);
    }

    public void detach() {
        handler.removeCallbacks(rearmStandbyTask);
        handler.removeCallbacks(scanModeWatchdogTask);
        if (appContext != null && receiverRegistered) {
            try {
                appContext.unregisterReceiver(btReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
    }

    private void notifyStatusChanged() {
        StatusListener l = statusListener;
        if (l != null) {
            l.onExternalMediaStateChanged(getStatusSummary());
            l.onBluetoothSinkStateChanged(
                    isBluetoothSinkEnabled(),
                    isBluetoothSinkConnected(),
                    getBluetoothSinkPeerName(),
                    isBluetoothSinkDiscoverable());
        }
    }

    private void notifyStandbyArmed() {
        StatusListener l = statusListener;
        if (l != null) {
            l.onExternalStandbyArmed();
        }
    }
}
