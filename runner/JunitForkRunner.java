import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Writes structured JSON results directly to the dedicated result file provided out-of-band by HotTestDaemon.
 */
public final class JunitForkRunner {
    private record CaseRow(String name, String status, String message, long durationMs) {}

    public static void main(String[] args) throws IOException {
        if (args.length < 1) {
            System.err.println("Usage: JunitForkRunner <testClassName> [--stdin-result | <resultFilePath>]");
            System.exit(2);
        }
        String className = args[0];
        Path resultFile = resolveResultFile(args);
        OutputStream resultOut = openLockedResultStream(resultFile);

        List<CaseRow> rows = Collections.synchronizedList(new ArrayList<>());
        Map<String, Long> starts = new ConcurrentHashMap<>();
        AtomicInteger passed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger skipped = new AtomicInteger();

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
                    skipped.incrementAndGet();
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
                    passed.incrementAndGet();
                    rows.add(new CaseRow(name, "PASSED", "", durMs));
                } else {
                    Throwable t = result.getThrowable().orElse(null);
                    boolean isAssertion = t instanceof AssertionError;
                    if (isAssertion) {
                        failed.incrementAndGet();
                    } else {
                        errors.incrementAndGet();
                    }
                    String msg = t == null ? "Test failed" : t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
                    rows.add(new CaseRow(name, isAssertion ? "FAILED" : "ERROR", truncate(msg, 600), durMs));
                }
            }
        });
        launcher.execute(req);

        String state = (failed.get() == 0 && errors.get() == 0 && passed.get() > 0) ? "PASSED" : "FAILED";
        StringBuilder sb = new StringBuilder();
        sb.append("{\"state\":\"").append(state).append('"')
            .append(",\"passed\":").append(passed.get())
            .append(",\"failed\":").append(failed.get())
            .append(",\"errors\":").append(errors.get())
            .append(",\"skipped\":").append(skipped.get())
            .append(",\"cases\":[");
        synchronized (rows) {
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
        }
        sb.append("]}");

        if (resultOut != null) {
            try (OutputStream out = resultOut) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } else {
            System.out.println(sb);
        }
        // Force exit so any leaked non-daemon threads from candidate code cannot hang the test runner!
        System.exit(0);
    }

    private static Path resolveResultFile(String[] args) throws IOException {
        if (args.length < 2) {
            return null;
        }
        if ("--stdin-result".equals(args[1])) {
            BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            String line = br.readLine();
            if (line == null || line.isBlank()) {
                throw new IOException("Missing result path on stdin");
            }
            return Path.of(line.trim());
        }
        return Path.of(args[1]);
    }

    private static OutputStream openLockedResultStream(Path resultFile) throws IOException {
        if (resultFile == null) {
            return null;
        }
        OutputStream out = Files.newOutputStream(resultFile);
        try {
            Files.setPosixFilePermissions(resultFile, PosixFilePermissions.fromString("r--------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            resultFile.toFile().setReadOnly();
        }
        return out;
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
