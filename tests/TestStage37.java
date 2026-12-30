import echo.celestine.app.engine.SplashTiming;

/** Stage 37 (0.27.13): splash loop jump in / hold / jump out /
 *  hold, 2.1 s period, finishing move to the whole logo.
 *  Timing exactly as the user-approved preview. */
public class TestStage37 {
    static int n = 0;
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        n++; System.out.println("OK: " + msg);
    }
    static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.0001f;
    }

    public static void main(String[] args) {
        check(SplashTiming.PERIOD_MS == 2100, "period is 2100 ms");

        // Phase boundaries: t at each edge of the loop.
        check(near(SplashTiming.tAt(0), 0f), "t=0 separated at start");
        check(near(SplashTiming.tAt(400), 0.5f), "t=0.5 mid jump-in");
        check(near(SplashTiming.tAt(800), 1f), "t=1 whole at 800 ms");
        check(near(SplashTiming.tAt(1050), 1f),
                "t=1 whole through hold to 1050 ms");
        check(near(SplashTiming.tAt(1450), 0.5f), "t=0.5 mid jump-out");
        check(near(SplashTiming.tAt(1850), 0f),
                "t=0 separated at 1850 ms");
        check(near(SplashTiming.tAt(2099), 0f),
                "t=0 through separated hold");
        check(near(SplashTiming.tAt(2100), 0f), "loop repeats at 2100 ms");
        check(near(SplashTiming.tAt(2500), 0.5f),
                "t=0.5 mid second jump-in at 2500 ms");

        // Jump-out is the exact reverse of jump-in (no pop).
        boolean reverse = true;
        for (long ms = 0; ms <= 800; ms += 16) {
            if (!near(SplashTiming.tAt(ms),
                    SplashTiming.tAt(1850 - ms))) reverse = false;
        }
        check(reverse, "jump-out mirrors jump-in exactly");

        // Breathing only during holds, peak mid-hold.
        check(near(SplashTiming.breathScaleAt(400), 1f),
                "no breath while jumping in");
        check(SplashTiming.breathScaleAt(925) > 1.014f,
                "breath peak during whole-logo hold");
        check(SplashTiming.breathScaleAt(1975) > 1.014f,
                "breath peak during separated hold");
        check(near(SplashTiming.breathScaleAt(800), 1f),
                "breath starts at 1 on hold edge");

        // Finish plan per phase.
        check(SplashTiming.finishDelayAt(0) == 800,
                "finish at start needs full 800 ms jump-in");
        check(SplashTiming.finishDelayAt(400) == 400,
                "finish mid jump-in continues 400 ms");
        check(SplashTiming.finishDelayAt(900) == 0,
                "finish during whole hold fades at once");
        check(SplashTiming.finishDelayAt(1450) == 400,
                "finish mid jump-out reverses 400 ms");
        check(SplashTiming.finishDelayAt(1850) == 800,
                "finish separated needs last 800 ms jump-in");
        check(SplashTiming.finishDelayAt(2000) == 800,
                "finish during separated hold needs 800 ms");

        // Approved preview case: loading done at 2.5 s, whole at 2.9 s.
        check(SplashTiming.finishDelayAt(2500) == 400
                        && 2500 + SplashTiming.finishDelayAt(2500) == 2900,
                "done at 2500 ms reaches whole logo at 2900 ms");
        check(near(SplashTiming.finishFromTAt(2500), 0.5f),
                "finish at 2500 ms starts from t=0.5");

        // Extra wait never exceeds 800 ms, and the finishing move
        // always lands exactly on the whole logo.
        long maxDelay = 0;
        boolean landsWhole = true;
        for (long ms = 0; ms < 2100; ms++) {
            long delay = SplashTiming.finishDelayAt(ms);
            if (delay > maxDelay) maxDelay = delay;
            float end = SplashTiming.finishTAt(
                    SplashTiming.finishFromTAt(ms), delay, delay);
            if (!near(end, 1f)) landsWhole = false;
        }
        check(maxDelay == 800, "max extra wait is 800 ms");
        check(landsWhole, "finishing move always lands whole");

        // Finishing interpolation: endpoints and monotonic inward.
        check(near(SplashTiming.finishTAt(0.5f, 400, 0), 0.5f),
                "finish starts at current t");
        check(near(SplashTiming.finishTAt(0.5f, 400, 400), 1f),
                "finish ends whole");
        boolean mono = true;
        float prev = -1f;
        for (long ms = 0; ms <= 400; ms += 10) {
            float t = SplashTiming.finishTAt(0.5f, 400, ms);
            if (t < prev) mono = false;
            prev = t;
        }
        check(mono, "finish move is monotonic toward whole");
        check(near(SplashTiming.finishTAt(1f, 0, 0), 1f),
                "zero-duration finish stays whole");

        System.out.println("TestStage37: " + n + " checks passed");
    }
}
