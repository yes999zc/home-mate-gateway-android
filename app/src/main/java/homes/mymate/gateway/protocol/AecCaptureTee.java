// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.util.Locale;

/**
 * DEV-ONLY hardware AEC measurement tee (issue {@code #40}, section 8 of the design research:
 * "is AudioRecord(VOICE_COMMUNICATION) cleaned by the AK7755EN hardware AEC while the stock
 * player is producing sound?"). Not a production path: never runs unless explicitly started
 * (owner: {@code tools/provision_r1.py --r1-control --aec-probe on}), hard-capped at
 * {@link #CAPTURE_MS}, and writes only to {@code getExternalFilesDir} (readable by
 * {@code adb pull} on an unrooted device, nothing outside the app's own external dir).
 *
 * <p>Three synchronized streams on the capture sample clock:
 * <ul>
 *   <li>{@code mic_aec.wav} — the MAIN {@code VOICE_COMMUNICATION} capture (post hardware AEC
 *       when enabled), pushed by {@code AudioEngine} per 80 ms block;</li>
 *   <li>{@code ref.wav} — the playback reference PCM the gateway writes to the DAC, pushed from
 *       the writer loop (covers the gateway's own playback; a stock-player loopback reference is
 *       NOT observable to the app — the offline script still aligns on it via the raw mic);</li>
 *   <li>{@code mic_raw.wav} — a SECOND concurrent {@code AudioRecord} on {@code MIC} (no
 *       {@code VOICE_COMMUNICATION} preprocessing). Concurrent capture on Android 5.1 is
 *       HAL-dependent: the probe reports honestly when the second record fails to initialise
 *       and the analysis then falls back to the ADB bench procedure (design section 8.2).</li>
 * </ul>
 * Offline analysis: {@code tools/aec_erle.py} (median/p10/p90 ERLE, time-to-converge, decision
 * rule: median >= 15 dB keeps the hardware path; < 6 dB enables the software filter default).
 */
public final class AecCaptureTee {

    public static final int SAMPLE_RATE = 16000;
    /** Hard cap: 30 s of evidence is plenty for median ERLE + convergence stats. */
    public static final long CAPTURE_MS = 30_000L;
    /** Hard byte cap per stream (~32 s of 16 kHz mono 16-bit PCM = ~1 MiB) to prevent OOM. */
    public static final int MAX_STREAM_BYTES = (int) ((CAPTURE_MS / 1000L + 2L) * SAMPLE_RATE * 2L);
    public static final String[] OUTPUT_FILES = {"mic_aec.wav", "ref.wav", "mic_raw.wav"};

    private final Object lock = new Object();
    private final File outputDir;
    private TeeStream aecStream;
    private TeeStream refStream;
    private TeeStream rawStream;
    private AudioRecord rawRecord;
    private Thread rawThread;
    private long startedMs = 0L;
    private long startedMonoNs = 0L;
    private volatile long stopAtMonoNs = 0L;
    private volatile boolean running = false;
    private String rawInitError = "";

    public AecCaptureTee(File outputDir) {
        this.outputDir = outputDir;
    }

    public boolean isRunning() {
        return running;
    }

    /** Wall-clock start of the current capture (diagnostics). */
    public long startedAtMs() {
        return startedMs;
    }

    /** Hard cap self-enforcement; called from the capture loop (idempotent, non-blocking). */
    public void maybeAutoStop() {
        if (running && (System.nanoTime() - stopAtMonoNs) > 0L) {
            stop("capture_cap_reached");
        }
    }

    /** Starts the tee and the secondary raw-mic record. Returns {@code false} when already running. */
    public synchronized boolean start() {
        if (running) {
            return false;
        }
        if (outputDir != null && !outputDir.exists()) {
            outputDir.mkdirs();
        }
        synchronized (lock) {
            long nowWall = System.currentTimeMillis();
            long nowMono = System.nanoTime();
            aecStream = new TeeStream(MAX_STREAM_BYTES);
            refStream = new TeeStream(MAX_STREAM_BYTES);
            rawStream = new TeeStream(MAX_STREAM_BYTES);
            startedMs = nowWall;
            startedMonoNs = nowMono;
            stopAtMonoNs = nowMono + CAPTURE_MS * 1_000_000L;
            rawInitError = "";
            running = true;
        }
        startRawRecord();
        return true;
    }

    /** Stops, finalizes the WAVs and writes {@code meta.json}. Safe to call twice. */
    public synchronized void stop(String note) {
        if (!running) {
            return;
        }
        running = false;
        Thread t = rawThread;
        rawThread = null;
        if (t != null) {
            t.interrupt();
        }
        AudioRecord rec = rawRecord;
        rawRecord = null;
        if (rec != null) {
            try {
                rec.stop();
            } catch (Throwable ignored) {
            }
            try {
                rec.release();
            } catch (Throwable ignored) {
            }
        }
        long capturedMs;
        String rawErr;
        byte[] aecPcm;
        byte[] refPcm;
        byte[] rawPcm;
        synchronized (lock) {
            long elapsedNs = System.nanoTime() - startedMonoNs;
            capturedMs = elapsedNs > 0L ? (elapsedNs / 1_000_000L) : 0L;
            rawErr = rawInitError;
            aecPcm = aecStream != null ? aecStream.snapshot() : new byte[0];
            refPcm = refStream != null ? refStream.snapshot() : new byte[0];
            rawPcm = rawStream != null ? rawStream.snapshot() : new byte[0];
        }
        try {
            if (outputDir != null) {
                writeWavBytes(new File(outputDir, "mic_aec.wav"), aecPcm);
                writeWavBytes(new File(outputDir, "ref.wav"), refPcm);
                writeWavBytes(new File(outputDir, "mic_raw.wav"), rawPcm);
                writeMeta(capturedMs, aecPcm.length, refPcm.length, rawPcm.length, rawErr, note);
            }
        } catch (IOException ignored) {
        }
    }

    /** Called by {@code AudioEngine} per captured main block (capture thread). */
    public void onMainCaptureBlock(byte[] pcm16le, long nowMs) {
        if (!running || pcm16le == null || pcm16le.length == 0) {
            return;
        }
        synchronized (lock) {
            if (!running || (System.nanoTime() - stopAtMonoNs) > 0L) {
                return;
            }
            aecStream.append(pcm16le);
        }
    }

    /** Called by {@code AudioEngine} per playback reference chunk (writer thread). */
    public void onPlaybackReferenceChunk(byte[] pcm16le, long nowMs) {
        if (!running || pcm16le == null || pcm16le.length == 0) {
            return;
        }
        synchronized (lock) {
            if (!running || (System.nanoTime() - stopAtMonoNs) > 0L) {
                return;
            }
            refStream.append(pcm16le);
        }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is declared and granted; failure is reported honestly.
    private void startRawRecord() {
        try {
            int minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                rawInitError = "minBufferSize<=0";
                reportRawFailure();
                return;
            }
            AudioRecord rec = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuf * 2, 32000));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rawInitError = "second AudioRecord init failed (concurrent capture may be HAL-restricted)";
                try {
                    rec.release();
                } catch (Throwable ignored) {
                }
                reportRawFailure();
                return;
            }
            rawRecord = rec;
            rec.startRecording();
            rawThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    byte[] buf = new byte[3200]; // 100 ms
                    while (running && Thread.currentThread().isInterrupted() == false) {
                        AudioRecord r = rawRecord;
                        if (r == null) {
                            break;
                        }
                        int n = r.read(buf, 0, buf.length);
                        if ((System.nanoTime() - stopAtMonoNs) > 0L) {
                            break;
                        }
                        if (n > 0) {
                            synchronized (lock) {
                                if (!running) {
                                    break;
                                }
                                rawStream.append(buf, n);
                            }
                        }
                    }
                }
            }, "hm-aec-probe-raw");
            rawThread.setDaemon(true);
            rawThread.start();
        } catch (Throwable t) {
            rawInitError = t.getClass().getSimpleName()
                    + (t.getMessage() != null ? ": " + t.getMessage() : "");
            reportRawFailure();
        }
    }

    private void reportRawFailure() {
        // The offline analysis falls back to the design doc section 8.2 bench procedure.
    }

    /** Raw-mic record health for {@code meta.json} ({@code ""} when it initialised fine). */
    public String getRawInitError() {
        return rawInitError;
    }

    private static void writeWavBytes(File out, byte[] pcmBytes) throws IOException {
        byte[] pcm = pcmBytes != null ? pcmBytes : new byte[0];
        FileOutputStream fos = new FileOutputStream(out);
        try {
            int dataLen = pcm.length;
            int totalLen = 36 + dataLen;
            byte[] header = new byte[44];
            putAscii(header, 0, "RIFF");
            putLeInt(header, 4, totalLen);
            putAscii(header, 8, "WAVE");
            putAscii(header, 12, "fmt ");
            putLeInt(header, 16, 16);
            putLeShort(header, 20, (short) 1); // PCM
            putLeShort(header, 22, (short) 1); // mono
            putLeInt(header, 24, SAMPLE_RATE);
            putLeInt(header, 28, SAMPLE_RATE * 2); // byte rate
            putLeShort(header, 32, (short) 2); // block align
            putLeShort(header, 34, (short) 16); // bits
            putAscii(header, 36, "data");
            putLeInt(header, 40, dataLen);
            fos.write(header);
            fos.write(pcm);
            fos.getFD().sync();
        } finally {
            try {
                fos.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void writeMeta(long capturedMs, int aecBytes, int refBytes, int rawBytes,
                           String rawErr, String note) throws IOException {
        FileOutputStream fos = new FileOutputStream(new File(outputDir, "meta.json"));
        try {
            OutputStreamWriter w = new OutputStreamWriter(fos, java.nio.charset.StandardCharsets.UTF_8);
            w.write("{\n");
            w.write(String.format(Locale.US, "  \"captured_ms\": %d,%n", capturedMs));
            w.write(String.format(Locale.US, "  \"cap_limit_ms\": %d,%n", CAPTURE_MS));
            w.write(String.format(Locale.US, "  \"sample_rate\": %d,%n", SAMPLE_RATE));
            w.write(String.format(Locale.US, "  \"mic_aec_bytes\": %d,%n", aecBytes));
            w.write(String.format(Locale.US, "  \"ref_bytes\": %d,%n", refBytes));
            w.write(String.format(Locale.US, "  \"mic_raw_bytes\": %d,%n", rawBytes));
            w.write(String.format(Locale.US, "  \"mic_raw_init_error\": \"%s\",%n",
                    rawErr == null ? "" : rawErr.replace("\"", "'")));
            w.write(String.format(Locale.US, "  \"note\": \"%s\"%n", note == null ? "" : note.replace("\"", "'")));
            w.write("}\n");
            w.flush();
            w.close();
        } finally {
            try {
                fos.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Growable S16LE buffer with a hard byte ceiling at the capture cap. */
    private static final class TeeStream {
        private final int maxBytes;
        private byte[] data = new byte[65536];
        private int len = 0;

        TeeStream(int maxBytes) {
            this.maxBytes = Math.max(0, maxBytes);
        }

        void append(byte[] src) {
            append(src, src.length);
        }

        void append(byte[] src, int n) {
            if (n <= 0 || len >= maxBytes) {
                return;
            }
            int toCopy = Math.min(n, maxBytes - len);
            if (len + toCopy > data.length) {
                int next = Math.min(maxBytes, Math.max(data.length * 2, len + toCopy));
                byte[] grown = new byte[next];
                System.arraycopy(data, 0, grown, 0, len);
                data = grown;
            }
            System.arraycopy(src, 0, data, len, toCopy);
            len += toCopy;
        }

        int size() {
            return len;
        }

        byte[] snapshot() {
            byte[] out = new byte[len];
            System.arraycopy(data, 0, out, 0, len);
            return out;
        }
    }

    private static void putAscii(byte[] b, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            b[off + i] = (byte) s.charAt(i);
        }
    }

    private static void putLeInt(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putLeShort(byte[] b, int off, short v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }
}
