package org.bitferry.task;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/// The CLI pass-through plumbing of the system command executor: the Windows-path
/// stderr pump forwards the child's stderr decoded as UTF-8 through System.err
/// (the unicode filenames survive the legacy code page consoles), while the exit
/// code and the stdout pass-through behave exactly like the plain child process.
public class SystemCommandExecutorPassThroughTest {

  private static final List<String> CREDENTIAL_VARS = List.of(
    "RCLONE_CRYPT_PASSWORD",
    "RCLONE_CRYPT_PASSWORD2",
    "RESTIC_PASSWORD",
    "RESTIC_PASSWORD_COMMAND",
    "RESTIC_PASSWORD_FILE"
  );

  public static void main(String[] args) throws Exception {
    if (args.length > 0 && "exit3".equals(args[0])) {
      System.exit(3);
    }
    if (args.length > 0 && "surrogate-boundary".equals(args[0])) {
      String payload = "a".repeat(511) + "\uD83D\uDCE6" + "наименование";
      System.err.write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      System.err.flush();
      return;
    }
    if (args.length > 0 && "dump-env".equals(args[0])) {
      for (String name : CREDENTIAL_VARS) {
        System.out.println(name + "=" + System.getenv(name));
      }
      return;
    }
    if (args.length > 0 && "capture-demo".equals(args[0])) {
      System.out.print("stdout-наименование\n");
      System.out.print("CLICOLOR_FORCE=" + System.getenv("CLICOLOR_FORCE"));
      System.out.flush();
      System.err.print("\u001B[33mstderr-warning\u001B[0m\n");
      System.err.flush();
      return;
    }
    if (args.length > 0 && "large-both".equals(args[0])) {
      String outChunk = "O".repeat(1024) + "\n";
      String errChunk = "E".repeat(1024) + "\n";
      for (int i = 0; i < 256; i++) {
        System.out.print(outChunk);
        System.err.print(errChunk);
      }
      System.out.flush();
      System.err.flush();
      return;
    }
    if (args.length > 0 && "sleep".equals(args[0])) {
      Thread.sleep(60_000);
      return;
    }
    if (args.length > 0 && "relay-env".equals(args[0])) {
      Map<String, String> env = new LinkedHashMap<>();
      for (int i = 1; i + 1 < args.length; i += 2) {
        env.put(args[i], args[i + 1]);
      }
      List<String> lines = new ArrayList<>();
      int code = SystemCommandExecutor.INSTANCE.execute(javaCommand("dump-env"), null, env, lines::add);
      if (code != 0) System.exit(code);
      lines.forEach(System.out::println);
      return;
    }
    System.err.write("наименование файла".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    System.err.flush();
  }

  private static List<String> javaCommand(String... args) {
    String java = Path.of(System.getProperty("java.home"), "bin", ExecutorSupport.isWindows() ? "java.exe" : "java").toString();
    List<String> cmd = new ArrayList<>();
    cmd.add(java);
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(SystemCommandExecutorPassThroughTest.class.getName());
    cmd.addAll(Arrays.asList(args));
    return cmd;
  }

  @Test
  void stderrPumpForwardsUtf8DecodedThroughSystemErr() throws Exception {
    PrintStream originalErr = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setErr(new PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
    try {
      // The child writes a unicode filename to its stderr and exits successfully
      List<String> command = javaCommand();
      int code = SystemCommandExecutor.INSTANCE.execute(command, null, null, null, true);
      assertEquals(0, code);
      String errText = captured.toString(java.nio.charset.StandardCharsets.UTF_8);
      assertTrue(errText.contains("наименование файла"), "Expected text not in captured: [" + errText + "]");
    } finally {
      System.setErr(originalErr);
    }
  }

  @Test
  void stderrPumpPreservesSurrogatePairAcross512CharChunkBoundary() throws Exception {
    PrintStream originalErr = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    System.setErr(new PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
    try {
      List<String> command = javaCommand("surrogate-boundary");
      int code = SystemCommandExecutor.INSTANCE.execute(command, null, null, null, true);
      assertEquals(0, code);
      String errText = captured.toString(java.nio.charset.StandardCharsets.UTF_8);
      assertEquals("a".repeat(511) + "\uD83D\uDCE6" + "наименование", errText);
    } finally {
      System.setErr(originalErr);
    }
  }

  @Test
  void exitCodePropagatesInBothStderrModes() throws Exception {
    List<String> failing = javaCommand("exit3");
    assertEquals(3, SystemCommandExecutor.INSTANCE.execute(failing, null, null, null, true));
    assertEquals(3, SystemCommandExecutor.INSTANCE.execute(failing, null, null, null, false));
  }

  @Test
  void inheritedCredentialVariablesAreSanitizedInChildEnvironment() throws Exception {
    // Omitting RCLONE_CRYPT_PASSWORD2 (e.g. a crypt task with no secondary password) must not
    // leak an ambient value from the parent environment.
    Map<String, String> primaryOnly = runWithAmbientCredentials("RCLONE_CRYPT_PASSWORD", "task-pass");
    assertEquals("task-pass", primaryOnly.get("RCLONE_CRYPT_PASSWORD"));
    assertEquals("null", primaryOnly.get("RCLONE_CRYPT_PASSWORD2"));
    assertEquals("null", primaryOnly.get("RESTIC_PASSWORD"));
    assertEquals("null", primaryOnly.get("RESTIC_PASSWORD_COMMAND"));
    assertEquals("null", primaryOnly.get("RESTIC_PASSWORD_FILE"));

    // No task credentials at all: every inherited credential variable is removed.
    Map<String, String> none = runWithAmbientCredentials();
    for (String name : CREDENTIAL_VARS) {
      assertEquals("null", none.get(name), name + " must be removed");
    }

    // Explicit task credentials override ambient ones while restic external sources remain stripped.
    Map<String, String> explicit = runWithAmbientCredentials(
      "RCLONE_CRYPT_PASSWORD", "task-pass",
      "RCLONE_CRYPT_PASSWORD2", "task-salt",
      "RESTIC_PASSWORD", "task-restic");
    assertEquals("task-pass", explicit.get("RCLONE_CRYPT_PASSWORD"));
    assertEquals("task-salt", explicit.get("RCLONE_CRYPT_PASSWORD2"));
    assertEquals("task-restic", explicit.get("RESTIC_PASSWORD"));
    assertEquals("null", explicit.get("RESTIC_PASSWORD_COMMAND"));
    assertEquals("null", explicit.get("RESTIC_PASSWORD_FILE"));
  }

  @Test
  void captureSeparatesStdoutAndStderrWithoutForcingColor() throws Exception {
    CommandExecutor.Result result = SystemCommandExecutor.INSTANCE.capture(javaCommand("capture-demo"), null, Map.of());
    assertEquals(0, result.exitCode());
    assertTrue(result.stdout().contains("stdout-наименование"));
    assertTrue(result.stdout().contains("CLICOLOR_FORCE=null"), "capture() must not force CLICOLOR_FORCE");
    assertFalse(result.stdout().contains("stderr-warning"));
    assertTrue(result.stderr().contains("stderr-warning"));
    assertFalse(result.stderr().contains("stdout-наименование"));
  }

  @Test
  void captureDrainsLargeSimultaneousStdoutAndStderrWithoutDeadlock() throws Exception {
    CommandExecutor.Result result = SystemCommandExecutor.INSTANCE.capture(javaCommand("large-both"), null, Map.of());
    assertEquals(0, result.exitCode());
    assertEquals(256 * 1025, result.stdout().length());
    assertEquals(256 * 1025, result.stderr().length());
  }

  @Test
  void captureInterruptsAndTerminatesChildProcess() throws Exception {
    Thread worker = new Thread(() -> assertThrows(InterruptedException.class,
      () -> SystemCommandExecutor.INSTANCE.capture(javaCommand("sleep"), null, Map.of())));
    worker.start();
    Thread.sleep(300);
    worker.interrupt();
    worker.join(5_000);
    assertFalse(worker.isAlive(), "Interrupted capture must terminate promptly");
  }

  private static Map<String, String> runWithAmbientCredentials(String... taskEnvPairs) throws Exception {
    List<String> relayArgs = new ArrayList<>();
    relayArgs.add("relay-env");
    relayArgs.addAll(Arrays.asList(taskEnvPairs));
    ProcessBuilder pb = new ProcessBuilder(javaCommand(relayArgs.toArray(String[]::new)));
    pb.redirectErrorStream(true);
    for (String name : CREDENTIAL_VARS) {
      pb.environment().put(name, "ambient-" + name);
    }
    Process process = pb.start();
    String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), "relay-env failed: " + output);
    Map<String, String> observed = new LinkedHashMap<>();
    for (String line : output.lines().toList()) {
      int eq = line.indexOf('=');
      if (eq > 0) observed.put(line.substring(0, eq), line.substring(eq + 1));
    }
    return observed;
  }
}

