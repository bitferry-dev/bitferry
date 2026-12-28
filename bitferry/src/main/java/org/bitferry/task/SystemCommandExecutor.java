package org.bitferry.task;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.concurrent.TimeUnit;

/// ProcessBuilder-based command executor. The CLI pass-through mode inherits stdout
/// (the interactive progress display and the backend colors need the raw handle);
/// stderr is split by the platform: on the unix terminals it is inherited too (UTF-8
/// and the live progress are native there), while on Windows it is decoded as UTF-8
/// and re-printed through System.err - the raw child bytes would be rendered by the
/// console through its legacy code page, garbling the unicode filenames in the log
/// output - the jansi-wrapped System.err writes them through the wide-char console
/// API instead, code-page independently. The captured mode merges both streams and
/// forwards the UTF-8 lines to the output consumer in real time.
public final class SystemCommandExecutor implements CommandExecutor {

  public static final SystemCommandExecutor INSTANCE = new SystemCommandExecutor();

  private SystemCommandExecutor() {}

  @Override
  public int execute(List<String> command, Path workingDirectory, Map<String, String> environment, Consumer<String> output)
    throws IOException, InterruptedException {
    return execute(command, workingDirectory, environment, output, ExecutorSupport.isWindows());
  }

  private static ProcessBuilder configureBuilder(List<String> command, Path workingDirectory, Map<String, String> environment) {
    ProcessBuilder builder = new ProcessBuilder(command);
    if (workingDirectory != null) {
      builder.directory(workingDirectory.toFile());
    }
    // Remove parent-inherited credential variables before applying task-specific values:
    // stray shell exports must neither override task credentials (restic prioritizes
    // command > file > plain env) nor leak through when a task omits an optional secret
    // (such as RCLONE_CRYPT_PASSWORD2 when no secondary password is configured).
    // The backends' credentials always travel through the task environment here, so the
    // removal is safe for every spawned child.
    Map<String, String> childEnv = builder.environment();
    childEnv.remove("RESTIC_PASSWORD");
    childEnv.remove("RCLONE_CRYPT_PASSWORD");
    childEnv.remove("RCLONE_CRYPT_PASSWORD2");
    if (environment != null && !environment.isEmpty()) {
      childEnv.putAll(environment);
    }
    childEnv.remove("RESTIC_PASSWORD_COMMAND");
    childEnv.remove("RESTIC_PASSWORD_FILE");
    return builder;
  }

  @Override
  public Result capture(List<String> command, Path workingDirectory, Map<String, String> environment)
    throws IOException, InterruptedException {
    ProcessBuilder builder = configureBuilder(command, workingDirectory, environment);
    builder.redirectErrorStream(false);
    Process process = builder.start();
    BackendProcesses.register(process);
    try {
      try {
        process.getOutputStream().close();
      } catch (IOException ignored) {}
      String[] stdoutHolder = {""};
      String[] stderrHolder = {""};
      IOException[] stdoutErr = new IOException[1];
      IOException[] stderrErr = new IOException[1];
      Thread stdoutReader = Thread.ofVirtual().start(() -> {
        try (InputStream in = process.getInputStream()) {
          stdoutHolder[0] = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
          stdoutErr[0] = e;
        }
      });
      Thread stderrReader = Thread.ofVirtual().start(() -> {
        try (InputStream err = process.getErrorStream()) {
          stderrHolder[0] = new String(err.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
          stderrErr[0] = e;
        }
      });
      try {
        int exitCode = process.waitFor();
        stdoutReader.join();
        stderrReader.join();
        if (stdoutErr[0] != null) throw stdoutErr[0];
        if (stderrErr[0] != null) throw stderrErr[0];
        return new Result(exitCode, stdoutHolder[0], stderrHolder[0]);
      } catch (InterruptedException e) {
        process.destroyForcibly();
        stdoutReader.interrupt();
        stderrReader.interrupt();
        Thread.currentThread().interrupt();
        throw e;
      }
    } finally {
      BackendProcesses.unregister(process);
    }
  }

  /// The pumpStderr flag forces the Windows-style stderr handling (the UTF-8 decode
  /// and the System.err re-print) regardless of the platform, keeping the branch
  /// testable on the unix hosts.
  int execute(List<String> command, Path workingDirectory, Map<String, String> environment, Consumer<String> output, boolean pumpStderr)
    throws IOException, InterruptedException {
    ProcessBuilder builder = configureBuilder(command, workingDirectory, environment);

    if (output == null) {
      if (pumpStderr) {
        // Windows CLI mode: stdin/stdout inherit the real terminal (the interactive
        // progress display and the backend colors need the raw handle), while stderr
        // is decoded as UTF-8 and re-printed through System.err: the raw child bytes
        // would be rendered by the console through its legacy code page, garbling the
        // unicode filenames in the log output - the jansi-wrapped System.err writes
        // them through the wide-char console API instead, code-page independently.
        builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
        builder.redirectOutput(ProcessBuilder.Redirect.INHERIT);
        builder.redirectError(ProcessBuilder.Redirect.PIPE);
        Process process = builder.start();
        BackendProcesses.register(process);
        Thread pump = new Thread(() -> {
          // The explicit stream release: the pipe descriptor must not wait for the
          // finalization of the unreachable reader
          try (InputStreamReader reader = new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8)) {
            char[] chunk = new char[512];
            int offset = 0;
            int read;
            while ((read = reader.read(chunk, offset, chunk.length - offset)) != -1) {
              int total = offset + read;
              int emit = total;
              if (emit > 0 && Character.isHighSurrogate(chunk[emit - 1])) {
                emit--;
              }
              if (emit > 0) {
                System.err.print(new String(chunk, 0, emit));
                System.err.flush();
              }
              if (emit < total) {
                chunk[0] = chunk[total - 1];
                offset = 1;
              } else {
                offset = 0;
              }
            }
            if (offset > 0) {
              System.err.print(new String(chunk, 0, offset));
              System.err.flush();
            }
          } catch (IOException ignored) {
            // The stream ends when the process is torn down; nothing to salvage
          }
        });
        pump.setDaemon(true);
        pump.start();
        try {
          process.waitFor();
          pump.join(2000);
          return process.exitValue();
        } catch (InterruptedException e) {
          process.destroyForcibly();
          pump.interrupt();
          Thread.currentThread().interrupt();
          throw e;
        } finally {
          BackendProcesses.unregister(process);
        }
      }
      // Unix CLI mode: full inheritance - the terminal decodes UTF-8 natively and
      // preserves the backends' live progress displays
      builder.inheritIO();
      Process process = builder.start();
      BackendProcesses.register(process);
      try {
        return process.waitFor();
      } catch (InterruptedException e) {
        process.destroyForcibly();
        Thread.currentThread().interrupt();
        throw e;
      } finally {
        BackendProcesses.unregister(process);
      }
    } else {
      // GUI / captured mode: merge stdout and stderr, stream line-by-line in real time.
      // The consumer renders the escapes (the GUI log parser), so the colors are
      // forced on with an emulated capable terminal; the passthrough runs inherit
      // the real environment instead — the backends' own tty detection colors the
      // real terminal and keeps the redirected files plain (the coloring and the
      // unicode axes of the rendering matrix are the consumer-type decisions)
      builder.environment().put("CLICOLOR_FORCE", "1");
      builder.environment().put("TERM", "xterm-256color");
      builder.environment().put("COLORTERM", "truecolor");
      builder.redirectErrorStream(true);
      Process process = builder.start();
      BackendProcesses.register(process);
      try {
        try {
          process.getOutputStream().close();
        } catch (IOException ignored) {}
        try {
          try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
              output.accept(line);
            }
          }
          return process.waitFor();
        } catch (InterruptedException e) {
          process.destroyForcibly();
          Thread.currentThread().interrupt();
          throw e;
        } catch (IOException | RuntimeException e) {
          // A failing output consumer or a broken output pipe must not orphan the
          // child (it keeps writing into the unread pipe and may hang forever): tear
          // it down before propagating, escalating when the graceful signal is ignored
          process.destroy();
          if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
          }
          throw e;
        }
      } finally {
        BackendProcesses.unregister(process);
      }
    }
  }
}
