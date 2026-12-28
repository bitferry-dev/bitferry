package org.bitferry.task;

import org.bitferry.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/// Rclone backend executor: builds the command line for the rclone-backed tasks (the
/// operation subcommand, the filters, the common options, the process options and the
/// crypt tail placing the ':crypt:' remote), delegates encryption conformance probing
/// to [RcloneCryptProbe], and spawns rclone with the crypt password environment.
final class RcloneExecutor {

  private final CommandExecutor commandExecutor;
  private final RcloneCryptProbe cryptProbe;

  RcloneExecutor(CommandExecutor commandExecutor) {
    this.commandExecutor = commandExecutor;
    this.cryptProbe = new RcloneCryptProbe(commandExecutor);
  }

  void conform(Rclone rclone) {
    cryptProbe.conform(rclone);
  }

  void conform(Rclone rclone, String encryptedSide) {
    cryptProbe.conform(rclone, encryptedSide);
  }

  /// Assemble the rclone command line. The passthrough flag reflects the execution
  /// mode (true: stdout inherited - the real terminal; false: captured for a consumer):
  /// the interactive progress display travels only with the passthrough runs, while
  /// the verbosity applies to both modes. The prepare flag gates the endpoint
  /// preparation side effects (the equalize bisync workdir creation, the stale
  /// session listing renames): the actual runs carry them directly, while dry-run
  /// simulations prepare an isolated workdir copy. Command previews stay read-only
  /// - 'info task' must not touch the disk.
  List<String> command(Rclone rclone, boolean passthrough, boolean prepare) {
    List<String> endpoints = rclone.encryption().processOpts(rclone);
    if (prepare) {
      rclone.prepare(endpoints);
    }
    return buildCommand(rclone, passthrough, rclone.operationArgs(), endpoints, rclone.manager().simulate);
  }

  private List<String> buildCommand(Rclone rclone, boolean passthrough, List<String> operationArgs,
                                    List<String> endpoints, boolean dryRun) {
    Manager manager = rclone.manager();
    List<String> cmd = new ArrayList<>();
    cmd.add(ExecutorSupport.resolveExecutable("rclone"));

    // The backend operation arguments: the rclone subcommand and its modifiers
    cmd.addAll(operationArgs);

    appendFilters(cmd, rclone);

    // Common options
    cmd.add("--config");
    cmd.add(ExecutorSupport.isWindows() ? "NUL" : "/dev/null");
    // The coloring follows the consumer type: the captured runs (the GUI log parser
    // renders the escapes) force the colors on, the passthrough runs defer to the
    // rclone's own tty detection (colors on the real terminal, plain bytes into the
    // redirected files)
    if (!passthrough) {
      cmd.add("--color");
      cmd.add("ALWAYS");
    }
    // The verbosity applies to both execution modes; the interactive progress display
    // is requested only for the passthrough runs (stdout inherited, the real terminal):
    // over the captured pipes the rclone's own progress degrades to the periodic
    // single-line stats and would only add noise to the consumer
    if (manager.verbose()) {
      cmd.add("--verbose");
      if (passthrough) {
        cmd.add("--progress");
      }
    }
    if (manager.quiet) {
      cmd.add("--quiet");
    }
    if (dryRun) {
      cmd.add("--dry-run");
    }
    cmd.addAll(rclone.processOptions());
    if (manager.force && "bisync".equals(operationArgs.getFirst()) && !cmd.contains("--force")) {
      cmd.add("--force");
    }

    // The endpoints (or the crypt tail placing the ':crypt:' remote for the encrypted tasks)
    cmd.addAll(endpoints);

    return cmd;
  }

  List<List<String>> commands(Rclone rclone) {
    // The preview renders the passthrough form: it is displayed by the CLI surfaces
    // only (info --commands, the task breakdown) mirroring what the CLI executes;
    // the GUI executes captured (no --progress under the verbose mode) and never
    // shows the command lines
    return List.of(ExecutorSupport.displayCommand(command(rclone, true, false)));
  }

  /// Process the rclone-backed task. The finally hook releases per-run preparation
  /// resources even when command construction or backend execution fails.
  Task.Outcome run(Rclone rclone, Consumer<String> output) {
    try {
      List<String> cmd = command(rclone, output == null, true);
      return ExecutorSupport.execute(commandExecutor, rclone.manager(), cmd, null, rclone.processEnvironment(), rclone.tag(), output);
    } finally {
      rclone.cleanupAfterRun();
    }
  }

  /// Repair an Equalize (bisync) task by running `rclone bisync --resync`:
  /// dry-run/simulate runs against an isolated empty temp workdir; real runs
  /// invalidate any stale lock/listing state first so `--resync` rebuilds cleanly.
  boolean resync(Equalize equalize, boolean dryRun, Consumer<String> output) {
    Manager manager = equalize.manager();
    boolean simulated = dryRun || manager.simulate;
    List<String> endpoints = equalize.encryption().processOpts(equalize);
    Path tempWorkdir = null;
    try {
      Path workdir;
      if (simulated) {
        try {
          tempWorkdir = Files.createTempDirectory("bitferry-" + equalize.tag() + "-bisync-repair-dry-run-");
        } catch (IOException e) {
          throw BitferryError.structured("Failed to create simulated bisync workdir", e)
            .taskTag("Task", equalize.tag())
            .message("Failed to create simulated bisync workdir for task " + equalize.tag() + ": " + e.getMessage())
            .build();
        }
        workdir = tempWorkdir;
      } else {
        equalize.invalidateBaseline();
        equalize.prepare(endpoints);
        workdir = equalize.workdir();
      }
      List<String> opArgs = List.of("bisync", "--resync", "--workdir", workdir.toString());
      List<String> cmd = buildCommand(equalize, output == null, opArgs, endpoints, simulated);
      return ExecutorSupport.execute(commandExecutor, manager, cmd, null, equalize.processEnvironment(), equalize.tag(), output).ok();
    } finally {
      if (tempWorkdir != null) {
        try (var walk = Files.walk(tempWorkdir)) {
          walk.sorted(Comparator.reverseOrder()).forEach(p -> {
            try {
              Files.deleteIfExists(p);
            } catch (IOException ignored) {}
          });
        } catch (IOException ignored) {}
      }
    }
  }

  List<String> serveCommand(Rclone rclone, boolean passthrough) {
    Manager manager = rclone.manager();
    List<String> cmd = new ArrayList<>();
    cmd.add(ExecutorSupport.resolveExecutable("rclone"));

    // The integrity check dispatches by the encryption mode: the plain check on the
    // crypt sides carries no hashes and degrades to the size-only comparison, while
    // the cryptcheck re-encrypts the plaintext with the stored nonce and compares the
    // ciphertext hashes (real content verification); the cryptcheck refuses the
    // non-crypt endpoints outright, so the unencrypted tasks keep the plain check
    cmd.add(rclone.encryption() instanceof Rclone.NoCrypt ? "check" : "cryptcheck");

    appendFilters(cmd, rclone);

    // Common options
    cmd.add("--config");
    cmd.add(ExecutorSupport.isWindows() ? "NUL" : "/dev/null");
    // The coloring follows the consumer type (mirroring the run commands): forced
    // for the captured runs, the rclone's own tty detection for the passthrough
    if (!passthrough) {
      cmd.add("--color");
      cmd.add("ALWAYS");
    }
    if (manager.verbose()) {
      cmd.add("--verbose");
    }
    if (manager.quiet) {
      cmd.add("--quiet");
    }

    // Process options
    cmd.addAll(rclone.serveOptions());

    // The plaintext endpoint first and the ':crypt:'-wrapped encrypted side second
    // (the cryptcheck argument contract); the plain endpoint pair otherwise
    cmd.addAll(rclone.encryption().serveOpts(rclone));

    return cmd;
  }

  /// Emit rclone `--filter` rules in first-match-wins precedence order:
  /// Bitferry metadata exclusions first, then user exclusions, then user inclusions.
  /// When inclusion patterns are present, append a trailing `- **` rule so unmatched
  /// files are excluded rather than included by rclone's default.
  private static void appendFilters(List<String> cmd, Rclone rclone) {
    cmd.add("--filter");
    cmd.add("- " + Bitferry.STORAGE + "*");
    cmd.add("--filter");
    cmd.add("- " + Bitferry.STORAGE + "*/**");
    for (String exc : rclone.exclude()) {
      cmd.add("--filter");
      cmd.add("- " + exc);
    }
    for (String inc : rclone.include()) {
      cmd.add("--filter");
      cmd.add("+ " + inc);
    }
    if (!rclone.include().isEmpty()) {
      cmd.add("--filter");
      cmd.add("- **");
    }
  }

  List<List<String>> serveCommands(Rclone rclone) {
    // The preview mirrors the passthrough execution form
    return List.of(ExecutorSupport.displayCommand(serveCommand(rclone, true)));
  }

  /// Perform service (integrity checking) on the rclone-backed task.
  Task.Outcome serve(Rclone rclone, Consumer<String> output) {
    List<String> cmd = serveCommand(rclone, output == null);
    return ExecutorSupport.execute(commandExecutor, rclone.manager(), cmd, null, rclone.processEnvironment(), rclone.tag(), output);
  }
}
