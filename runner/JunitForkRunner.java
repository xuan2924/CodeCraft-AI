import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;

/**
 * Isolated child JVM JUnit 5 runner launched by HotTestDaemon (L2 architecture).
 * Prints a single structured JSON result line prefixed with __CC_RESULT__:.
 */
public final class JunitForkRunner {
    private static final String RESULT_PREFIX = "__CC_RESULT__:";

    private record CaseRow(String name, String status, String message, long durationMs) {}

    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("Usage: JunitForkRunner <testClassName>");
            System.exit(2);
        }
        String className = args[0];
        List<CaseRow> rows = new ArrayList<>();
        Map<String, Long> starts = new ConcurrentHashMap<>();
        int[] counts = new int[4]; // passed, failed, errors, skipped

        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
            .selectors(DiscoverySelectors.selectClass(className))
            .build();
        Launcher launcher = LauncherFactory.create();
        launcher.registerTestExecutionListeners(new TestExecutionListener() {
            @Override
            public void executionStarted(TestIdentifier id) {
                if (id.isTest()) {
                    starts.put(id.getUniqueId(), System.nanoTime());
                }
            }

            @Override
            public void executionSkipped(TestIdentifier id, String reason) {
                if (id.isTest()) {
                    counts[3]++;
                    rows.add(new CaseRow(cleanName(id.getDisplayName()), "SKIPPED", reason == null ? "" : reason, 0L));
                }
            }

            @Override
            public void executionFinished(TestIdentifier id, TestExecutionResult result) {
                if (!id.isTest()) {
                    return;
                }
                long start = starts.getOrDefault(id.getUniqueId(), System.nanoTime());
                long durMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - start));
                String name = cleanName(id.getDisplayName());
                if (result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) {
                    counts[0]++;
                    rows.add(new CaseRow(name, "PASSED", "", durMs));
                } else {
                    Throwable t = result.getThrowable().orElse(null);
                    boolean isAssertion = t instanceof AssertionError;
                    if (isAssertion) {
                        counts[1]++;
                    } else {
                        counts[2]++;
                    }
                    String msg = t == null ? "Test failed" : t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                    rows.add(new CaseRow(name, isAssertion ? "FAILED" : "ERROR", truncate(msg, 600), durMs));
                }
            }
        });
        launcher.execute(req);

        String state = (counts[1] == 0 && counts[2] == 0 && counts[0] > 0) ? "PASSED" : "FAILED";
        StringBuilder sb = new StringBuilder();
        sb.append(RESULT_PREFIX)
            .append("{\"state\":\"").append(state).append('"')
            .append(",\"passed\":").append(counts[0])
            .append(",\"failed\":").append(counts[1])
            .append(",\"errors\":").append(counts[2])
            .append(",\"skipped\":").append(counts[3])
            .append(",\"cases\":[");
        for (int i = 0; i < rows.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            CaseRow r = rows.get(i);
            sb.append("{\"name\":").append(quote(r.name()))
                .append(",\"status\":\"").append(r.status()).append('"')
                .append(",\"message\":").append(quote(r.message()))
                .append(",\"durationMs\":").append(r.durationMs()).append('}');
        }
        sb.append("]}");
        System.out.println(sb);
        // Force exit so any leaked non-daemon threads from candidate code cannot hang the test runner!
        System.exit(0);
    }

    private static String cleanName(String displayName) {
        return displayName.endsWith("()") ? displayName.substring(0, displayName.length() - 2) : displayName;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String quote(String s) {
        if (s == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(s.length() + 16);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
