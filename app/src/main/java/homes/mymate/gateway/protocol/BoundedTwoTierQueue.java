// SPDX-License-Identifier: AGPL-3.0-only

package homes.mymate.gateway.protocol;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Race-free, bounded 2-tier outbound queue for {@code hm-core} Northbound frames.
 *
 * <p>Uses a single intrinsic monitor around both {@code controlQueue} and {@code audioQueue}
 * so concurrent producers (capture thread, preroll flush, UI actions, KWS) and the single
 * socket writer thread can never leak wakeup permits or suffer underflow stalls.
 * Control frames always drain ahead of bulk audio frames.
 */
public final class BoundedTwoTierQueue {

    /** Monotonic nanosecond clock abstraction (default {@code System.nanoTime()}). */
    public interface NanoClock {
        long nanoTime();
    }

    private static final NanoClock SYSTEM_NANO_CLOCK = new NanoClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private final int controlCap;
    private final int audioCap;
    private final NanoClock clock;
    private final Deque<String> controlQueue;
    private final Deque<String> audioQueue;
    private boolean closed = false;
    private long droppedAudio = 0L;
    private long droppedControl = 0L;

    public BoundedTwoTierQueue(int controlCap, int audioCap) {
        this(controlCap, audioCap, SYSTEM_NANO_CLOCK);
    }

    public BoundedTwoTierQueue(int controlCap, int audioCap, NanoClock clock) {
        this.controlCap = Math.max(1, controlCap);
        this.audioCap = Math.max(1, audioCap);
        this.clock = clock != null ? clock : SYSTEM_NANO_CLOCK;
        this.controlQueue = new ArrayDeque<String>(this.controlCap);
        this.audioQueue = new ArrayDeque<String>(this.audioCap);
    }

    public synchronized boolean enqueue(String jsonLine, boolean isAudioBulk) {
        if (closed || jsonLine == null) {
            return false;
        }
        if (isAudioBulk) {
            while (audioQueue.size() >= audioCap) {
                audioQueue.pollFirst();
                droppedAudio++;
            }
            audioQueue.addLast(jsonLine);
        } else {
            while (controlQueue.size() >= controlCap) {
                controlQueue.pollFirst();
                droppedControl++;
            }
            controlQueue.addLast(jsonLine);
        }
        notify();
        return true;
    }

    /**
     * Blocks until a frame is available (prioritizing control over audio), the monotonic timeout
     * elapses, or the queue is closed.
     */
    public synchronized String takeNext(long timeoutMs) throws InterruptedException {
        if (timeoutMs <= 0L) {
            if (!controlQueue.isEmpty()) {
                return controlQueue.pollFirst();
            }
            if (!audioQueue.isEmpty()) {
                return audioQueue.pollFirst();
            }
            return null;
        }
        long timeoutNs = (timeoutMs > Long.MAX_VALUE / 1_000_000L)
                ? Long.MAX_VALUE
                : (timeoutMs * 1_000_000L);
        long startNs = clock.nanoTime();
        while (!closed && controlQueue.isEmpty() && audioQueue.isEmpty()) {
            long elapsedNs = clock.nanoTime() - startNs;
            if (elapsedNs >= timeoutNs) {
                return null;
            }
            long remNs = timeoutNs - elapsedNs;
            long waitMs = remNs / 1_000_000L;
            int waitNanos = (int) (remNs % 1_000_000L);
            wait(waitMs, waitNanos);
        }
        if (!controlQueue.isEmpty()) {
            return controlQueue.pollFirst();
        }
        if (!audioQueue.isEmpty()) {
            return audioQueue.pollFirst();
        }
        return null;
    }

    public synchronized void close() {
        closed = true;
        notifyAll();
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    public synchronized int size() {
        return controlQueue.size() + audioQueue.size();
    }

    public synchronized long getDroppedAudio() {
        return droppedAudio;
    }

    public synchronized long getDroppedControl() {
        return droppedControl;
    }
}
