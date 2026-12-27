package echo.celestine.app.engine;

/**
 * Pure reconciliation decision for a persisted pending-install
 * marker (stage 30, device feedback 2026-12-27).
 *
 * The single-APK ACTION_VIEW installer gives EchoApp no result
 * callback, so a marker written before opening the installer used
 * to survive every successful install and surface as a
 * "previous install did not complete" toast on the next process
 * start (e.g. after updating EchoApp itself). The marker now
 * carries a snapshot of the package taken before the installer
 * opened (previous versionCode + lastUpdateTime) plus the
 * expected version of the built clone, so completion can be
 * proven and cleared silently. Only a genuinely incomplete
 * install warns, and only once: the marker is cleared either
 * way, except while a PackageInstaller session is still open,
 * where it is kept with a notified flag so the user is not
 * nagged on every launch.
 *
 * Kept free of Android APIs so it can be unit-tested on the JVM.
 */
public final class PendingInstallLogic {

    public enum Decision {
        /** Install proven complete (or marker stale): clear, no toast. */
        SILENT_CLEAR,
        /** Install truly incomplete: warn once, then clear. */
        WARN_CLEAR,
        /** Session still open, already notified: keep, no toast. */
        KEEP_SILENT,
        /** Session still open, first notice: warn, keep marker. */
        WARN_KEEP
    }

    /** Markers older than this are expired silently. */
    public static final long STALE_MS = 7L * 24 * 60 * 60 * 1000;
    /**
     * Tolerance for lastUpdateTime vs openedAt: some OEM
     * installers stamp lastUpdateTime from the APK file time or
     * truncate it, so a completion stamp slightly before the
     * installer opened still counts when no previous snapshot
     * exists (legacy markers).
     */
    public static final long OPENED_TOLERANCE_MS = 10L * 60 * 1000;

    private PendingInstallLogic() {}

    /**
     * @param openedAt when the installer was opened (0 = unknown)
     * @param expectedVersionCode versionCode of the built clone
     *        (-1 = unknown, legacy marker)
     * @param prevVersionCode versionCode installed before the
     *        installer opened (-1 = was not installed / unknown;
     *        use prevKnown to distinguish)
     * @param prevKnown whether the previous snapshot was taken
     * @param prevLastUpdateTime lastUpdateTime before install
     *        (0 = unknown / was not installed)
     * @param installed whether the package is installed now
     * @param installedVersionCode current versionCode
     * @param installedLastUpdateTime current lastUpdateTime
     * @param sessionOpen a PackageInstaller session for this
     *        install is still open
     * @param alreadyNotified the user was already told about
     *        this marker (session-open notice)
     * @param now current time millis
     */
    public static Decision decide(long openedAt,
            long expectedVersionCode, long prevVersionCode,
            boolean prevKnown, long prevLastUpdateTime,
            boolean installed, long installedVersionCode,
            long installedLastUpdateTime, boolean sessionOpen,
            boolean alreadyNotified, long now) {
        if (sessionOpen) {
            return alreadyNotified ? Decision.KEEP_SILENT
                    : Decision.WARN_KEEP;
        }
        // Stale marker: too old to nag about; the clone list and
        // record status already reflect reality by then.
        if (openedAt > 0 && now - openedAt > STALE_MS) {
            return Decision.SILENT_CLEAR;
        }
        if (installed) {
            // Strongest proof: the package was (re)installed
            // after the snapshot taken before the installer
            // opened. Covers same-version edits (icon/name),
            // where the versionCode cannot change.
            if (prevLastUpdateTime > 0
                    && installedLastUpdateTime > prevLastUpdateTime) {
                return Decision.SILENT_CLEAR;
            }
            // Version proof: the expected version is installed
            // and it differs from what was there before (or the
            // package was not installed before at all).
            if (expectedVersionCode > 0
                    && installedVersionCode == expectedVersionCode
                    && prevKnown
                    && prevVersionCode != expectedVersionCode) {
                return Decision.SILENT_CLEAR;
            }
            if (expectedVersionCode > 0 && prevKnown
                    && prevVersionCode >= 0
                    && expectedVersionCode > prevVersionCode
                    && installedVersionCode >= expectedVersionCode) {
                return Decision.SILENT_CLEAR;
            }
            // Legacy marker (no snapshot): a completion stamp at
            // or shortly before openedAt counts as completed.
            if (!prevKnown && openedAt > 0
                    && installedLastUpdateTime > 0
                    && installedLastUpdateTime
                            >= openedAt - OPENED_TOLERANCE_MS) {
                return Decision.SILENT_CLEAR;
            }
            // Legacy marker with no timestamps at all but the
            // expected version present: nothing to warn about.
            if (!prevKnown && openedAt <= 0
                    && expectedVersionCode > 0
                    && installedVersionCode == expectedVersionCode) {
                return Decision.SILENT_CLEAR;
            }
        }
        // Not installed, or installed but unchanged since the
        // snapshot (user cancelled / installer failed): warn
        // once. The caller clears the marker, so this cannot
        // repeat on the next launch.
        return Decision.WARN_CLEAR;
    }
}
