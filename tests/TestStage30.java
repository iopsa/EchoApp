import echo.celestine.app.engine.PendingInstallLogic;
import echo.celestine.app.engine.PendingInstallLogic.Decision;

/** Stage 30: pending-install marker reconciliation (device
 *  feedback: false "previous install did not complete" toast
 *  after every completed update). */
public class TestStage30 {
    static int n = 0;
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        n++; System.out.println("OK: " + msg);
    }

    static final long NOW = 1_800_000_000_000L;
    static final long OPENED = NOW - 60_000;

    public static void main(String[] args) {
        // Completed same-version edit (Adudu case): versionCode
        // unchanged, lastUpdateTime moved past the snapshot.
        check(PendingInstallLogic.decide(OPENED, 100, 100, true,
                OPENED - 86_400_000, true, 100, OPENED + 30_000,
                false, false, NOW) == Decision.SILENT_CLEAR,
            "completed same-version edit clears silently");
        // Completed version-raising update.
        check(PendingInstallLogic.decide(OPENED, 200, 100, true,
                OPENED - 86_400_000, true, 200, OPENED + 30_000,
                false, false, NOW) == Decision.SILENT_CLEAR,
            "completed version update clears silently");
        // Fresh install of a clone that was not installed before.
        check(PendingInstallLogic.decide(OPENED, 100, -1, true, 0,
                true, 100, OPENED + 30_000, false, false, NOW)
                == Decision.SILENT_CLEAR,
            "completed fresh install clears silently");
        // Version proof even if lastUpdateTime did not move
        // (OEM stamp quirk): expected version present, differs
        // from previous.
        check(PendingInstallLogic.decide(OPENED, 200, 100, true,
                OPENED - 1000, true, 200, OPENED - 1000,
                false, false, NOW) == Decision.SILENT_CLEAR,
            "expected version installed clears silently");
        // Cancelled same-version edit: installed but unchanged
        // since snapshot -> warn once.
        check(PendingInstallLogic.decide(OPENED, 100, 100, true,
                OPENED - 86_400_000, true, 100, OPENED - 86_400_000,
                false, false, NOW) == Decision.WARN_CLEAR,
            "cancelled edit warns once");
        // Cancelled fresh install: still not installed -> warn.
        check(PendingInstallLogic.decide(OPENED, 100, -1, true, 0,
                false, -1, 0, false, false, NOW)
                == Decision.WARN_CLEAR,
            "cancelled fresh install warns once");
        // Legacy marker (no snapshot), completed: stamp after
        // openedAt -> silent (no more toast after EchoApp update).
        check(PendingInstallLogic.decide(OPENED, -1, -1, false, 0,
                true, 100, OPENED + 30_000, false, false, NOW)
                == Decision.SILENT_CLEAR,
            "legacy completed marker clears silently");
        // Legacy marker, stamp slightly before openedAt (OEM
        // file-time stamp) within tolerance -> silent.
        check(PendingInstallLogic.decide(OPENED, -1, -1, false, 0,
                true, 100, OPENED - 60_000, false, false, NOW)
                == Decision.SILENT_CLEAR,
            "legacy marker within stamp tolerance clears silently");
        // Legacy marker, package untouched since long before
        // openedAt -> truly incomplete, warn once.
        check(PendingInstallLogic.decide(OPENED, -1, -1, false, 0,
                true, 100, OPENED - 86_400_000, false, false, NOW)
                == Decision.WARN_CLEAR,
            "legacy untouched package warns once");
        // Stale marker expires silently even if incomplete.
        check(PendingInstallLogic.decide(
                NOW - PendingInstallLogic.STALE_MS - 1, 100, -1,
                true, 0, false, -1, 0, false, false, NOW)
                == Decision.SILENT_CLEAR,
            "stale marker expires silently");
        // Session still open: warn first time, keep marker;
        // subsequent launches stay silent.
        check(PendingInstallLogic.decide(OPENED, 100, 100, true,
                OPENED - 1000, true, 100, OPENED - 1000,
                true, false, NOW) == Decision.WARN_KEEP,
            "open session warns once and keeps marker");
        check(PendingInstallLogic.decide(OPENED, 100, 100, true,
                OPENED - 1000, true, 100, OPENED - 1000,
                true, true, NOW) == Decision.KEEP_SILENT,
            "open session already notified stays silent");
        // Session closed after notification, install completed
        // meanwhile -> silent clear, no second toast.
        check(PendingInstallLogic.decide(OPENED, 100, 100, true,
                OPENED - 86_400_000, true, 100, OPENED + 30_000,
                false, true, NOW) == Decision.SILENT_CLEAR,
            "completed after session notice clears silently");

        System.out.println("STAGE30 TESTS PASSED (" + n + " checks)");
    }
}
