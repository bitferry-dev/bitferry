package org.bitferry.task;

import org.bitferry.*;

import java.io.*;
import java.lang.System.Logger.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.Collectors;

/// Shared plumbing for the backend executors: the command line echo, the command
/// execution through the executor seam with the outcome mapping, and the backend
/// executable resolution.
public final class ExecutorSupport {

  private static final System.Logger LOG = System.getLogger(ExecutorSupport.class.getName());

  private ExecutorSupport() {}

  /// Echo the command line being executed in the verbose (and debug) mode,
  /// highlighted with color: the captured runs (the GUI run log) render the escapes,
  /// the pass-through terminal translates them (jansi). The echo bypasses the logger.
  static void echoCommandLine(Manager manager, List<String> command, Consumer<String> output) {
    if (!manager.verbose()) return;
    String commandLine = AnsiFormat.CYAN + displayCommandLine(command) + AnsiFormat.RESET;
    if (output != null) output.accept(commandLine);
    else System.err.println(commandLine);
  }

  /// Emit the informational line into the captured output (the run log) in the
  /// verbose (and debug) mode only: the normal run log carries the runner's marks
  /// and the diagnostics, the step narration and the command echoes stay verbose.
  /// The pass-through terminal (the null consumer) never sees them - the backend's
  /// own output carries the progress there.
  static void info(Manager manager, Consumer<String> output, Supplier<String> message) {
    if (output != null && manager.verbose()) output.accept(message.get());
  }

  /// Format the command line for display, replacing bundled backend paths with generic
  /// names. The tokens carrying whitespace (or quotes, or empty) are quoted so the
  /// echoed line stays unambiguous and pasteable into a shell - the filter patterns
  /// ('+ *.png' style) and the spaced paths are everyday occurrences.
  public static String displayCommandLine(List<String> command) {
    return displayCommand(command).stream().map(ExecutorSupport::displayToken).collect(Collectors.joining(" "));
  }

  /// Quote a single display token when it cannot survive a bare join with spaces.
  /// Only the embedded double quotes are escaped: inside the double quotes of the
  /// POSIX shells the backslashes stay literal, keeping the Windows paths readable.
  private static String displayToken(String token) {
    boolean bare = !token.isEmpty() && token.chars().noneMatch(Character::isWhitespace) && !token.contains("\"");
    return bare ? token : "\"" + token.replace("\"", "\\\"") + "\"";
  }

  /// Return a command line tokens copy with bundled backend paths replaced with generic names.
  static List<String> displayCommand(List<String> command) {
    return displayCommand(command, System::getenv, defaultJavaHome(), currentExecutable());
  }

  static List<String> displayCommand(List<String> command, Function<String, String> environment, Path javaHome) {
    return displayCommand(command, environment, javaHome, null);
  }

  static List<String> displayCommand(List<String> command, Function<String, String> environment, Path javaHome, Path currentExecutable) {
    if (command == null || command.isEmpty()) return List.of();
    String exec = command.get(0);
    String display = displayExecutable(exec, environment, javaHome, currentExecutable);
    if (Objects.equals(exec, display)) return command;
    List<String> result = new ArrayList<>(command);
    result.set(0, display);
    return result;
  }

  /// Replace a bundled backend executable path with its generic tool name (e.g. "rclone", "restic").
  static String displayExecutable(String executable) {
    return displayExecutable(executable, System::getenv, defaultJavaHome(), currentExecutable());
  }

  static String displayExecutable(String executable, Function<String, String> environment, Path javaHome) {
    return displayExecutable(executable, environment, javaHome, null);
  }

  static String displayExecutable(String executable, Function<String, String> environment, Path javaHome, Path currentExecutable) {
    if (executable == null || executable.isBlank()) return executable;
    for (String backend : List.of("rclone", "restic")) {
      if (isBundled(executable, backend, environment, javaHome, currentExecutable)) {
        return backend;
      }
    }
    return executable;
  }

  /// Return true if the given executable path is the distribution-bundled backend executable.
  static boolean isBundled(String executable, String backend) {
    return isBundled(executable, backend, System::getenv, defaultJavaHome(), currentExecutable());
  }

  static boolean isBundled(String executable, String backend, Function<String, String> environment, Path javaHome) {
    return isBundled(executable, backend, environment, javaHome, null);
  }

  static boolean isBundled(String executable, String backend, Function<String, String> environment, Path javaHome, Path currentExecutable) {
    if (executable == null || backend == null) return false;
    String property = System.getProperty("bitferry." + backend);
    if (property != null && !property.isBlank() && samePath(executable, property)) return true;
    String override = environment.apply(backend.toUpperCase(Locale.ROOT));
    if (override != null && !override.isBlank()) return false;
    for (Path dir : bundledDirectories(javaHome, currentExecutable)) {
      Path candidate = dir.resolve(executableName(backend));
      if (samePath(executable, candidate.toString())) return true;
    }
    return false;
  }

  private static boolean samePath(String p1, String p2) {
    if (Objects.equals(p1, p2)) return true;
    try {
      return Path.of(p1).toAbsolutePath().normalize().equals(Path.of(p2).toAbsolutePath().normalize());
    } catch (Exception e) {
      return false;
    }
  }

  /// The size of the captured output tail kept for the failure diagnostics (the
  /// lock-conflict classification below scans it; the restic lock reports are short)
  private static final int DIAGNOSTIC_TAIL_LINES = 32;

  /// Execute the command through the executor seam echoing the command line and
  /// reporting the failures to the logger and the output consumer. Return Outcome.SUCCESS
  /// on the zero exit code.
  static Task.Outcome execute(CommandExecutor executor, Manager manager, List<String> command, Path workingDirectory,
                              Map<String, String> environment, String taskTag, Consumer<String> output) {
    return execute(executor, manager, command, workingDirectory, environment, taskTag, output, new int[0]);
  }

  /// The variant tolerating the additional (non-zero) exit codes: they report success
  /// with a warning line instead of a failure (e.g. the restic backup exits 3 when the
  /// snapshot was written but some source files could not be read - a partial success,
  /// not an outright failure: the outright failure would skew the maintenance cadence).
  static Task.Outcome execute(CommandExecutor executor, Manager manager, List<String> command, Path workingDirectory,
                         Map<String, String> environment, String taskTag, Consumer<String> output, int... toleratedExitCodes) {
    echoCommandLine(manager, command, output);
    // The output tail rides along when a consumer is present: the failure handling
    // below classifies the backend report (the lock conflicts hint at the repair
    // action instead of surfacing a bare 'already locked' failure). The pass-through
    // mode (the null consumer) has no channel for the hint - the backend's own
    // terminal output carries its diagnostics there.
    Deque<String> tail = output == null ? null : new ArrayDeque<>();
    Consumer<String> tee = output == null ? null : line -> {
      output.accept(line);
      if (tail.size() >= DIAGNOSTIC_TAIL_LINES) tail.pollFirst();
      tail.addLast(line);
    };
    try {
      int exitCode = executor.execute(command, workingDirectory, environment, tee);
      if (exitCode != 0) {
        boolean tolerated = false;
        for (int code : toleratedExitCodes) {
          if (code == exitCode) tolerated = true;
        }
        if (tolerated) {
          String message = "Command completed with exit code " + exitCode + " for task " + taskTag + " (partial success)";
          LOG.log(Level.WARNING, () -> message);
          if (output != null) output.accept(message);
          return Task.Outcome.PARTIAL;
        }
        String message = "Command failed with exit code " + exitCode + " for task " + taskTag;
        LOG.log(Level.ERROR, () -> message);
        if (output != null) {
          output.accept(message);
          String hint = repairHint(tail);
          if (hint != null) {
            LOG.log(Level.WARNING, () -> message + ": " + hint);
            output.accept(hint);
          }
        }
        return Task.Outcome.FAILURE;
      }
      return Task.Outcome.SUCCESS;
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      String message = "Task " + taskTag + " processing failure: " + e.getMessage();
      LOG.log(Level.ERROR, () -> message);
      if (output != null) output.accept(message);
      return Task.Outcome.FAILURE;
    }
  }

  /// Classify common backend failure lines into actionable repair guidance.
  private static String repairHint(Deque<String> tail) {
    if (tail == null) return null;
    for (String line : tail) {
      String l = AnsiFormat.strip(line).toLowerCase(Locale.ROOT);
      if (l.contains("already locked") || l.contains("unable to create lock")) {
        return "the repository is locked by another client, or the lock is stale "
          + "(e.g. left behind by a terminated run) - remove it via the repair action "
          + "('Repair' in the GUI menu, or 'bitferry repair' in the CLI)";
      }
      if (l.contains("wrong password") || l.contains("no key found") || l.contains("no stored password")) {
        return "the repository or encryption password is missing or rejected - restore it via "
          + "'Repair' -> 'restore password' in the GUI or 'bitferry repair --operation restore-credentials' in the CLI";
      }
      if (l.contains("cannot find prior path1 or path2") || l.contains("bisync aborted")
          || (l.contains("bisync") && l.contains("--resync")) || l.contains("too many deletes")) {
        return "bisync could not resume from its prior baseline - try 'Repair' -> 'clear bisync lock/crash files' "
          + "(bisync-cleanup) first, or rebuild the baseline with 'bisync --resync'";
      }
      if (l.contains("pack ") && l.contains("does not exist") || l.contains("index") && l.contains("corrupt")) {
        return "repository index metadata may be damaged - run 'Repair' -> 'rebuild index' "
          + "('bitferry repair --operation repair-index') first";
      }
    }
    return null;
  }

  /// Resolve the backend executable: the {@code bitferry.<backend>} system property
  /// (pointed at the bundled executable by the packaged launchers) first, then the
  /// explicit RCLONE/RESTIC environment override, then the executable bundled with
  /// the distribution (placed alongside the launcher/binary by the packaging), then the
  /// bare name for the PATH lookup.
  static String resolveExecutable(String backend, Function<String, String> environment, Path javaHome) {
    return resolveExecutable(backend, environment, javaHome, null);
  }

  static String resolveExecutable(String backend, Function<String, String> environment, Path javaHome, Path currentExecutable) {
    String property = System.getProperty("bitferry." + backend);
    if (property != null && !property.isBlank()) return property;
    String override = environment.apply(backend.toUpperCase(Locale.ROOT));
    if (override != null && !override.isBlank()) return override;
    for (Path directory : bundledDirectories(javaHome, currentExecutable)) {
      Path executable = directory.resolve(executableName(backend));
      if (Files.isRegularFile(executable)) return executable.toString();
    }
    return backend;
  }

  /// The directory candidates of the distribution-bundled executables relative
  /// to the running runtime image and/or native executable: the launcher directory
  /// of the jlink/Linux jpackage image, the image bin dir on Windows, and the
  /// Contents/bin dir on macOS.
  static List<Path> bundledDirectories(Path javaHome) {
    return bundledDirectories(javaHome, null);
  }

  static List<Path> bundledDirectories(Path javaHome, Path currentExecutable) {
    List<Path> directories = new ArrayList<>();
    if (currentExecutable != null) {
      Path exeDir = currentExecutable.getParent();
      if (exeDir != null) {
        directories.add(exeDir);                    // Linux jlink/jpackage/AppImage bin/
        directories.add(exeDir.resolve("bin"));     // Windows jpackage image root -> bin/
        Path exeParent = exeDir.getParent();
        if (exeParent != null) {
          directories.add(exeParent.resolve("bin")); // macOS Contents/MacOS -> Contents/bin/
        }
      }
    }
    if (javaHome != null) {
      directories.add(javaHome.resolve("bin")); // The jlink image launcher directory
      Path parent = javaHome.getParent();
      if (parent != null) {
        directories.add(parent); // The jpackage image root (Windows)
        directories.add(parent.getParent()); // The AppImage root (Linux)
      }
    }
    return directories.stream().filter(Objects::nonNull).distinct().toList();
  }

  private static Path defaultJavaHome() {
    String home = System.getProperty("java.home");
    if (home == null || home.isBlank()) return null;
    try {
      return Path.of(home).toAbsolutePath().normalize();
    } catch (InvalidPathException e) {
      return null;
    }
  }

  private static Path currentExecutable() {
    return ProcessHandle.current().info().command()
      .map(cmd -> {
        try {
          Path p = Path.of(cmd);
          try {
            return p.toRealPath();
          } catch (IOException | SecurityException e) {
            return p.toAbsolutePath().normalize();
          }
        } catch (InvalidPathException e) {
          return null;
        }
      })
      .orElse(null);
  }

  static String executableName(String backend) {
    return isWindows() ? backend + ".exe" : backend;
  }

  /// Resolve the backend executable probing the launcher system properties, the
  /// process environment, the native binary's directory and the running JVM image.
  static String resolveExecutable(String backend) {
    return resolveExecutable(backend, System::getenv, defaultJavaHome(), currentExecutable());
  }

  static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase().contains("win");
  }
}
