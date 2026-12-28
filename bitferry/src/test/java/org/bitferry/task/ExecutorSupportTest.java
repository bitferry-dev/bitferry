package org.bitferry.task;

import org.bitferry.Manager;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class ExecutorSupportTest {

  @Test
  void displayCommandLineQuotesTheWhitespaceTokens() {
    // The filter patterns and the spaced paths stay unambiguous and pasteable
    assertEquals("rclone --filter \"+ *.png\"", ExecutorSupport.displayCommandLine(List.of("rclone", "--filter", "+ *.png")));
    assertEquals("sync \"/mnt/my disk\"", ExecutorSupport.displayCommandLine(List.of("sync", "/mnt/my disk")));
    // The empty tokens stay visible instead of collapsing into the separator
    assertEquals("\"\" x", ExecutorSupport.displayCommandLine(List.of("", "x")));
    // The embedded double quotes are escaped
    assertEquals("\"a\\\"b\"", ExecutorSupport.displayCommandLine(List.of("a\"b")));
    // The plain tokens stay bare
    assertEquals("rclone copy /src /dst", ExecutorSupport.displayCommandLine(List.of("rclone", "copy", "/src", "/dst")));
  }

  // The stub executor exiting with the specified code (the outcome-mapping probe)
  private static CommandExecutor exitingWith(int code) {
    return new CommandExecutor() {
      @Override
      public int execute(List<String> command, Path workingDirectory, Map<String, String> environment, Consumer<String> output) {
        return code;
      }

      @Override
      public Result capture(List<String> command, Path workingDirectory, Map<String, String> environment) {
        return new Result(code, "", "");
      }
    };
  }

  @Test
  void toleratedExitCodesReportPartialSuccess() {
    Manager manager = new Manager();
    List<String> cmd = List.of("restic", "backup");
    // Exit 3 without the tolerance stays a failure
    assertEquals(Task.Outcome.FAILURE, ExecutorSupport.execute(exitingWith(3), manager, cmd, null, Map.of(), "t", line -> {}));
    // Exit 3 tolerated: a partial success with the advisory line (the restic backup writes
    // the snapshot despite the unreadable source files - the outright failure would
    // skew the maintenance cadence)
    List<String> out = new ArrayList<>();
    assertEquals(Task.Outcome.PARTIAL, ExecutorSupport.execute(exitingWith(3), manager, cmd, null, Map.of(), "t", out::add, 3));
    assertTrue(out.stream().anyMatch(line -> line.contains("partial success")), () -> "missing advisory: " + out);
    // A tolerated code differing from the actual one stays a failure
    List<String> out2 = new ArrayList<>();
    assertEquals(Task.Outcome.FAILURE, ExecutorSupport.execute(exitingWith(3), manager, cmd, null, Map.of(), "t", out2::add, 2));
    // The zero exit stays a plain success (with or without the tolerances)
    assertEquals(Task.Outcome.SUCCESS, ExecutorSupport.execute(exitingWith(0), manager, cmd, null, Map.of(), "t", line -> {}, 3));
  }

  // The stub executor emitting the specified lines and exiting with the specified code
  private static CommandExecutor reporting(List<String> lines, int code) {
    return new CommandExecutor() {
      @Override
      public int execute(List<String> command, Path workingDirectory, Map<String, String> environment, Consumer<String> output) {
        if (output != null) lines.forEach(output);
        return code;
      }

      @Override
      public Result capture(List<String> command, Path workingDirectory, Map<String, String> environment) {
        return new Result(code, String.join("\n", lines), "");
      }
    };
  }

  @Test
  void lockConflictFailuresHintAtTheRepairAction() {
    Manager manager = new Manager();
    List<String> cmd = List.of("restic", "backup");
    // The restic lock-conflict report (the stderr travels the captured channel merged)
    List<String> out = new ArrayList<>();
    assertEquals(Task.Outcome.FAILURE, ExecutorSupport.execute(
      reporting(List.of("Fatal: unable to create lock in backend at ...: repository is already locked by PID 1234 on HOST by user"), 1),
      manager, cmd, null, Map.of(), "t", out::add));
    assertTrue(out.stream().anyMatch(line -> line.contains("repair action")), () -> "missing lock hint: " + out);
    // The exclusive-lock refusal wording of the other restic surfaces classifies too
    List<String> out2 = new ArrayList<>();
    assertEquals(Task.Outcome.FAILURE, ExecutorSupport.execute(
      reporting(List.of("Fatal: repository is already locked exclusively by PID 99 on host other"), 1),
      manager, cmd, null, Map.of(), "t", out2::add));
    assertTrue(out2.stream().anyMatch(line -> line.contains("repair action")));
    // The ordinary failures carry no hint (the classification must not over-fire)
    List<String> out3 = new ArrayList<>();
    assertEquals(Task.Outcome.FAILURE, ExecutorSupport.execute(
      reporting(List.of("Fatal: repository does not exist"), 1),
      manager, cmd, null, Map.of(), "t", out3::add));
    assertTrue(out3.stream().noneMatch(line -> line.contains("repair action")));
  }

  @Test
  void enhancedRepairHintsClassifyCredentialsBisyncAndIndexErrors() {
    Manager manager = new Manager();

    List<String> pwOut = new ArrayList<>();
    ExecutorSupport.execute(reporting(List.of("Fatal: wrong password or no key found"), 12),
      manager, List.of("restic", "backup"), null, Map.of(), "t", pwOut::add);
    assertTrue(pwOut.stream().anyMatch(l -> l.contains("restore-credentials")), () -> "missing password hint: " + pwOut);

    List<String> bisyncOut = new ArrayList<>();
    ExecutorSupport.execute(reporting(List.of("ERROR: Bisync aborted. Cannot find prior Path1 or Path2 listings"), 1),
      manager, List.of("rclone", "bisync"), null, Map.of(), "t", bisyncOut::add);
    assertTrue(bisyncOut.stream().anyMatch(l -> l.contains("bisync-cleanup")), () -> "missing bisync hint: " + bisyncOut);

    List<String> idxOut = new ArrayList<>();
    ExecutorSupport.execute(reporting(List.of("error: pack abcdef does not exist"), 1),
      manager, List.of("restic", "backup"), null, Map.of(), "t", idxOut::add);
    assertTrue(idxOut.stream().anyMatch(l -> l.contains("repair-index")), () -> "missing index hint: " + idxOut);
  }
}
