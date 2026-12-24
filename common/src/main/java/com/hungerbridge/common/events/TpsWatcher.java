package com.hungerbridge.common.events;

/**
 * Turns samples of the one-minute TPS into {@code tps_alert} events. Three samples in a row have
 * to agree, and recovery needs one TPS more than the threshold, so that a value that hovers
 * around it doesn't flood the stream.
 */
public final class TpsWatcher {

    public static final long INTERVAL_SECONDS = 10;
    static final int SAMPLES = 3;
    static final double HYSTERESIS = 1.0;

    private boolean seenTps;
    private boolean degraded;
    private int streak;

    /**
     * @param tps1m     -1 if the server did not answer. That counts as degraded once it has
     *                  answered before; until then it is still starting
     * @param threshold 0 turns the watcher off
     */
    public synchronized void sample(double tps1m, double threshold) {
        if (tps1m >= 0.0) seenTps = true;
        if (threshold <= 0.0 || !seenTps) {
            degraded = false;
            streak = 0;
            return;
        }
        // 20 is the most there is: a threshold above 19 must still be able to recover.
        boolean change = degraded ? tps1m >= Math.min(threshold + HYSTERESIS, Math.max(threshold, 20.0)) : tps1m < threshold;
        streak = change ? streak + 1 : 0;
        if (streak < SAMPLES) return;
        degraded = !degraded;
        streak = 0;
        GameEvents.get().tpsAlert(degraded, tps1m, threshold);
    }
}
