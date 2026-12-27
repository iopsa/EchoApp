import echo.celestine.app.engine.AppListLogic;
import java.util.ArrayList;
import java.util.List;

public class TestAppFilter {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
        System.out.println("OK: " + msg);
    }
    public static void main(String[] args) {
        check(AppListLogic.isUserApp(0), "user app (flags 0) listed");
        check(AppListLogic.isUserApp(0x20000), "user app with other flags listed");
        check(!AppListLogic.isUserApp(AppListLogic.FLAG_SYSTEM), "system app excluded");
        check(!AppListLogic.isUserApp(AppListLogic.FLAG_UPDATED_SYSTEM_APP), "updated system app excluded");
        check(!AppListLogic.isUserApp(AppListLogic.FLAG_SYSTEM | AppListLogic.FLAG_UPDATED_SYSTEM_APP),
                "system+updated excluded");
        check(!AppListLogic.isUserApp(AppListLogic.FLAG_SYSTEM | 0x20000), "system with other flags excluded");

        List<String[]> rows = new ArrayList<>(List.of(
                new String[]{"zeta", "com.z.app"},
                new String[]{"Alpha", "com.a.app"},
                new String[]{"alpha", "com.b.app"},
                new String[]{null, "com.null.app"}));
        rows.sort(AppListLogic.byLabelThenPackage());
        check(rows.get(0)[1].equals("com.null.app"), "null label sorts as empty first");
        check(rows.get(1)[1].equals("com.a.app") && rows.get(2)[1].equals("com.b.app"),
                "case-insensitive label, package tiebreak");
        check(rows.get(3)[1].equals("com.z.app"), "zeta last");

        check(AppListLogic.matchesQuery("Muse", "com.example.muse", ""), "empty query matches");
        check(AppListLogic.matchesQuery("Muse", "com.example.muse", "mus"), "label substring");
        check(AppListLogic.matchesQuery("Muse", "com.example.muse", "EXAMPLE"), "package case-insensitive");
        check(!AppListLogic.matchesQuery("Muse", "com.example.muse", "xyz"), "non-match rejected");
        // Stage 29: EchoApp + its clones hidden from Installed Apps.
        check(AppListLogic.isSelfOrEchoClone("echo.celestine.app"),
                "EchoApp itself hidden");
        check(AppListLogic.isSelfOrEchoClone("com.facebook.aura.echo1"),
                "recorded echo1 clone hidden");
        check(AppListLogic.isSelfOrEchoClone("com.example.app.echo12"),
                "echo12 clone hidden");
        check(!AppListLogic.isSelfOrEchoClone("com.facebook.aura"),
                "original app kept visible");
        check(!AppListLogic.isSelfOrEchoClone("com.example.echo"),
                "app named echo kept visible");
        check(!AppListLogic.isSelfOrEchoClone("com.example.echo0"),
                "echo0 (not a clone number) kept visible");
        check(!AppListLogic.isSelfOrEchoClone("com.example.echolocation"),
                "echolocation kept visible");
        check(!AppListLogic.isSelfOrEchoClone(null), "null package safe");
        System.out.println("ALL TESTS PASSED");
    }
}
