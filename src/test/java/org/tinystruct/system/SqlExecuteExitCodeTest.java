package org.tinystruct.system;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exit status of the dispatcher process, checked in a child JVM.
 * <p>
 * <b>Validates: Requirements 2.1, 2.3, 3.6</b>
 */
class SqlExecuteExitCodeTest {

    @TempDir
    Path tempDir;

    @Test
    void missingScriptFileExitsOneAndNamesTheFileOnStderr() throws Exception {
        String missing = tempDir.resolve("does-not-exist.sql").toString();
        Result r = runChild("sql-execute", "--sql-file", missing);
        assertEquals(1, r.exitCode, "stdout:\n" + r.stdout + "\nstderr:\n" + r.stderr);
        assertTrue(r.stderr.contains("SQL script file not found: " + missing), "stderr:\n" + r.stderr);
    }

    @Test
    void versionExitsZero() throws Exception {
        Result r = runChild("--version");
        assertEquals(0, r.exitCode, "stdout:\n" + r.stdout + "\nstderr:\n" + r.stderr);
        assertTrue(r.stdout.contains("Dispatcher"), r.stdout);
    }

    private static final class Result {
        final int exitCode;
        final String stdout;
        final String stderr;

        Result(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private Result runChild(String... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(System.getProperty("java.home") + File.separator + "bin" + File.separator + "java");
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add("-Dtinystruct.agent.files=false");
        command.add("org.tinystruct.system.Dispatcher");
        Collections.addAll(command, args);

        Path workDir = Files.createTempDirectory(tempDir, "child");
        Path stdout = tempDir.resolve("stdout-" + System.nanoTime() + ".txt");
        Path stderr = tempDir.resolve("stderr-" + System.nanoTime() + ".txt");
        Process process = new ProcessBuilder(command)
                .directory(workDir.toFile())
                .redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();
        process.getOutputStream().close();
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("Child JVM did not finish: " + String.join(" ", args));
        }
        return new Result(process.exitValue(), Files.readString(stdout, StandardCharsets.UTF_8),
                Files.readString(stderr, StandardCharsets.UTF_8));
    }
}
