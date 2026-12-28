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

  /// Restore missing (or re-verify) encryption credentials for an encrypted Rclone task.
  /// Candidate credentials are probed read-only against any existing encrypted content
  /// before touching the vault or keyring; dry-run and simulation write nothing.
  boolean restoreCredentials(Rclone rclone, Repair.Input input, boolean dryRun, Consumer<String> output) {
    Manager manager = rclone.manager();
    boolean simulated = dryRun || manager.simulate;
    if (!rclone.usesVault()) {
      if (output != null) output.accept("Task " + rclone.tag() + " is not configured with encryption");
      return false;
    }
    String encryptedSide = rclone.encryption().encryptedSide(rclone);
    boolean hasContent = cryptProbe.hasEncryptedContent(encryptedSide);
    String password = input != null ? input.password() : null;
    if (password == null || password.isEmpty()) {
      // Never ask for credentials when stored credentials are already present and verified
      if (!rclone.hasMissingCredentials()) {
        if (hasContent) {
          try {
            cryptProbe.conform(rclone, encryptedSide);
            if (output != null) output.accept("Stored encryption credentials already open '" + encryptedSide + "' (no change needed)");
            return true;
          } catch (BitferryError ignored) {
            // Fall through and ask for valid credentials
          }
        } else {
          if (output != null) output.accept("Encryption credentials are already stored (no change needed)");
          return true;
        }
      }
      String msg = "No stored encryption password found; provide the encryption password (and optional salt) to restore credentials for task " + rclone.tag();
      if (output != null) output.accept(msg);
      return false;
    }
    Boolean targetKeyring = input.keyring();
    if (Boolean.TRUE.equals(targetKeyring) && !org.bitferry.vault.KeyringVault.INSTANCE.available()) {
      String msg = "No usable OS keyring on this host - password storage in the keyring is unavailable";
      if (output != null) output.accept(msg);
      return false;
    }
    if (hasContent) {
      try {
        rclone.encryption().withCandidateCredentials(password, input.salt(), () -> {
          cryptProbe.conform(rclone, encryptedSide);
          return true;
        });
      } catch (BitferryError e) {
        if (output != null) output.accept("Encryption verification failed: " + e.getMessage());
        return false;
      }
    } else if (output != null) {
      output.accept("No existing encrypted files found at '" + encryptedSide + "'; skipping backend decryption check");
    }

    String storeName = Boolean.TRUE.equals(targetKeyring) ? "the OS keyring"
      : Boolean.FALSE.equals(targetKeyring) ? "the Bitferry volume vault"
      : (rclone.vaultProvider().orElse(org.bitferry.vault.Vault.volume()) == org.bitferry.vault.Vault.keyring()
        ? "the OS keyring" : "the Bitferry volume vault");
    if (simulated) {
      if (output != null) {
        output.accept((hasContent ? "Verified encryption credentials against '" + encryptedSide + "'; " : "")
          + "would store credentials in " + storeName + " for task " + rclone.tag() + " (simulated - nothing was written)");
      }
      return true;
    }
    rclone.encryption().restoreCredentials(password, input.salt(), targetKeyring, false);
    manager.commit();
    if (output != null) {
      output.accept((hasContent ? "Verified encryption credentials against '" + encryptedSide + "' and " : "")
        + "stored credentials in " + storeName + " for task " + rclone.tag());
    }
    return true;
  }

  /// Run an automated read-only health check for Rclone tasks (including Equalize
  /// bisync workdir state and encrypted endpoint verification).
  Repair.HealthReport checkHealth(Rclone rclone, Consumer<String> output) {
    List<Repair.HealthCheck> checks = new ArrayList<>();
    List<Repair.Operation> autoFixes = new ArrayList<>();
    Repair.Operation promptFix = null;
    List<Repair.Operation> destructiveFixes = new ArrayList<>();

    if (!rclone.isIntact()) {
      checks.add(new Repair.HealthCheck("Endpoints", false, "One or more task volumes are offline", null));
      return new Repair.HealthReport(List.copyOf(checks), List.of(), null, List.of());
    }

    if (rclone.usesVault()) {
      if (rclone.hasMissingCredentials()) {
        checks.add(new Repair.HealthCheck("Credentials", false, "Encryption password is missing", Repair.RESTORE_RCLONE_CREDENTIALS));
        promptFix = Repair.RESTORE_RCLONE_CREDENTIALS;
      } else {
        String encryptedSide = rclone.encryption().encryptedSide(rclone);
        if (cryptProbe.hasEncryptedContent(encryptedSide)) {
          try {
            cryptProbe.conform(rclone, encryptedSide);
            checks.add(new Repair.HealthCheck("Credentials", true, "Encryption credentials verified", null));
          } catch (BitferryError e) {
            checks.add(new Repair.HealthCheck("Credentials", false,
              "Stored encryption credentials do not match encrypted content", Repair.RESTORE_RCLONE_CREDENTIALS));
            promptFix = Repair.RESTORE_RCLONE_CREDENTIALS;
          }
        } else {
          checks.add(new Repair.HealthCheck("Credentials", true, "Encryption credentials stored", null));
        }
      }
    }

    if (rclone instanceof Equalize equalize) {
      destructiveFixes.add(Repair.RESYNC);
      Path workdir = equalize.workdir();
      if (Files.isDirectory(workdir)) {
        try (var stream = Files.list(workdir)) {
          List<String> names = stream.map(p -> p.getFileName().toString()).toList();
          boolean hasBaseline = names.stream().anyMatch(n -> n.endsWith(".path1.lst"));
          boolean hasTransient = names.stream().anyMatch(n -> n.endsWith(".lck") || n.endsWith(".lst-err") || n.endsWith(".lst-new"));
          if (hasTransient) {
            checks.add(new Repair.HealthCheck("Bisync state", false,
              "Stale bisync lock or crash files present" + (hasBaseline ? " (sync baseline intact)" : ""),
              Repair.BISYNC_CLEANUP));
            autoFixes.add(Repair.BISYNC_CLEANUP);
          } else if (hasBaseline) {
            checks.add(new Repair.HealthCheck("Bisync state", true, "Bisync sync baseline is intact", null));
          } else {
            checks.add(new Repair.HealthCheck("Bisync state", true,
              "Bisync baseline will be initialized automatically on first run", null));
          }
        } catch (IOException e) {
          checks.add(new Repair.HealthCheck("Bisync state", false,
            "Cannot inspect bisync workdir " + workdir + ": " + e.getMessage(), null));
        }
      } else {
        checks.add(new Repair.HealthCheck("Bisync state", true,
          "Bisync baseline will be initialized automatically on first run", null));
      }
    } else if (!rclone.usesVault()) {
      checks.add(new Repair.HealthCheck("Endpoints", true, "Task endpoints are online and ready", null));
    }

    if (output != null) {
      for (Repair.HealthCheck check : checks) {
        output.accept((check.healthy() ? "✓ " : "! ") + check.area() + ": " + check.summary());
      }
    }
    return new Repair.HealthReport(List.copyOf(checks), List.copyOf(autoFixes), promptFix, List.copyOf(destructiveFixes));
  }

  boolean autoRepair(Rclone rclone, Repair.Input input, boolean dryRun, Consumer<String> output) {
    Repair.HealthReport report = checkHealth(rclone, output);
    if (report.isHealthy()) {
      if (output != null) output.accept("No repairs needed for task " + rclone.tag());
      return true;
    }
    Repair.Input resolved = input == null ? Repair.Input.EMPTY : input;
    if (report.promptFix() != null && (resolved.password() == null || resolved.password().isEmpty())) {
      if (output != null) {
        output.accept("Encryption password is required to complete repair for task " + rclone.tag());
      }
      return false;
    }
    boolean ok = true;
    if (report.promptFix() != null) {
      ok = restoreCredentials(rclone, resolved, dryRun, output);
      if (!ok) return false;
    }
    if (rclone instanceof Equalize equalize) {
      for (Repair.Operation op : report.autoFixes()) {
        if ("bisync-cleanup".equals(op.id())) {
          ok = ok && cleanupBisync(equalize, dryRun, output);
        }
      }
    }
    return ok;
  }

  /// Remove only stale bisync lock and interrupted crash listing artifacts (`.lck`,
  /// `.lst-err`, `.lst-new`) while preserving `.path1.lst`/`.path2.lst` baselines.
  boolean cleanupBisync(Equalize equalize, boolean dryRun, Consumer<String> output) {
    Manager manager = equalize.manager();
    boolean simulated = dryRun || manager.simulate;
    Path workdir = equalize.workdir();
    if (!Files.isDirectory(workdir)) {
      if (output != null) {
        output.accept("No bisync workdir exists yet at " + workdir + "; nothing to clean up");
      }
      return true;
    }
    List<Path> transientFiles = new ArrayList<>();
    boolean hasBaseline = false;
    try (var stream = Files.list(workdir)) {
      for (Path entry : stream.toList()) {
        String name = entry.getFileName().toString();
        if (name.endsWith(".path1.lst") || name.endsWith(".path2.lst")) {
          hasBaseline = true;
        } else if (name.endsWith(".lck") || name.endsWith(".lst-err") || name.endsWith(".lst-new")) {
          transientFiles.add(entry);
        }
      }
    } catch (IOException e) {
      if (output != null) output.accept("Failed to inspect bisync workdir " + workdir + ": " + e.getMessage());
      return false;
    }
    if (transientFiles.isEmpty()) {
      if (output != null) {
        output.accept("No transient bisync lock or crash files found in " + workdir
          + (hasBaseline ? " (sync baseline is intact)" : " (no sync baseline established yet)"));
      }
      return true;
    }
    if (simulated) {
      for (Path f : transientFiles) {
        if (output != null) output.accept("Would remove " + f.getFileName() + " (simulated - nothing was removed)");
      }
      if (output != null) {
        output.accept(hasBaseline
          ? "Sync baseline (.path1.lst/.path2.lst) would be preserved"
          : "Note: no sync baseline exists yet; the next run will still perform an initial --resync");
      }
      return true;
    }
    for (Path f : transientFiles) {
      try {
        Files.deleteIfExists(f);
        if (output != null) output.accept("Removed " + f.getFileName());
      } catch (IOException e) {
        if (output != null) output.accept("Failed to remove " + f + ": " + e.getMessage());
        return false;
      }
    }
    if (equalize.isIntact() && !equalize.hasMissingCredentials()) {
      List<String> endpoints = equalize.encryption().processOpts(equalize);
      equalize.prepareWorkdir(endpoints.get(endpoints.size() - 2), endpoints.get(endpoints.size() - 1));
    }
    if (output != null) {
      output.accept(hasBaseline
        ? "Cleared " + transientFiles.size() + " transient bisync file(s); sync baseline preserved"
        : "Cleared " + transientFiles.size() + " transient bisync file(s)");
    }
    return true;
  }

  /// Repair an Equalize (bisync) task by running `rclone bisync --resync`:
  /// dry-run/simulate runs against an isolated empty temp workdir; real runs
  /// invalidate any stale lock/listing state first so `--resync` rebuilds cleanly.
  boolean resync(Equalize equalize, boolean dryRun, Consumer<String> output) {
    return resync(equalize, Repair.Input.EMPTY, dryRun, output);
  }

  boolean resync(Equalize equalize, Repair.Input input, boolean dryRun, Consumer<String> output) {
    if (equalize.hasMissingCredentials()) {
      String msg = "Encryption credentials are missing for task " + equalize.tag()
        + "; run 'restore encryption password' before running bisync --resync";
      if (output != null) output.accept(msg);
      return false;
    }
    String resyncMode = Repair.normalizeResyncMode(input != null ? input.resyncMode() : null);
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
      List<String> opArgs = new ArrayList<>();
      opArgs.add("bisync");
      opArgs.add("--resync");
      if (resyncMode != null) {
        opArgs.add("--resync-mode");
        opArgs.add(resyncMode);
      }
      opArgs.add("--workdir");
      opArgs.add(workdir.toString());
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
