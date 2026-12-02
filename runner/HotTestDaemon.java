import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * L2 Hot-Test Runner Daemon:
 * - Warm resident JDK 21 JavaCompiler (~20-35ms compile)
 * - Forks isolated child JVM with JUnit 5 AppCDS + -XX:TieredStopAtLevel=1 (~130-180ms test)
 * - 100% immune to System.exit, leaked threads, static pollution, and infinite loops.
 */
public final class HotTestDaemon {
    private static final String RESULT_PREFIX = "__CC_RESULT__:";
    private static final int MAX_OUTPUT_BYTES = 256 * 1024;
    private static final JavaCompiler COMPILER = ToolProvider.getSystemJavaCompiler();

    private final Path problemsRoot;
    private final Path runnerDir;
    private final String junitClasspath;
    private final Path appCdsArchive;

    public HotTestDaemon(Path problemsRoot, Path runnerDir) {
        this.problemsRoot = problemsRoot;
        this.runnerDir = runnerDir;
        String envCp = System.getenv("JUNIT_CP");
        this.junitClasspath = (envCp != null && !envCp.isBlank())
            ? envCp
            : runnerDir.resolve("junit-platform-console-standalone.jar").toAbsolutePath().normalize().toString();
        this.appCdsArchive = runnerDir.resolve("junit-appcds.jsa").toAbsolutePath().normalize();
    }

    public static void main(String[] args) throws Exception {
        if (COMPILER == null) {
            throw new IllegalStateException("JDK JavaCompiler unavailable (run with JDK, not JRE)");
        }
        String sockPath = "/run/codecraft/test.sock";
        Path problemsRoot = Path.of(System.getenv().getOrDefault("PROBLEMS_ROOT", "/opt/problems"));
        Path runnerDir = Path.of(System.getenv().getOrDefault("RUNNER_DIR", "/opt/runner"));

        String oneshotProblem = null;
        String oneshotTarget = "BASE";
        Path oneshotSrc = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--sock" -> sockPath = args[++i];
                case "--problems" -> problemsRoot = Path.of(args[++i]);
                case "--runner" -> runnerDir = Path.of(args[++i]);
                case "--oneshot" -> {
                    oneshotProblem = args[++i];
                    oneshotTarget = args[++i];
                    oneshotSrc = Path.of(args[++i]);
                }
                default -> { }
            }
        }

        HotTestDaemon daemon = new HotTestDaemon(problemsRoot, runnerDir);
        if (oneshotProblem != null) {
            Map<String, byte[]> files = loadSourceDir(oneshotSrc);
            String json = daemon.execute(oneshotProblem, oneshotTarget, 30, files);
            System.out.println(json);
            return;
        }
        daemon.serveUnixSocket(Path.of(sockPath));
    }

    private void serveUnixSocket(Path sock) throws IOException {
        Files.createDirectories(sock.getParent());
        Files.deleteIfExists(sock);
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(sock));
            System.err.println("HotTestDaemon listening on " + sock);
            while (true) {
                try (SocketChannel client = server.accept()) {
                    handleConnection(client);
                } catch (Exception ex) {
                    System.err.println("HotTestDaemon connection error: " + ex.getMessage());
                }
            }
        }
    }

    private void handleConnection(SocketChannel client) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(client)));
        DataOutputStream out = new DataOutputStream(Channels.newOutputStream(client));
        int headerLen = in.readInt();
        if (headerLen <= 0 || headerLen > 64 * 1024) {
            writeResponse(out, errorJson("Invalid header length"));
            return;
        }
        String headerJson = new String(in.readNBytes(headerLen), StandardCharsets.UTF_8);
        String problemId = extractJsonString(headerJson, "problemId");
        String target = extractJsonString(headerJson, "target");
        int timeoutSec = Math.max(5, Math.min(120, extractJsonInt(headerJson, "timeoutSeconds", 30)));
        int fileCount = Math.max(0, Math.min(500, extractJsonInt(headerJson, "fileCount", 0)));

        Map<String, byte[]> files = new LinkedHashMap<>();
        for (int i = 0; i < fileCount; i++) {
            int pathLen = in.readInt();
            if (pathLen <= 0 || pathLen > 1024) {
                writeResponse(out, errorJson("Invalid file path length"));
                return;
            }
            String relPath = new String(in.readNBytes(pathLen), StandardCharsets.UTF_8);
            int contentLen = in.readInt();
            if (contentLen < 0 || contentLen > 2 * 1024 * 1024) {
                writeResponse(out, errorJson("File exceeds 2MB limit"));
                return;
            }
            byte[] content = in.readNBytes(contentLen);
            files.put(relPath, content);
        }
        String result = execute(problemId, target, timeoutSec, files);
        writeResponse(out, result);
    }

    private static void writeResponse(DataOutputStream out, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
    }

    public String execute(String problemId, String target, int timeoutSec, Map<String, byte[]> candidateFiles) {
        if (problemId == null || !problemId.matches("[a-z0-9-]+")) {
            return errorJson("Invalid problemId");
        }
        String suiteKey = "CHALLENGE".equalsIgnoreCase(target) ? "challenge" : "base";
        Path problemDir = problemsRoot.resolve(problemId);
        Path testDir = problemDir.resolve("tests").resolve(suiteKey);
        Path problemJsonPath = problemDir.resolve("problem.json");
        if (!Files.isDirectory(testDir) || !Files.isRegularFile(problemJsonPath)) {
            return errorJson("Problem or test suite not found: " + problemId + "/" + suiteKey);
        }

        Path workDir = null;
        try {
            String suiteClass = resolveSuiteClassName(problemJsonPath, suiteKey);
            workDir = Files.createTempDirectory("cc-run-" + UUID.randomUUID().toString().substring(0, 8));
            Path srcDir = workDir.resolve("src");
            Path outDir = workDir.resolve("classes");
            Files.createDirectories(srcDir);
            Files.createDirectories(outDir);

            List<Path> javaSources = new ArrayList<>();
            for (var entry : candidateFiles.entrySet()) {
                String rel = entry.getKey().replace('\\', '/');
                if (rel.startsWith("/") || rel.contains("..") || !rel.endsWith(".java")) {
                    continue;
                }
                if (!rel.startsWith("src/main/java/")) {
                    continue;
                }
                Path dest = srcDir.resolve(rel.substring("src/main/java/".length())).normalize();
                if (!dest.startsWith(srcDir)) {
                    continue;
                }
                Files.createDirectories(dest.getParent());
                Files.write(dest, entry.getValue());
                javaSources.add(dest);
            }

            try (var stream = Files.walk(testDir)) {
                List<Path> testFiles = stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
                for (Path tf : testFiles) {
                    Path dest = srcDir.resolve("_tests").resolve(testDir.relativize(tf));
                    Files.createDirectories(dest.getParent());
                    Files.copy(tf, dest);
                    javaSources.add(dest);
                }
            }

            // Phase 1: Warm in-process JavaCompiler
            long compileStart = System.nanoTime();
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            boolean compiled;
            try (StandardJavaFileManager fm = COMPILER.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
                Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(javaSources);
                List<String> opts = List.of(
                    "--release", "21",
                    "-proc:none",
                    "-cp", junitClasspath,
                    "-d", outDir.toAbsolutePath().toString()
                );
                compiled = Boolean.TRUE.equals(COMPILER.getTask(null, fm, diagnostics, opts, null, units).call());
            }
            long compileMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - compileStart);

            if (!compiled) {
                return compileErrorJson(compileMs, diagnostics.getDiagnostics(), srcDir);
            }

            // Phase 2: Fork isolated child JVM (AppCDS + TieredStopAtLevel=1)
            long testStart = System.nanoTime();
            List<String> cmd = new ArrayList<>();
            cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
            cmd.add("-XX:TieredStopAtLevel=1");
            cmd.add("-Xmx256m");
            if (Files.isRegularFile(appCdsArchive)) {
                cmd.add("-XX:SharedArchiveFile=" + appCdsArchive.toAbsolutePath());
            }
            String cp = buildChildClasspath(outDir);
            cmd.add("-cp");
            cmd.add(cp);
            cmd.add("JunitForkRunner");
            cmd.add(suiteClass);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            ByteArrayOutputStream outputBuf = new ByteArrayOutputStream();
            Thread reader = Thread.ofVirtual().start(() -> readBounded(proc.getInputStream(), outputBuf));

            boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
            long testMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - testStart);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(2, TimeUnit.SECONDS);
                reader.join(1000);
                return "{\"state\":\"TIMEOUT\",\"passed\":0,\"failed\":0,\"errors\":0,\"skipped\":0,"
                    + "\"compileMs\":" + compileMs + ",\"testMs\":" + testMs
                    + ",\"compileErrors\":[],\"cases\":[],\"output\":"
                    + jsonQuote("Test execution timed out after " + timeoutSec + "s\n"
                    + outputBuf.toString(StandardCharsets.UTF_8)) + "}";
            }
            reader.join(2000);

            String rawOut = outputBuf.toString(StandardCharsets.UTF_8);
            String resultJson = null;
            StringBuilder cleanOutput = new StringBuilder();
            for (String line : rawOut.split("\\r?\\n")) {
                if (line.startsWith(RESULT_PREFIX)) {
                    resultJson = line.substring(RESULT_PREFIX.length());
                } else {
                    if (!cleanOutput.isEmpty()) {
                        cleanOutput.append('\n');
                    }
                    cleanOutput.append(line);
                }
            }
            if (resultJson == null) {
                int exit = proc.exitValue();
                return "{\"state\":\"ERROR\",\"passed\":0,\"failed\":0,\"errors\":1,\"skipped\":0,"
                    + "\"compileMs\":" + compileMs + ",\"testMs\":" + testMs
                    + ",\"compileErrors\":[],\"cases\":[],\"output\":"
                    + jsonQuote("Child test JVM exited unexpectedly (code=" + exit + ")\n" + cleanOutput) + "}";
            }
            // Inject compileMs, testMs, and cleanOutput into child result JSON
            return resultJson.substring(0, resultJson.length() - 1)
                + ",\"compileMs\":" + compileMs
                + ",\"testMs\":" + testMs
                + ",\"compileErrors\":[]"
                + ",\"output\":" + jsonQuote(cleanOutput.toString())
                + "}";
        } catch (Exception ex) {
            return errorJson("Runner failure: " + ex.getMessage());
        } finally {
            if (workDir != null) {
                deleteQuietly(workDir);
            }
        }
    }

    String buildChildClasspath(Path outDir) {
        Path runnerJar = runnerDir.resolve("runner.jar").toAbsolutePath().normalize();
        String runnerEntry = Files.isRegularFile(runnerJar)
            ? runnerJar.toString()
            : runnerDir.toAbsolutePath().normalize().toString();
        // Keep the AppCDS dump-time classpath prefix (junit.jar + runner.jar) first so the shared archive hits.
        return junitClasspath + java.io.File.pathSeparator
            + runnerEntry + java.io.File.pathSeparator
            + outDir.toAbsolutePath().normalize();
    }

    private static String compileErrorJson(long compileMs, List<Diagnostic<? extends JavaFileObject>> diags, Path srcDir) {
        StringBuilder errs = new StringBuilder("[");
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (var d : diags) {
            if (d.getKind() != Diagnostic.Kind.ERROR) {
                continue;
            }
            if (count++ > 0) {
                errs.append(',');
            }
            String file = "unknown";
            if (d.getSource() != null) {
                String uri = d.getSource().toUri().getPath();
                String srcPrefix = srcDir.toUri().getPath();
                if (uri.startsWith(srcPrefix)) {
                    String rel = uri.substring(srcPrefix.length());
                    file = rel.startsWith("_tests/") ? "<hidden-test>" : "src/main/java/" + rel;
                } else {
                    file = d.getSource().getName();
                }
            }
            long line = Math.max(0, d.getLineNumber());
            long col = Math.max(0, d.getColumnNumber());
            String msg = d.getMessage(Locale.ROOT);
            errs.append("{\"file\":").append(jsonQuote(file))
                .append(",\"line\":").append(line)
                .append(",\"column\":").append(col)
                .append(",\"message\":").append(jsonQuote(msg)).append('}');
            out.append(file).append(':').append(line).append(':').append(col).append(": ").append(msg).append('\n');
        }
        errs.append(']');
        return "{\"state\":\"COMPILE_ERROR\",\"passed\":0,\"failed\":0,\"errors\":0,\"skipped\":0,"
            + "\"compileMs\":" + compileMs + ",\"testMs\":0,\"compileErrors\":" + errs
            + ",\"cases\":[],\"output\":" + jsonQuote(out.toString()) + "}";
    }

    private static String resolveSuiteClassName(Path problemJson, String suiteKey) throws IOException {
        String content = Files.readString(problemJson, StandardCharsets.UTF_8);
        int idx = content.indexOf("\"" + suiteKey + "\"");
        if (idx < 0) {
            throw new IllegalStateException("Suite not found in problem.json: " + suiteKey);
        }
        String sub = content.substring(idx);
        String cls = extractJsonString(sub, "className");
        if (cls == null || cls.isBlank()) {
            throw new IllegalStateException("className missing in problem.json for " + suiteKey);
        }
        return cls;
    }

    private static Map<String, byte[]> loadSourceDir(Path dir) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        try (var stream = Files.walk(dir)) {
            for (Path p : stream.filter(f -> Files.isRegularFile(f) && f.toString().endsWith(".java")).toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                out.put(rel, Files.readAllBytes(p));
            }
        }
        return out;
    }

    private static void readBounded(InputStream in, ByteArrayOutputStream out) {
        try {
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                int take = Math.min(n, MAX_OUTPUT_BYTES - total);
                if (take > 0) {
                    out.write(buf, 0, take);
                    total += take;
                }
            }
        } catch (IOException ignored) {
            // stream closed
        }
    }

    private static void deleteQuietly(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // ignore
                }
            });
        } catch (IOException ignored) {
            // ignore
        }
    }

    private static String extractJsonString(String json, String key) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) {
            return null;
        }
        int colon = json.indexOf(':', idx + needle.length());
        int q1 = json.indexOf('"', colon + 1);
        int q2 = json.indexOf('"', q1 + 1);
        return (q1 > 0 && q2 > q1) ? json.substring(q1 + 1, q2) : null;
    }

    private static int extractJsonInt(String json, String key, int def) {
        String needle = "\"" + key + "\"";
        int idx = json.indexOf(needle);
        if (idx < 0) {
            return def;
        }
        int colon = json.indexOf(':', idx + needle.length());
        if (colon < 0) {
            return def;
        }
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        int start = i;
        while (i < json.length() && (Character.isDigit(json.charAt(i)) || json.charAt(i) == '-')) {
            i++;
        }
        try {
            return Integer.parseInt(json.substring(start, i));
        } catch (Exception ex) {
            return def;
        }
    }

    private static String errorJson(String msg) {
        return "{\"state\":\"ERROR\",\"passed\":0,\"failed\":0,\"errors\":1,\"skipped\":0,"
            + "\"compileMs\":0,\"testMs\":0,\"compileErrors\":[],\"cases\":[],\"output\":" + jsonQuote(msg) + "}";
    }

    static String jsonQuote(String s) {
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
