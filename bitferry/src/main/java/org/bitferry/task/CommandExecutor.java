package org.bitferry.task;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/// Pluggable command execution interface for spawning processes with stdout/stderr pass-through or line capturing.
public interface CommandExecutor {

  /// Structured output of a captured command execution with separated stdout and stderr.
  record Result(int exitCode, String stdout, String stderr) {}

  /// Execute an external command.
  /// When output is null, stdout and stderr are inherited from the parent process (CLI mode).
  /// When output is non-null, combined stdout/stderr is captured line-by-line and delivered to the consumer (GUI mode).
  int execute(List<String> command, Path workingDirectory, Map<String, String> environment, Consumer<String> output)
    throws IOException, InterruptedException;

  /// Execute an external command capturing stdout and stderr separately as UTF-8 text.
  /// Forced terminal coloring is disabled so structured output (such as JSON) stays free
  /// of escape sequences and diagnostic messages.
  Result capture(List<String> command, Path workingDirectory, Map<String, String> environment)
    throws IOException, InterruptedException;

  /// Default system process executor based on Java's ProcessBuilder.
  static CommandExecutor system() {
    return SystemCommandExecutor.INSTANCE;
  }
}
