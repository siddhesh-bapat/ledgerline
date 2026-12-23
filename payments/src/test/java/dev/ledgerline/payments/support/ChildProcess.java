package dev.ledgerline.payments.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** A real operating system process, so that a crash in a test is a real crash. */
public final class ChildProcess {
    private final Process process;
    private final Path log;

    private ChildProcess(Process process, Path log) {
        this.process = process;
        this.log = log;
    }

    static ChildProcess start(Class<?> main, List<String> arguments) {
        try {
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            // An argument file, because Windows limits the length of a command line.
            Path args = Files.createTempFile("ledgerline", ".args");
            Path log = Files.createTempFile("ledgerline", ".log");
            args.toFile().deleteOnExit();
            log.toFile().deleteOnExit();
            List<String> lines = new ArrayList<>(List.of("-Xmx256m", "-XX:TieredStopAtLevel=1", "-cp",
                    quoted(classpath), main.getName()));
            arguments.forEach(a -> lines.add(quoted(a)));
            Files.write(args, lines);
            String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
            return new ChildProcess(new ProcessBuilder(java, "@" + args)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start(), log);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String quoted(String s) {
        return '"' + s.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /** Waits until the process has killed itself at a crash point. */
    public void awaitCrash() {
        try {
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).as("process should have crashed\n%s", output()).isTrue();
            assertThat(process.exitValue()).as(output()).isEqualTo(137);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    public void kill() {
        process.destroyForcibly();
        try {
            process.waitFor();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    public boolean isAlive() {
        return process.isAlive();
    }

    private String output() {
        try {
            var lines = Files.readAllLines(log);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size()));
        } catch (IOException e) {
            return e.toString();
        }
    }
}
