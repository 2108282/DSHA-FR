import com.deepseekharness.app.core.SshCheckState;
import com.deepseekharness.app.core.SshCheckState.Part;
import com.deepseekharness.app.core.SshCheckState.Result;

/** Pure Java tests for the production persisted state model; no Android or SSH calls. */
public final class SshCheckStateTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static SshCheckState complete() {
        return SshCheckState.empty("opaque-snapshot")
                .with(Part.IDENTITY, Result.PASSED, 1000)
                .with(Part.AUTHENTICATION, Result.PASSED, 2000)
                .with(Part.ENVIRONMENT, Result.PASSED, 3000);
    }

    private static void roundTripKeepsIndependentTimes() {
        SshCheckState state = SshCheckState.restore(complete().encode(), "opaque-snapshot");
        for (Part part : Part.values()) {
            check(state.result(part) == Result.PASSED, "round trip lost check result");
            check(state.checkedAt(part) == 1000 * (part.ordinal() + 1), "round trip merged timestamps");
        }
    }

    private static void historyRestoresWithoutCurrentSnapshot() {
        SshCheckState state = SshCheckState.history(complete().encode());
        check(state.result(Part.ENVIRONMENT) == Result.PASSED && state.checkedAt(Part.ENVIRONMENT) == 3000,
                "history display lost saved results or timestamps");
        for (String invalid : new String[]{null, "", "1\tbad", complete().encode().replace("PASSED", "INVALID")}) {
            check(SshCheckState.history(invalid).result(Part.IDENTITY) == Result.UNKNOWN,
                    "invalid history record was displayed as checked");
        }
    }

    private static void staleOrUnreadableSnapshotsInvalidateEverything() {
        for (String snapshot : new String[]{"new-snapshot", "", null}) {
            SshCheckState state = SshCheckState.restore(complete().encode(), snapshot);
            for (Part part : Part.values()) {
                check(state.result(part) == Result.UNKNOWN && state.checkedAt(part) == 0,
                        "unreadable/changed snapshot retained prior result");
            }
        }
    }

    private static void identityFailureClearsDependents() {
        for (Result result : new Result[]{Result.FAILED, Result.UNTRUSTED, Result.CHANGED}) {
            SshCheckState state = complete().with(Part.IDENTITY, result, 4000);
            check(state.result(Part.IDENTITY) == result && state.checkedAt(Part.IDENTITY) == 4000,
                    "identity result lost its timestamp");
            check(state.result(Part.AUTHENTICATION) == Result.UNKNOWN && state.checkedAt(Part.AUTHENTICATION) == 0
                    && state.result(Part.ENVIRONMENT) == Result.UNKNOWN && state.checkedAt(Part.ENVIRONMENT) == 0,
                    "identity failure left dependent readiness claims");
        }
    }

    private static void loginFailureClearsEnvironmentOnly() {
        SshCheckState state = complete().with(Part.AUTHENTICATION, Result.NEED_PASSWORD, 4000);
        check(state.result(Part.IDENTITY) == Result.PASSED && state.checkedAt(Part.IDENTITY) == 1000,
                "authentication failure erased independent identity history");
        check(state.result(Part.ENVIRONMENT) == Result.UNKNOWN && state.checkedAt(Part.ENVIRONMENT) == 0,
                "authentication failure kept Environment readiness");
    }

    private static void successfulChecksDoNotInventOtherResults() {
        SshCheckState state = SshCheckState.empty("opaque-snapshot").with(Part.IDENTITY, Result.PASSED, 1000);
        check(state.result(Part.AUTHENTICATION) == Result.UNKNOWN && state.result(Part.ENVIRONMENT) == Result.UNKNOWN,
                "identity check invented authentication/Environment success");
        state = state.with(Part.AUTHENTICATION, Result.PASSED, 2000);
        check(state.result(Part.ENVIRONMENT) == Result.UNKNOWN && state.summary().contains("Environment：尚未检查"),
                "SSH login invented Environment readiness");
        check(state.summary().contains("历史结果") && state.summary().contains("非实时状态")
                && !state.summary().contains("密码验证通过"), "historical generic login misrepresented actual auth method");
    }

    private static void environmentRefreshPreservesIdentityAndLogin() {
        SshCheckState state = complete().with(Part.ENVIRONMENT, Result.FAILED, 5000);
        check(state.checkedAt(Part.IDENTITY) == 1000 && state.checkedAt(Part.AUTHENTICATION) == 2000
                && state.checkedAt(Part.ENVIRONMENT) == 5000, "Environment check overwrote independent history");
    }

    private static void malformedPersistenceFailsClosed() {
        for (String record : new String[]{null, "", "1\topaque-snapshot", complete().encode().replace("PASSED", "INVALID"),
                complete().encode().replace("1000", "-1"), complete().encode().replace("1000", "0"),
                complete().encode().replace("1\t", "2\t")}) {
            SshCheckState state = SshCheckState.restore(record, "opaque-snapshot");
            check(state.result(Part.IDENTITY) == Result.UNKNOWN, "malformed persisted result was trusted");
        }
    }

    private static void storedDataIsOnlyDerivedState() {
        String key = SshCheckState.storageKey("中文主机");
        check(key.matches("host_[0-9a-f]{64}") && key.equals(SshCheckState.storageKey("中文主机"))
                && !key.equals(SshCheckState.storageKey("其他主机")), "storage keys leak aliases or collide");
        String[] fields = complete().encode().split("\\t");
        check(fields.length == 8 && fields[0].equals("1") && fields[1].equals("opaque-snapshot"),
                "unexpected persisted metadata");
        for (int i = 2; i < fields.length; i += 2) {
            Result.valueOf(fields[i]); Long.parseLong(fields[i + 1]);
        }
        check(SshCheckState.empty("injected\tvalue").encode().isEmpty(), "snapshot escaped serialization boundary");
    }

    public static void main(String[] args) {
        Runnable[] tests = {SshCheckStateTest::roundTripKeepsIndependentTimes,
                SshCheckStateTest::historyRestoresWithoutCurrentSnapshot,
                SshCheckStateTest::staleOrUnreadableSnapshotsInvalidateEverything,
                SshCheckStateTest::identityFailureClearsDependents,
                SshCheckStateTest::loginFailureClearsEnvironmentOnly,
                SshCheckStateTest::successfulChecksDoNotInventOtherResults,
                SshCheckStateTest::environmentRefreshPreservesIdentityAndLogin,
                SshCheckStateTest::malformedPersistenceFailsClosed,
                SshCheckStateTest::storedDataIsOnlyDerivedState};
        for (Runnable test : tests) test.run();
        System.out.println("SSH persisted state tests passed: " + tests.length + " pure Java scenarios.");
    }
}
