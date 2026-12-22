package com.hungerbridge.vanilla;

/** Tick duration samples and TPS averages, fed by the loader's tick hook. */
public final class TickStats {

    private static final int SAMPLES = 1_200;
    private static final double TARGET_MS = 50.0;

    private final long[] nanos = new long[SAMPLES];
    private int index = 0;
    private long count = 0;

    private double ema20 = TARGET_MS;     // ~1 second
    private double ema1200 = TARGET_MS;   // ~1 minute
    private double ema6000 = TARGET_MS;   // ~5 minutes
    private double ema18000 = TARGET_MS;  // ~15 minutes

    public synchronized void record(long tickNanos) {
        nanos[index] = tickNanos;
        index = (index + 1) % SAMPLES;
        count++;
        // A tick never takes less than the 50 ms tick interval from the game's point of view.
        double ms = Math.max(TARGET_MS, tickNanos / 1_000_000.0);
        ema20 += (ms - ema20) / 20.0;
        ema1200 += (ms - ema1200) / 1200.0;
        ema6000 += (ms - ema6000) / 6000.0;
        ema18000 += (ms - ema18000) / 18000.0;
    }

    /** Average tick duration (ms) over the last {@code samples} ticks, -1 if none yet. */
    synchronized double averageTickMs(int samples) {
        long available = Math.min(count, SAMPLES);
        if (samples <= 0 || available == 0) return -1.0;
        int toRead = (int) Math.min(samples, available);
        long sum = 0L;
        int idx = (index - 1 + SAMPLES) % SAMPLES;
        for (int i = 0; i < toRead; i++) {
            sum += nanos[idx];
            idx = (idx - 1 + SAMPLES) % SAMPLES;
        }
        return (double) sum / toRead / 1_000_000.0;
    }

    private double tps(double emaMs) {
        if (count == 0) return -1.0;
        return Math.round(Math.min(20.0, 1000.0 / emaMs) * 10.0) / 10.0;
    }

    synchronized double tps20() { return tps(ema20); }
    synchronized double tps1m() { return tps(ema1200); }
    synchronized double tps5m() { return tps(ema6000); }
    synchronized double tps15m() { return tps(ema18000); }
}
