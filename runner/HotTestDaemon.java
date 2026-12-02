import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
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
 * - Reads structured test results from a dedicated out-of-band file (immune to stdout forgery & truncation).
 */
public final class HotTestDaemon {
    private static final int MAX_OUTPUT_BYTES = 256 * 1024;
    private static final JavaCompiler COMPILER = ToolProvider.getSystemJavaCompiler();

    private final Path problemsRoot;
    private final Path runnerDir;
    private final String junitClasspath;
    private final Path appCdsArchive;

    public HotTestDaemon(Path problemsRoot, Path runnerDir) {
        this(problemsRoot, runnerDir, System.getenv("JUNIT_CP"));
    }

    public HotTestDaemon(Path problemsRoot, Path runnerDir, String junitClasspath) {
        this.problemsRoot = problemsRoot;
        this.runnerDir = runnerDir;
        this.junitClasspath = (junitClasspath != null && !junitClasspath.isBlank())
            ? junitClasspath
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
        String headerJson = new String(readExact(in, headerLen), StandardCharsets.UTF_8);
        Map<String, Object> header = parseJsonObjectOrNull(headerJson);
        if (header == null) {
            writeResponse(out, errorJson("Invalid header JSON"));
            return;
        }
        String problemId = getString(header, "problemId");
        String target = getString(header, "target");
        int timeoutSec = Math.max(5, Math.min(120, getInt(header, "timeoutSeconds", 30)));
        int fileCount = getInt(header, "fileCount", 0);
        if (fileCount < 0 || fileCount > 500) {
            writeResponse(out, errorJson("Invalid fileCount"));
            return;
        }

        Map<String, byte[]> files = new LinkedHashMap<>();
        for (int i = 0; i < fileCount; i++) {
            int pathLen = in.readInt();
            if (pathLen <= 0 || pathLen > 1024) {
                writeResponse(out, errorJson("Invalid file path length"));
                return;
            }
            String relPath = new String(readExact(in, pathLen), StandardCharsets.UTF_8);
            int contentLen = in.readInt();
            if (contentLen < 0 || contentLen > 2 * 1024 * 1024) {
                writeResponse(out, errorJson("File exceeds 2MB limit"));
                return;
            }
            byte[] content = readExact(in, contentLen);
            files.put(relPath, content);
        }
        String result = execute(problemId, target, timeoutSec, files);
        writeResponse(out, result);
    }

    private static byte[] readExact(DataInputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        in.readFully(buf);
        return buf;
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
        Path resultFile = null;
        try {
            String suiteClass = resolveSuiteClassName(problemJsonPath, suiteKey);
            workDir = Files.createTempDirectory("cc-run-" + UUID.randomUUID().toString().substring(0, 8));
            resultFile = Files.createTempFile("cc-res-" + UUID.randomUUID() + "-", ".json");
            Path srcDir = workDir.resolve("src");
            Path testsSrcDir = workDir.resolve("_tests");
            Path outDir = workDir.resolve("classes");
            Files.createDirectories(srcDir);
            Files.createDirectories(testsSrcDir);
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
                String sub = rel.substring("src/main/java/".length());
                if (sub.isEmpty() || sub.equals("_tests") || sub.startsWith("_tests/") || sub.contains("/_tests/")) {
                    continue;
                }
                Path dest = srcDir.resolve(sub).normalize();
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
                    Path dest = testsSrcDir.resolve(testDir.relativize(tf));
                    Files.createDirectories(dest.getParent());
                    Files.copy(tf, dest);
                    javaSources.add(dest);
                }
            }
            if (javaSources.isEmpty()) {
                return errorJson("No Java sources to compile");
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
                return compileErrorJson(compileMs, diagnostics.getDiagnostics(), srcDir, testsSrcDir);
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
            cmd.add("--stdin-result");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(workDir.toFile());
            pb.redirectErrorStream(true);

            BoundedOutput outputBuf = new BoundedOutput(MAX_OUTPUT_BYTES);
            Process proc = null;
            Thread reader = null;
            long testMs;
            int exitCode;
            try {
                proc = pb.start();
                try (var procIn = proc.getOutputStream()) {
                    procIn.write((resultFile.toAbsolutePath() + "\n").getBytes(StandardCharsets.UTF_8));
                    procIn.flush();
                }
                final InputStream procOut = proc.getInputStream();
                reader = Thread.ofVirtual().start(() -> readBounded(procOut, outputBuf));

                boolean finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS);
                testMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - testStart);
                if (!finished) {
                    proc.destroyForcibly();
                    proc.waitFor(2, TimeUnit.SECONDS);
                    closeQuietly(procOut);
                    reader.join(1000);
                    return "{\"state\":\"TIMEOUT\",\"passed\":0,\"failed\":0,\"errors\":0,\"skipped\":0,"
                        + "\"compileMs\":" + compileMs + ",\"testMs\":" + testMs
                        + ",\"compileErrors\":[],\"cases\":[],\"output\":"
                        + jsonQuote("Test execution timed out after " + timeoutSec + "s\n"
                        + outputBuf.toUtf8String()) + "}";
                }
                reader.join(2000);
                exitCode = proc.exitValue();
            } finally {
                if (proc != null) {
                    if (proc.isAlive()) {
                        proc.destroyForcibly();
                        try {
                            proc.waitFor(2, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    closeQuietly(proc.getInputStream());
                    closeQuietly(proc.getErrorStream());
                    closeQuietly(proc.getOutputStream());
                }
                if (reader != null && reader.isAlive()) {
                    try {
                        reader.join(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            String cleanOutput = outputBuf.toUtf8String();
            String resultJson = Files.isRegularFile(resultFile)
                ? Files.readString(resultFile, StandardCharsets.UTF_8).trim()
                : "";
            Map<String, Object> parsedResult = resultJson.isEmpty() ? null : parseJsonObjectOrNull(resultJson);
            if (parsedResult == null || !(parsedResult.get("state") instanceof String)) {
                return "{\"state\":\"ERROR\",\"passed\":0,\"failed\":0,\"errors\":1,\"skipped\":0,"
                    + "\"compileMs\":" + compileMs + ",\"testMs\":" + testMs
                    + ",\"compileErrors\":[],\"cases\":[],\"output\":"
                    + jsonQuote("Child test JVM exited unexpectedly (code=" + exitCode + ")\n" + cleanOutput) + "}";
            }
            // Inject compileMs, testMs, and cleanOutput into validated child result JSON
            return resultJson.substring(0, resultJson.length() - 1)
                + ",\"compileMs\":" + compileMs
                + ",\"testMs\":" + testMs
                + ",\"compileErrors\":[]"
                + ",\"output\":" + jsonQuote(cleanOutput)
                + "}";
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return errorJson("Runner interrupted: " + ex.getMessage());
        } catch (Exception ex) {
            return errorJson("Runner failure: " + ex.getMessage());
        } finally {
            if (resultFile != null) {
                try {
                    resultFile.toFile().setWritable(true);
                    Files.deleteIfExists(resultFile);
                } catch (IOException ignored) {
                    // ignore
                }
            }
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

    private static String compileErrorJson(
        long compileMs, List<Diagnostic<? extends JavaFileObject>> diags, Path srcDir, Path testsSrcDir
    ) {
        StringBuilder errs = new StringBuilder("[");
        StringBuilder out = new StringBuilder();
        int count = 0;
        String testsPrefix = testsSrcDir.toUri().getPath();
        String srcPrefix = srcDir.toUri().getPath();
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
                if (uri.startsWith(testsPrefix)) {
                    file = "<hidden-test>";
                } else if (uri.startsWith(srcPrefix)) {
                    file = "src/main/java/" + uri.substring(srcPrefix.length());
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
        Map<String, Object> root = parseJsonObjectOrNull(content);
        if (root == null || !(root.get("suites") instanceof Map<?, ?> suites)) {
            throw new IllegalStateException("suites missing in problem.json");
        }
        Object suiteObj = suites.get(suiteKey);
        if (!(suiteObj instanceof Map<?, ?> suiteMap)) {
            throw new IllegalStateException("Suite not found in problem.json: " + suiteKey);
        }
        Object cls = suiteMap.get("className");
        if (!(cls instanceof String s) || s.isBlank()) {
            throw new IllegalStateException("className missing in problem.json for " + suiteKey);
        }
        return s;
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

    private static void readBounded(InputStream in, BoundedOutput out) {
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.append(buf, 0, n);
            }
        } catch (IOException ignored) {
            // stream closed
        }
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // ignore
            }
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

    private static String getString(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof String s ? s : null;
    }

    private static int getInt(Map<String, Object> map, String key, int def) {
        Object v = map.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonObjectOrNull(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonParser parser = new JsonParser(json);
            Object val = parser.parseValue();
            parser.skipWs();
            if (!parser.atEnd() || !(val instanceof Map<?, ?> map)) {
                return null;
            }
            return (Map<String, Object>) map;
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static final class BoundedOutput {
        private final int maxBytes;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        BoundedOutput(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        synchronized void append(byte[] b, int off, int len) {
            int remaining = maxBytes - buf.size();
            if (remaining <= 0 || len <= 0) {
                return;
            }
            buf.write(b, off, Math.min(len, remaining));
        }

        synchronized String toUtf8String() {
            return buf.toString(StandardCharsets.UTF_8);
        }
    }

    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }

        boolean atEnd() {
            return pos >= s.length();
        }

        Object parseValue() {
            skipWs();
            if (atEnd()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't', 'f' -> parseBoolean();
                case 'n' -> parseNull();
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                expect(':');
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (peek('}')) {
                    pos++;
                    return map;
                }
                expect(',');
            }
        }

        private List<Object> parseArray() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWs();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (peek(']')) {
                    pos++;
                    return list;
                }
                expect(',');
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("Unterminated escape");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape: " + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Boolean parseBoolean() {
            if (s.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException("Invalid boolean");
        }

        private Object parseNull() {
            if (s.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IllegalArgumentException("Invalid null");
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') {
                pos++;
            }
            boolean isFloat = false;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                pos++;
            }
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) {
                    pos++;
                }
            }
            String num = s.substring(start, pos);
            return isFloat ? Double.parseDouble(num) : Long.parseLong(num);
        }

        private boolean peek(char c) {
            return pos < s.length() && s.charAt(pos) == c;
        }

        private void expect(char expected) {
            if (pos >= s.length() || s.charAt(pos) != expected) {
                throw new IllegalArgumentException("Expected '" + expected + "' at " + pos);
            }
            pos++;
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
