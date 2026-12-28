package jraft.sim;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Cross-checks simulator histories with the independent Go/Porcupine checker (runs in CI). */
class PorcupineCheckerIntegrationTest {
    @Test
    void generatedHistoryIsCheckedWhenGoIsInstalled() throws Exception {
        assumeCheckerRunnable();
        long seed = 9001;
        ChaosTest.runSeed(seed);
        CheckerRun run = runChecker(seed);
        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(run.output()).contains("OK");
    }

    @Test
    void porcupineAlsoFlagsTheStaleReadHistory() throws Exception {
        assumeCheckerRunnable();
        long seed = 22;
        try {
            ChaosTest.runSeed(seed, true); // without ReadIndex: expected to fail the Java checker
        } catch (IllegalStateException expected) {
            // the history file is still written; now ask Porcupine
        }
        CheckerRun run = runChecker(seed);
        assertThat(run.output()).as(run.output()).contains("ILLEGAL");
        assertThat(run.exitCode()).isEqualTo(1);
    }

    @Test
    void shardedHistoryWithMigrationsIsLinearizable() throws Exception {
        assumeCheckerRunnable();
        ShardedChaosTest.runSeed(1);
        CheckerRun run = runChecker("sharded-1");
        assertThat(run.exitCode()).as(run.output()).isZero();
        assertThat(run.output()).contains("OK");
    }

    private record CheckerRun(int exitCode, String output) { }

    private static CheckerRun runChecker(long seed) throws Exception { return runChecker(String.valueOf(seed)); }

    private static CheckerRun runChecker(String historyName) throws Exception {
        // Gradle runs tests from sim/, so resolve the checker from the repository root.
        Path repoRoot = Path.of(System.getProperty("jraft.repoRoot", "..")).toAbsolutePath();
        Path checkerDirectory = repoRoot.resolve("tools").resolve("porcupine-check");
        Path history = Path.of("build", "histories", historyName + ".jsonl").toAbsolutePath();
        ProcessBuilder builder = new ProcessBuilder("go", "run", ".", history.toString())
                .directory(checkerDirectory.toFile()).redirectErrorStream(true);
        builder.environment().put("GOFLAGS", "-mod=mod");   // fetch porcupine / fill go.sum on first run
        Process process = builder.start();
        boolean finished = process.waitFor(120, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        assertThat(finished).as("Porcupine checker should finish").isTrue();
        return new CheckerRun(process.exitValue(), new String(process.getInputStream().readAllBytes()));
    }

    private static Boolean checkerBuilds;
    private static String buildOutput = "";

    /**
     * Skips (with the reason) when Go is missing, or when the checker cannot be built because the
     * porcupine module cannot be downloaded (offline machine). In CI (env CI=true) or with
     * -Djraft.requirePorcupine=true, a checker that does not build is a FAILURE, never a skip.
     */
    private static void assumeCheckerRunnable() throws Exception {
        boolean required = "true".equalsIgnoreCase(System.getenv("CI")) || Boolean.getBoolean("jraft.requirePorcupine");
        if (!goAvailable()) {
            assertThat(required).as("Go is required in CI but not installed").isFalse();
            assumeTrue(false, "Go 1.22 is not installed; skipping Porcupine history check");
        }
        if (checkerBuilds == null) {
            Path repoRoot = Path.of(System.getProperty("jraft.repoRoot", "..")).toAbsolutePath();
            ProcessBuilder builder = new ProcessBuilder("go", "build", "-o", System.getProperty("java.io.tmpdir")
                    + "/porcupine-check-test", ".").directory(repoRoot.resolve("tools").resolve("porcupine-check").toFile())
                    .redirectErrorStream(true);
            builder.environment().put("GOFLAGS", "-mod=mod");
            Process process = builder.start();
            boolean finished = process.waitFor(300, TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            buildOutput = new String(process.getInputStream().readAllBytes());
            checkerBuilds = finished && process.exitValue() == 0;
        }
        if (!checkerBuilds) {
            assertThat(required).as("Porcupine checker must build in CI: " + buildOutput).isFalse();
            assumeTrue(false, "Porcupine checker could not be built (offline? run `cd tools/porcupine-check && go mod tidy`): "
                    + buildOutput.lines().findFirst().orElse(""));
        }
    }

    private static boolean goAvailable() {
        try {
            Process process = new ProcessBuilder("go", "version").start();
            boolean finished = process.waitFor(10, TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            return finished && process.exitValue() == 0;
        } catch (Exception unavailable) {
            return false;
        }
    }
}
