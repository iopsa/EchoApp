package echo.celestine.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Receives PackageInstaller session results for split-clone installs
 * (stage 12). When the system needs user confirmation it launches the
 * confirmation intent; final success/failure is delivered to the
 * bridge callback registered for that session.
 *
 * Security: the receiver is exported=false in the manifest, so only
 * EchoApp itself (via its own PendingIntent, which the system fills
 * in with the session result) can reach it. Other apps cannot inject
 * a fake confirmation intent or a fake success/failure. Everything
 * here is additionally validated and guarded so a malformed extra
 * can never crash the receiver or settle a callback twice.
 */
public class InstallResultReceiver extends BroadcastReceiver {
    public static final String ACTION = "echo.celestine.app.INSTALL_RESULT";

    static final Map<Integer, BiConsumer<Boolean, String>> PENDING =
            new ConcurrentHashMap<>();
    private static final Map<Integer, Long> PENDING_SINCE =
            new ConcurrentHashMap<>();
    /** Sessions whose confirmation activity was already launched. */
    private static final Set<Integer> CONFIRM_LAUNCHED =
            ConcurrentHashMap.newKeySet();
    private static final Map<Integer, Runnable> PROGRESS =
            new ConcurrentHashMap<>();

    static void registerProgress(int sessionId, Runnable r) {
        if (sessionId >= 0 && r != null) PROGRESS.put(sessionId, r);
    }

    /** Register the result listener for a session (bridge only). */
    static void register(int sessionId, BiConsumer<Boolean, String> listener) {
        if (sessionId < 0 || listener == null) return;
        PENDING.put(sessionId, listener);
        PENDING_SINCE.put(sessionId, System.currentTimeMillis());
    }

    /** Remove and return the listener for a session, or null. */
    static BiConsumer<Boolean, String> unregister(int sessionId) {
        PROGRESS.remove(sessionId);
        PENDING_SINCE.remove(sessionId);
        CONFIRM_LAUNCHED.remove(sessionId);
        return PENDING.remove(sessionId);
    }

    /**
     * Drop pending entries older than maxAgeMs (e.g. left behind by a
     * process death or an installer the user walked away from).
     * Returns how many were dropped. Their bridge-side timeout still
     * settles the waiting callback, so nothing hangs.
     */
    static boolean isConfirmLaunched(int sessionId) {
        return CONFIRM_LAUNCHED.contains(sessionId);
    }

    static int cleanupStale(long maxAgeMs) {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        int removed = 0;
        for (Map.Entry<Integer, Long> e : PENDING_SINCE.entrySet()) {
            if (e.getValue() != null && e.getValue() < cutoff) {
                BiConsumer<Boolean, String> listener =
                        unregister(e.getKey());
                if (listener != null) {
                    removed++;
                    // Settle, never silently drop: the bridge
                    // finished-guard prevents double settlement.
                    try {
                        listener.accept(false, "Split install timed "
                                + "out waiting for the system installer.");
                    } catch (Throwable ignored) {}
                }
            }
        }
        // Confirm-launched markers without a pending listener are stale.
        CONFIRM_LAUNCHED.removeIf(id -> !PENDING.containsKey(id));
        return removed;
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (context == null || intent == null
                    || !ACTION.equals(intent.getAction())) return;
            int sessionId = intent.getIntExtra(
                    PackageInstaller.EXTRA_SESSION_ID, -1);
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE);
            // Unknown session: not one of ours (or already settled /
            // timed out). Never act on it, in particular never launch
            // a confirmation intent for it.
            if (sessionId < 0 || !PENDING.containsKey(sessionId)) return;
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                // Validate the confirmation extra BEFORE marking the
                // session as launched: a first broadcast with a
                // missing/wrong-typed EXTRA_INTENT must not poison
                // the marker and swallow the real confirmation that
                // follows (which would hang the install to timeout).
                Object extra = null;
                try {
                    extra = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                } catch (Throwable ignored) {
                    // Wrong-typed / unparcelable extra: not launched.
                }
                if (!(extra instanceof Intent)) return;
                // Launch the system confirmation at most once per
                // session; duplicates are ignored.
                if (!CONFIRM_LAUNCHED.add(sessionId)) return;
                Intent confirm = (Intent) extra;
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(confirm);
                    Runnable pr = PROGRESS.get(sessionId);
                    if (pr != null) {
                        try { pr.run(); } catch (Throwable ignored) {}
                    }
                } catch (Throwable launchError) {
                    // Installer confirmation could not open: settle
                    // NOW with a clear error instead of leaving the
                    // overlay stuck until the 15-minute timeout.
                    CONFIRM_LAUNCHED.remove(sessionId);
                    BiConsumer<Boolean, String> listener =
                            unregister(sessionId);
                    if (listener != null) {
                        try {
                            listener.accept(false,
                                    "Installer could not open. "
                                    + "Tap Install to try again.");
                        } catch (Throwable ignored) {}
                    }
                }
                return;
            }
            BiConsumer<Boolean, String> listener = unregister(sessionId);
            if (listener == null) return;
            if (status == PackageInstaller.STATUS_SUCCESS) {
                listener.accept(true, null);
            } else {
                String msg = null;
                try {
                    msg = intent.getStringExtra(
                            PackageInstaller.EXTRA_STATUS_MESSAGE);
                } catch (Throwable ignored) {}
                if (msg != null && msg.length() > 500) {
                    msg = msg.substring(0, 500);
                }
                listener.accept(false, msg == null || msg.trim().isEmpty()
                        ? "Installation failed or was cancelled." : msg);
            }
        } catch (Throwable ignored) {
            // A malformed broadcast must never crash EchoApp. The
            // bridge-side session timeout settles the callback.
        }
    }
}
