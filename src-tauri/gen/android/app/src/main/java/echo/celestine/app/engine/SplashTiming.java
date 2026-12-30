package echo.celestine.app.engine;

/**
 * Pure timing for the approved native splash loop (0.27.13).
 *
 * One 2.1 s period repeats while startup preload runs: the twin
 * cards jump in (0-800 ms), hold as the whole logo (800-1050 ms),
 * jump back out along the exact reverse path (1050-1850 ms), hold
 * separated (1850-2100 ms), then repeat. t=0 is separated at the
 * sides; t=1 is merged in the exact overlapping icon position.
 *
 * When preload finishes, {@link #finishDelayAt(long)} says how long
 * the splash needs to reach the whole logo from wherever it is:
 * keep jumping in, fade at once from the whole-logo hold, reverse
 * direction proportionally while jumping out, or one last jump in
 * from the separated hold. It never stops separated, and the extra
 * wait is at most the 800 ms jump-in.
 */
public final class SplashTiming {
    public static final long IN_MS = 800L;
    public static final long HOLD_WHOLE_MS = 250L;
    public static final long OUT_MS = 800L;
    public static final long HOLD_SEP_MS = 250L;
    public static final long PERIOD_MS =
            IN_MS + HOLD_WHOLE_MS + OUT_MS + HOLD_SEP_MS;

    private SplashTiming() {}

    private static long pos(long elapsedMs) {
        long p = elapsedMs % PERIOD_MS;
        return p < 0 ? p + PERIOD_MS : p;
    }

    /** Loop position: 0 separated, 1 whole logo. */
    public static float tAt(long elapsedMs) {
        long p = pos(elapsedMs);
        if (p < IN_MS) return p / (float) IN_MS;
        if (p < IN_MS + HOLD_WHOLE_MS) return 1f;
        if (p < IN_MS + HOLD_WHOLE_MS + OUT_MS) {
            return 1f - (p - IN_MS - HOLD_WHOLE_MS) / (float) OUT_MS;
        }
        return 0f;
    }

    /**
     * Subtle breathing scale during both holds, exactly as the
     * approved preview (1 + 0.015 * sin(pi * hold progress));
     * 1 while the cards are moving.
     */
    public static float breathScaleAt(long elapsedMs) {
        long p = pos(elapsedMs);
        float progress;
        if (p >= IN_MS && p < IN_MS + HOLD_WHOLE_MS) {
            progress = (p - IN_MS) / (float) HOLD_WHOLE_MS;
        } else if (p >= IN_MS + HOLD_WHOLE_MS + OUT_MS) {
            progress = (p - IN_MS - HOLD_WHOLE_MS - OUT_MS)
                    / (float) HOLD_SEP_MS;
        } else {
            return 1f;
        }
        return 1f + 0.015f * (float) Math.sin(progress * Math.PI);
    }

    /** t where the finishing move starts if preload ends now. */
    public static float finishFromTAt(long elapsedMs) {
        return tAt(elapsedMs);
    }

    /**
     * Milliseconds from preload-done until the whole logo is
     * reached. 0 only during the whole-logo hold; at most IN_MS.
     */
    public static long finishDelayAt(long elapsedMs) {
        long p = pos(elapsedMs);
        if (p < IN_MS) return IN_MS - p;
        if (p < IN_MS + HOLD_WHOLE_MS) return 0L;
        if (p < IN_MS + HOLD_WHOLE_MS + OUT_MS) {
            // Reverse out of the jump-out: distance back to whole
            // is (1 - t), travelled at jump-in speed.
            float t = 1f - (p - IN_MS - HOLD_WHOLE_MS) / (float) OUT_MS;
            return Math.round((1f - t) * IN_MS);
        }
        return IN_MS;
    }

    /**
     * t during the finishing move, smoothstep-eased from fromT to
     * the whole logo. The zero start slope softens the direction
     * reversal when preload ends mid jump-out, as in the preview.
     */
    public static float finishTAt(float fromT, long durationMs,
                                  long sinceFinishMs) {
        if (durationMs <= 0 || sinceFinishMs >= durationMs) return 1f;
        if (sinceFinishMs <= 0) return fromT;
        float k = sinceFinishMs / (float) durationMs;
        float e = k * k * (3f - 2f * k);
        return fromT + (1f - fromT) * e;
    }
}
