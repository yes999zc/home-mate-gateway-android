// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.device.r1;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Triggers stock Phicomm R1 {@code EchoService}'s built-in {@code uid=system}
 * {@code PlayerVisualizer(0)} during Home Mate music playback on unrooted stock firmware.
 *
 * How it works (verified against stock firmware V30.1.1.3448):
 * - Stock {@code EchoService} ({@code com.phicomm.speaker.player}, running as {@code uid=system})
 *   holds SELinux permission to write continuous 24-bit RGB frames to
 *   {@code /sys/class/leds/multi_leds0/led_color} via {@code libledLight-jni.so}.
 * - Its {@code PlayerVisualizer(0)} attaches Android's read-only {@code Visualizer} to global
 *   audio mix session {@code 0}, capturing live FFT amplitude from Home Mate's {@code AudioTrack}
 *   and rendering silky-smooth continuous HSB color transitions + real-time amplitude brightness.
 * - {@code EchoService} activates {@code PlayerVisualizer(0)} whenever {@code NetPlayer4} is
 *   playing an {@code itemType=0} stream (and {@code NetPlayer4} never steals AudioFocus).
 * - This bridge serves a minimal loopback-only ({@code 127.0.0.1}) digital-silence PCM WAV so
 *   AudioFlinger mixes pure digital zeroes (+0.0 dB, zero audible noise) while {@code EchoService}
 *   drives smooth hardware RGB lighting. On pause/stop/voice wake, {@code stopVisualizer()} sends
 *   {@code PLAYER_CMD_STOP} so {@code EchoService} releases {@code Visualizer(0)} immediately.
 */
public final class R1StockVisualizerBridge {

    private static final String TAG = "HomeMateR1VisBridge";
    private static final int WAV_SAMPLE_RATE = 16000;
    private static final int WAV_CHANNELS = 1;
    private static final int WAV_BITS_PER_SAMPLE = 16;
    // 10-minute silent carrier streamed from a 4 KB zero buffer (zero extra RAM) so typical
    // 3-6 minute songs stay continuously lit without even hitting a single loop boundary.
    private static final int WAV_DURATION_SEC = 600;
    private static final int WAV_DATA_BYTES = WAV_SAMPLE_RATE * WAV_CHANNELS * (WAV_BITS_PER_SAMPLE / 8) * WAV_DURATION_SEC;
    private static final int WAV_TOTAL_BYTES = 44 + WAV_DATA_BYTES;

    private final R1MsgCenterBus bus;
    private final Object lock = new Object();
    private final byte[] wavHeader = R1LightingMath.buildSilentWavHeader(
            WAV_SAMPLE_RATE, WAV_CHANNELS, WAV_BITS_PER_SAMPLE, WAV_DATA_BYTES);

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile int listenPort = -1;
    private volatile boolean serverRunning = false;
    private volatile boolean carrierActive = false;
    private volatile boolean visualizerConfirmed = false;
    private volatile boolean hasCarrierStart = false;
    private volatile long carrierStartMonoMs = 0L;

    public R1StockVisualizerBridge(R1MsgCenterBus bus) {
        this.bus = bus;
    }

    public boolean isCarrierActive() {
        return carrierActive;
    }

    public boolean isVisualizerConfirmed() {
        return carrierActive && visualizerConfirmed;
    }

    public boolean hasCarrierStart() {
        return hasCarrierStart;
    }

    public long getCarrierStartMs() {
        return carrierStartMonoMs;
    }

    /** Called by {@link R1LightController} when EchoService opens/closes light 519 on DOMAIN_LIGHT. */
    public void onStockVisualizerLightState(boolean opened) {
        synchronized (lock) {
            if (!carrierActive) {
                visualizerConfirmed = false;
                return;
            }
            visualizerConfirmed = opened;
        }
        Log.i(TAG, "Stock EchoService PlayerVisualizer light 519 opened=" + opened);
    }

    public boolean startVisualizer(int lumaGain, int chromaGain) {
        int port = ensureLoopbackServerRunning();
        if (port <= 0) {
            return false;
        }
        String url = "http://127.0.0.1:" + port + "/silence.wav";
        String playJson = R1LightingMath.buildVisualizerPlayRequestJson(url);

        synchronized (lock) {
            if (carrierActive) {
                return true;
            }
            carrierActive = true;
            visualizerConfirmed = false;
            carrierStartMonoMs = System.nanoTime() / 1_000_000L;
            hasCarrierStart = true;
        }

        // Configure stock PlayerVisualizer for smooth continuous HSB drift + normalized FFT brightness.
        bus.sendMessage(R1LightingMath.DOMAIN_PLAYER, R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_ONOFF, 1);
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_LUMA,
                R1LightingMath.clampPercent(lumaGain, 0, 100));
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_CHROMA,
                R1LightingMath.clampPercent(chromaGain, 1, 100));
        bus.sendMessage(R1LightingMath.DOMAIN_PLAYER, R1LightingMath.PLAYER_CMD_MUSIC_LIGHT_MODE, 0);

        // Single-cycle repeat so long songs/playlists stay smoothly lit without interruption.
        bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_PLAY_MODE,
                0,
                Integer.valueOf(R1LightingMath.PLAY_MODE_SINGLE_CYCLE));

        boolean ok = bus.sendMessage(
                R1LightingMath.DOMAIN_PLAYER,
                R1LightingMath.PLAYER_CMD_PLAY_LIST_INDEX,
                0,
                playJson);
        if (!ok) {
            synchronized (lock) {
                carrierActive = false;
                visualizerConfirmed = false;
            }
        }
        Log.i(TAG, "Started stock PlayerVisualizer carrier -> " + ok + " (" + url + ")");
        return ok;
    }

    public void stopVisualizer() {
        boolean wasActive;
        synchronized (lock) {
            wasActive = carrierActive;
            carrierActive = false;
            visualizerConfirmed = false;
            hasCarrierStart = false;
        }
        if (wasActive) {
            bus.sendMessage(R1LightingMath.DOMAIN_PLAYER, R1LightingMath.PLAYER_CMD_STOP, -1);
            Log.i(TAG, "Stopped stock PlayerVisualizer carrier");
        }
    }

    public void shutdown() {
        stopVisualizer();
        ServerSocket ss;
        synchronized (lock) {
            serverRunning = false;
            ss = serverSocket;
            serverSocket = null;
            listenPort = -1;
            acceptThread = null;
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
    }

    private int ensureLoopbackServerRunning() {
        synchronized (lock) {
            if (serverRunning && serverSocket != null && !serverSocket.isClosed() && listenPort > 0) {
                return listenPort;
            }
            try {
                ServerSocket ss = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
                serverSocket = ss;
                listenPort = ss.getLocalPort();
                serverRunning = true;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        runAcceptLoop(ss);
                    }
                }, "hm-r1-vis-wav");
                t.setDaemon(true);
                acceptThread = t;
                t.start();
                Log.i(TAG, "Loopback silent WAV server bound to 127.0.0.1:" + listenPort);
                return listenPort;
            } catch (Throwable t) {
                Log.w(TAG, "Failed to bind loopback WAV server: " + t.getMessage());
                serverRunning = false;
                listenPort = -1;
                return -1;
            }
        }
    }

    private void runAcceptLoop(ServerSocket ss) {
        while (serverRunning && !ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                Thread worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        serveClient(client);
                    }
                }, "hm-r1-vis-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (serverRunning) {
                    Log.d(TAG, "Loopback WAV accept loop ended: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void serveClient(Socket client) {
        try {
            client.setSoTimeout(4000);
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = br.readLine();
            if (reqLine == null || reqLine.trim().isEmpty()) {
                return;
            }
            boolean isHead = reqLine.toUpperCase(Locale.US).startsWith("HEAD ");
            long rangeStart = 0L;
            long rangeEnd = WAV_TOTAL_BYTES - 1L;
            boolean hasRange = false;
            boolean rangeInvalid = false;
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("range: bytes=")) {
                    long[] parsed = R1LightingMath.parseHttpByteRange(line, WAV_TOTAL_BYTES);
                    if (parsed != null) {
                        rangeStart = parsed[0];
                        rangeEnd = parsed[1];
                        hasRange = true;
                        rangeInvalid = false;
                    } else {
                        rangeInvalid = true;
                    }
                }
            }

            OutputStream out = client.getOutputStream();
            if (rangeInvalid) {
                String resp416 = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                        + "Content-Range: bytes */" + WAV_TOTAL_BYTES + "\r\n"
                        + "Content-Length: 0\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(resp416.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            long contentLen = (rangeEnd - rangeStart) + 1L;
            StringBuilder hdr = new StringBuilder();
            if (hasRange) {
                hdr.append("HTTP/1.1 206 Partial Content\r\n");
                hdr.append("Content-Range: bytes ").append(rangeStart).append('-')
                        .append(rangeEnd).append('/').append(WAV_TOTAL_BYTES).append("\r\n");
            } else {
                hdr.append("HTTP/1.1 200 OK\r\n");
            }
            hdr.append("Content-Type: audio/wav\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            hdr.append("Content-Length: ").append(contentLen).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));

            if (!isHead) {
                long pos = rangeStart;
                if (pos < wavHeader.length) {
                    int hdrOff = (int) pos;
                    int hdrLen = (int) Math.min(wavHeader.length - hdrOff, contentLen);
                    out.write(wavHeader, hdrOff, hdrLen);
                    pos += hdrLen;
                }
                byte[] zeros = new byte[4096];
                while (pos <= rangeEnd) {
                    int chunk = (int) Math.min(zeros.length, (rangeEnd - pos) + 1L);
                    out.write(zeros, 0, chunk);
                    pos += chunk;
                }
            }
            out.flush();
        } catch (IOException ignored) {
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }
}
