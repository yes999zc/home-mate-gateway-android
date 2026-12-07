// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

/**
 * Pure-Java playback buffer sizing, initial pre-buffering & mid-stream underrun rebuffering policy
 * for Android AudioTrack streams (v2.3.13).
 *
 * Keeps voice/TTS replies at ultra-low 100ms latency (zero prebuffer/rebuffer delay) while giving
 * media streams (music/radio/story) a 1000ms AudioTrack ring buffer, 480ms initial prebuffer
 * cushion, and automatic 320ms mid-stream rebuffer recovery to eliminate Tailscale/cellular clicks
 * and persistent 0ms-cushion stuttering.
 */
public final class MediaPlaybackBufferPolicy {

    public static final int MEDIA_BUFFER_MS = 1000;
    public static final int VOICE_BUFFER_MS = 100;
    public static final int MEDIA_PREBUFFER_MS = 480;
    public static final int MEDIA_PREBUFFER_MAX_WAIT_MS = 850;
    public static final int MEDIA_REBUFFER_MS = 320;
    public static final int MEDIA_REBUFFER_MAX_WAIT_MS = 600;
    public static final int MEDIA_UNDERRUN_LOW_WATER_MS = 40;

    // Low-latency LAN headless speaker profile (RFC1918 LAN / loopback, e.g. Phicomm R1):
    // stop()/barge-in actively calls pause()+flush() for <80ms cut latency regardless of ring
    // size, so keep a 720ms AudioTrack ring and 500ms/1100ms underrun rebuffer window strictly
    // above upstream live-radio (~490ms) packet bursts to break underrun oscillation loops.
    public static final int LAN_MEDIA_BUFFER_MS = 720;
    public static final int LAN_MEDIA_PREBUFFER_MS = 160;
    public static final int LAN_MEDIA_PREBUFFER_MAX_WAIT_MS = 320;
    public static final int LAN_MEDIA_REBUFFER_MS = 500;
    public static final int LAN_MEDIA_REBUFFER_MAX_WAIT_MS = 1100;

    private MediaPlaybackBufferPolicy() {
    }

    /**
     * Returns true when {@code host} is loopback or an RFC1918 private LAN IPv4 address
     * (excludes Tailscale CGNAT 100.64.0.0/10 and public/cellular endpoints).
     */
    public static boolean isRfc1918OrLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        String h = host.trim();
        if (h.isEmpty()) {
            return false;
        }
        if ("localhost".equalsIgnoreCase(h) || "::1".equals(h) || h.startsWith("127.")) {
            return true;
        }
        if (h.startsWith("10.") || h.startsWith("192.168.")) {
            return true;
        }
        if (h.startsWith("172.")) {
            int dot2 = h.indexOf('.', 4);
            if (dot2 > 4) {
                try {
                    int oct2 = Integer.parseInt(h.substring(4, dot2));
                    return oct2 >= 16 && oct2 <= 31;
                } catch (NumberFormatException ignored) {
                    return false;
                }
            }
        }
        return false;
    }

    public static int computeAudioTrackBufferBytes(
            boolean isMedia,
            int sampleRate,
            int channels,
            int minBufBytes) {
        return computeAudioTrackBufferBytes(isMedia, sampleRate, channels, minBufBytes, false);
    }

    /**
     * Computes the frame-aligned {@code AudioTrack} buffer size in bytes.
     *
     * @param isMedia       true for media streams (music/radio/story), false for low-latency voice TTS
     * @param sampleRate    PCM sample rate in Hz (defaults to 16000 when <= 0)
     * @param channels      PCM channel count (clamped to 1 or 2)
     * @param minBufBytes   HAL minimum buffer size from {@code AudioTrack.getMinBufferSize(...)}
     * @param lowLatencyLan true for headless speakers on local RFC1918 LAN / loopback
     * @return frame-aligned buffer size in bytes
     */
    public static int computeAudioTrackBufferBytes(
            boolean isMedia,
            int sampleRate,
            int channels,
            int minBufBytes,
            boolean lowLatencyLan) {
        int rate = sampleRate > 0 ? sampleRate : 16000;
        int numCh = channels >= 2 ? 2 : 1;
        int frameBytes = 2 * numCh;
        int minBuf = minBufBytes > 0
                ? minBufBytes
                : Math.max(4096, (int) (((long) rate * frameBytes) / 10L));
        int desiredBytes;
        if (isMedia) {
            int targetMs = lowLatencyLan ? LAN_MEDIA_BUFFER_MS : MEDIA_BUFFER_MS;
            int minMult = lowLatencyLan ? 2 : 3;
            int mediaTarget = (int) (((long) rate * frameBytes * targetMs) / 1000L);
            desiredBytes = Math.max(minBuf * minMult, mediaTarget);
        } else {
            int voiceTarget = (int) (((long) rate * frameBytes * VOICE_BUFFER_MS) / 1000L);
            desiredBytes = Math.max(minBuf, voiceTarget);
        }
        return alignUpToFrame(desiredBytes, frameBytes);
    }

    public static int computeMediaPrebufferBytes(int sampleRate, int channels) {
        return computeMediaPrebufferBytes(sampleRate, channels, false);
    }

    /**
     * Computes the target in-memory initial prebuffer size in bytes for media streams,
     * aligned up to the PCM16 frame size.
     */
    public static int computeMediaPrebufferBytes(int sampleRate, int channels, boolean lowLatencyLan) {
        int rate = sampleRate > 0 ? sampleRate : 16000;
        int numCh = channels >= 2 ? 2 : 1;
        int frameBytes = 2 * numCh;
        int prebufMs = lowLatencyLan ? LAN_MEDIA_PREBUFFER_MS : MEDIA_PREBUFFER_MS;
        int rawBytes = (int) (((long) rate * frameBytes * prebufMs) / 1000L);
        return alignUpToFrame(rawBytes, frameBytes);
    }

    public static boolean shouldFlushMediaPrebuffer(
            long bufferedBytes,
            long targetBytes,
            boolean eosReceived,
            long elapsedSinceFirstChunkMs) {
        return shouldFlushMediaPrebuffer(bufferedBytes, targetBytes, eosReceived, elapsedSinceFirstChunkMs, false);
    }

    public static boolean shouldFlushMediaPrebuffer(
            long bufferedBytes,
            long targetBytes,
            boolean eosReceived,
            long elapsedSinceFirstChunkMs,
            boolean lowLatencyLan) {
        if (eosReceived) {
            return true;
        }
        if (bufferedBytes <= 0L) {
            return false;
        }
        int maxWaitMs = lowLatencyLan ? LAN_MEDIA_PREBUFFER_MAX_WAIT_MS : MEDIA_PREBUFFER_MAX_WAIT_MS;
        return bufferedBytes >= targetBytes
                || elapsedSinceFirstChunkMs >= maxWaitMs;
    }

    public static int computeMediaRebufferBytes(int sampleRate, int channels) {
        return computeMediaRebufferBytes(sampleRate, channels, false);
    }

    public static int computeMediaRebufferBytes(int sampleRate, int channels, boolean lowLatencyLan) {
        int rate = sampleRate > 0 ? sampleRate : 16000;
        int numCh = channels >= 2 ? 2 : 1;
        int frameBytes = 2 * numCh;
        int rebufMs = lowLatencyLan ? LAN_MEDIA_REBUFFER_MS : MEDIA_REBUFFER_MS;
        int rawBytes = (int) (((long) rate * frameBytes * rebufMs) / 1000L);
        return alignUpToFrame(rawBytes, frameBytes);
    }

    /**
     * Computes the hardware queued-frame low-water threshold ({@link #MEDIA_UNDERRUN_LOW_WATER_MS},
     * 40ms) below which an empty media chunk poll is treated as a real DAC underrun.
     */
    public static long computeMediaLowWaterFrames(int sampleRate) {
        int rate = sampleRate > 0 ? sampleRate : 16000;
        return ((long) rate * MEDIA_UNDERRUN_LOW_WATER_MS) / 1000L;
    }

    /**
     * Returns true ONLY when an active media stream without EOS has drained its hardware AudioTrack
     * queue down to or below the 40ms low-water threshold and should pause to rebuffer cleanly.
     * Voice/TTS streams ({@code isMedia == false}) NEVER enter mid-stream rebuffer.
     */
    public static boolean shouldEnterMediaRebuffer(
            boolean isMedia,
            boolean trackStarted,
            boolean eosReceived,
            long bufferedFramesInTrack,
            int sampleRate) {
        return isMedia
                && trackStarted
                && !eosReceived
                && bufferedFramesInTrack <= computeMediaLowWaterFrames(sampleRate);
    }

    /**
     * Returns true once a mid-stream media rebuffer should resume {@code AudioTrack} and flush to
     * the DAC: when EOS has arrived, or when at least one chunk is buffered and either the 320ms
     * rebuffer byte target is reached or {@link #MEDIA_REBUFFER_MAX_WAIT_MS} (600ms) has elapsed.
     */
    public static boolean shouldFlushMediaRebuffer(
            long bufferedBytes,
            long targetBytes,
            boolean eosReceived,
            long elapsedSinceRebufferStartMs) {
        return shouldFlushMediaRebuffer(bufferedBytes, targetBytes, eosReceived, elapsedSinceRebufferStartMs, false);
    }

    public static boolean shouldFlushMediaRebuffer(
            long bufferedBytes,
            long targetBytes,
            boolean eosReceived,
            long elapsedSinceRebufferStartMs,
            boolean lowLatencyLan) {
        if (eosReceived) {
            return true;
        }
        if (bufferedBytes <= 0L) {
            return false;
        }
        int maxWaitMs = lowLatencyLan ? LAN_MEDIA_REBUFFER_MAX_WAIT_MS : MEDIA_REBUFFER_MAX_WAIT_MS;
        return bufferedBytes >= targetBytes
                || elapsedSinceRebufferStartMs >= maxWaitMs;
    }

    private static int alignUpToFrame(int bytes, int frameBytes) {
        if (bytes <= 0) {
            return frameBytes;
        }
        return ((bytes + frameBytes - 1) / frameBytes) * frameBytes;
    }
}
