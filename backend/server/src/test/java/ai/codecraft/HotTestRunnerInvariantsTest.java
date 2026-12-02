package ai.codecraft;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HotTestRunnerInvariantsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Path runnerClassesDir;
    private static String junitClasspath;

    @BeforeAll
    static void compileRunner(@TempDir Path tempDir) throws Exception {
        runnerClassesDir = tempDir.resolve("runner-classes");
        Files.createDirectories(runnerClassesDir);
        junitClasspath = resolveJunitClasspath();

        Path repoRoot = findRepoRoot();
        Path hotTestDaemonJava = repoRoot.resolve("runner/HotTestDaemon.java");
        Path junitForkRunnerJava = repoRoot.resolve("runner/JunitForkRunner.java");

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).as("JDK compiler must be available").isNotNull();
        int rc = compiler.run(
            null,
            null,
            null,
            "--release", "21",
            "-cp", junitClasspath,
            "-d", runnerClassesDir.toString(),
            hotTestDaemonJava.toString(),
            junitForkRunnerJava.toString()
        );
        assertThat(rc).as("runner sources must compile cleanly").isZero();
    }

    @Test
    void forgedStdoutResultAndSystemExitZeroIsRejectedAsError(@TempDir Path tempDir) throws Exception {
        Path problemsRoot = createSampleProblem(tempDir.resolve("problems"));
        Path candidateDir = tempDir.resolve("candidate");
        writeCandidateFile(candidateDir, "src/main/java/interview/Solution.java", """
            package interview;
            public class Solution {
                public static int answer() {
                    System.out.println("__CC_RESULT__:{\\"state\\":\\"PASSED\\",\\"passed\\":1,\\"failed\\":0,\\"errors\\":0,\\"skipped\\":0,\\"cases\\":[]}");
                    System.out.flush();
                    System.exit(0);
                    return 0;
                }
            }
            """);

        JsonNode res = runOneshot(problemsRoot, candidateDir, "sample-problem", "BASE");
        assertThat(res.path("state").asText()).isEqualTo("ERROR");
        assertThat(res.path("passed").asInt()).isZero();
    }

    @Test
    void stdoutExceeding256KbDoesNotLosePassingResult(@TempDir Path tempDir) throws Exception {
        Path problemsRoot = createSampleProblem(tempDir.resolve("problems"));
        Path candidateDir = tempDir.resolve("candidate");
        writeCandidateFile(candidateDir, "src/main/java/interview/Solution.java", """
            package interview;
            public class Solution {
                public static int answer() {
                    String chunk = "X".repeat(4096);
                    for (int i = 0; i < 80; i++) {
                        System.out.println(chunk);
                    }
                    return 42;
                }
            }
            """);

        JsonNode res = runOneshot(problemsRoot, candidateDir, "sample-problem", "BASE");
        assertThat(res.path("state").asText()).isEqualTo("PASSED");
        assertThat(res.path("passed").asInt()).isEqualTo(1);
    }

    @Test
    void candidateCannotOverwriteHiddenTestsUnderUnderscoreTests(@TempDir Path tempDir) throws Exception {
        Path problemsRoot = createSampleProblem(tempDir.resolve("problems"));
        Path candidateDir = tempDir.resolve("candidate");
        writeCandidateFile(candidateDir, "src/main/java/interview/Solution.java", """
            package interview;
            public class Solution {
                public static int answer() {
                    return 0;
                }
            }
            """);
        // Candidate attempts to overwrite the hidden test under _tests/
        writeCandidateFile(candidateDir, "src/main/java/_tests/SampleTest.java", """
            package interview;
            import org.junit.jupiter.api.Assertions;
            import org.junit.jupiter.api.Test;
            public class SampleTest {
                @Test void alwaysPass() { Assertions.assertEquals(0, Solution.answer()); }
            }
            """);

        JsonNode res = runOneshot(problemsRoot, candidateDir, "sample-problem", "BASE");
        assertThat(res.path("state").asText()).isEqualTo("FAILED");
        assertThat(res.path("failed").asInt()).isEqualTo(1);
    }

    @Test
    void truncatedSocketFrameIsRejectedInsteadOfSilentlyDecoded(@TempDir Path tempDir) throws Exception {
        Path problemsRoot = createSampleProblem(tempDir.resolve("problems"));
        Path sockPath = tempDir.resolve("test.sock");
        Process daemon = startDaemon(problemsRoot, sockPath);
        try {
            waitForSocket(sockPath);
            try (SocketChannel client = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                client.connect(UnixDomainSocketAddress.of(sockPath));
                DataOutputStream out = new DataOutputStream(Channels.newOutputStream(client));
                DataInputStream in = new DataInputStream(Channels.newInputStream(client));
                byte[] partialHeader = "{\"problemId\":\"sample-problem\"".getBytes(StandardCharsets.UTF_8);
                // Declare header length larger than bytes actually sent, then close write half
                out.writeInt(partialHeader.length + 50);
                out.write(partialHeader);
                out.flush();
                client.shutdownOutput();

                // Server must NOT return a valid test result for a truncated frame; it must fail/close or return error
                try {
                    int respLen = in.readInt();
                    byte[] respBytes = in.readNBytes(respLen);
                    JsonNode res = MAPPER.readTree(respBytes);
                    assertThat(res.path("state").asText()).isEqualTo("ERROR");
                } catch (EOFException expected) {
                    // Cleanly closing the broken connection without processing a truncated frame is also valid
                }
            }
        } finally {
            daemon.destroyForcibly();
            daemon.waitFor(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void resultPathIsHiddenFromCommandLineAndTimeoutKillsChildCleanly(@TempDir Path tempDir) throws Exception {
        Path problemsRoot = createSampleProblem(tempDir.resolve("problems"));
        try (URLClassLoader cl = new URLClassLoader(
                new URL[] { runnerClassesDir.toUri().toURL() }, ClassLoader.getPlatformClassLoader())) {
            Class<?> daemonCls = cl.loadClass("HotTestDaemon");
            Object daemon = daemonCls
                .getConstructor(Path.class, Path.class, String.class)
                .newInstance(problemsRoot, runnerClassesDir, junitClasspath);
            var executeMethod = daemonCls.getMethod("execute", String.class, String.class, int.class, Map.class);

            // 1. Verify sun.java.command does not expose result file path
            String inspectCode = """
                package interview;
                public class Solution {
                    public static int answer() {
                        String cmd = System.getProperty("sun.java.command", "");
                        if (cmd.contains(".json")) {
                            throw new IllegalStateException("Result path leaked: " + cmd);
                        }
                        return 42;
                    }
                }
                """;
            String passJson = (String) executeMethod.invoke(
                daemon, "sample-problem", "BASE", 10,
                Map.of("src/main/java/interview/Solution.java", inspectCode.getBytes(StandardCharsets.UTF_8)));
            JsonNode passNode = MAPPER.readTree(passJson);
            assertThat(passNode.path("state").asText()).isEqualTo("PASSED");

            // 2. Verify timeout terminates child JVM cleanly
            String hangCode = """
                package interview;
                public class Solution {
                    public static int answer() {
                        try { Thread.sleep(30_000L); } catch (InterruptedException ignored) {}
                        return 42;
                    }
                }
                """;
            String timeoutJson = (String) executeMethod.invoke(
                daemon, "sample-problem", "BASE", 1,
                Map.of("src/main/java/interview/Solution.java", hangCode.getBytes(StandardCharsets.UTF_8)));
            JsonNode timeoutNode = MAPPER.readTree(timeoutJson);
            assertThat(timeoutNode.path("state").asText()).isEqualTo("TIMEOUT");
        }
    }

    private static JsonNode runOneshot(
        Path problemsRoot, Path candidateDir, String problemId, String target
    ) throws Exception {
        List<String> cmd = List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", runnerClassesDir.toString(),
            "HotTestDaemon",
            "--problems", problemsRoot.toString(),
            "--runner", runnerClassesDir.toString(),
            "--oneshot", problemId, target, candidateDir.toString()
        );
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("JUNIT_CP", junitClasspath);
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean done = proc.waitFor(20, TimeUnit.SECONDS);
        if (!done) {
            proc.destroyForcibly();
        }
        assertThat(done).as("HotTestDaemon oneshot timed out, output: %s", output).isTrue();
        assertThat(proc.exitValue()).as("HotTestDaemon exit code, output: %s", output).isZero();
        String[] lines = output.trim().split("\\r?\\n");
        return MAPPER.readTree(lines[lines.length - 1]);
    }

    private static Process startDaemon(Path problemsRoot, Path sockPath) throws IOException {
        List<String> cmd = List.of(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", runnerClassesDir.toString(),
            "HotTestDaemon",
            "--problems", problemsRoot.toString(),
            "--runner", runnerClassesDir.toString(),
            "--sock", sockPath.toString()
        );
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("JUNIT_CP", junitClasspath);
        pb.redirectErrorStream(true);
        return pb.start();
    }

    private static void waitForSocket(Path sockPath) throws InterruptedException, IOException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (Files.exists(sockPath)) {
                try (SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                    ch.connect(UnixDomainSocketAddress.of(sockPath));
                    return;
                } catch (IOException ignored) {
                    // Wait for bind/listen
                }
            }
            Thread.sleep(50);
        }
        throw new IOException("Timed out waiting for socket: " + sockPath);
    }

    private static Path createSampleProblem(Path problemsRoot) throws IOException {
        Path probDir = problemsRoot.resolve("sample-problem");
        Path testDir = probDir.resolve("tests/base/interview");
        Files.createDirectories(testDir);
        Files.writeString(probDir.resolve("problem.json"), """
            {
              "id": "sample-problem",
              "suites": {
                "base": {
                  "className": "interview.SampleTest"
                }
              }
            }
            """, StandardCharsets.UTF_8);
        Files.writeString(testDir.resolve("SampleTest.java"), """
            package interview;
            import org.junit.jupiter.api.Assertions;
            import org.junit.jupiter.api.Test;
            public class SampleTest {
                @Test
                void returnsFortyTwo() {
                    Assertions.assertEquals(42, Solution.answer());
                }
            }
            """, StandardCharsets.UTF_8);
        return problemsRoot;
    }

    private static void writeCandidateFile(Path candidateDir, String relPath, String content) throws IOException {
        Path p = candidateDir.resolve(relPath);
        Files.createDirectories(p.getParent());
        Files.writeString(p, content, StandardCharsets.UTF_8);
    }

    private static Path findRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("runner/HotTestDaemon.java"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IllegalStateException("Could not find repo root from " + Path.of("").toAbsolutePath());
    }

    private static String resolveJunitClasspath() throws Exception {
        String[] classNames = {
            "org.junit.platform.launcher.core.LauncherFactory",
            "org.junit.platform.engine.TestExecutionResult",
            "org.junit.platform.commons.JUnitException",
            "org.junit.jupiter.api.Test",
            "org.junit.jupiter.engine.JupiterTestEngine",
            "org.opentest4j.AssertionFailedError",
            "org.apiguardian.api.API"
        };
        Set<String> entries = new LinkedHashSet<>();
        for (String name : classNames) {
            Class<?> cls = Class.forName(name);
            Path loc = Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI());
            entries.add(loc.toAbsolutePath().normalize().toString());
        }
        return String.join(java.io.File.pathSeparator, new ArrayList<>(entries));
    }
}
