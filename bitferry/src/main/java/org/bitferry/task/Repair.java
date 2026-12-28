package org.bitferry.task;

import org.bitferry.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/// The repair operations registry: the backend-neutral source for the frontends'
/// repair surfaces (the GUI repair dialog, the CLI repair command). Every operation
/// carries its stable id (the executor dispatch key), the display label, the user
/// description, the destructive flag gating the explicit confirmation, and any
/// interactive parameter prompt needed.
public final class Repair {

  /// What additional user input a repair operation requires before execution.
  public enum PromptKind {
    NONE,
    RESTIC_PASSWORD,
    RCLONE_CRYPT_PAIR,
    RESYNC_MODE
  }

  /// User-supplied repair parameters (passwords, keyring placement, bisync resync mode).
  public record Input(String password, String salt, Boolean keyring, String resyncMode) {
    public static final Input EMPTY = new Input(null, null, null, null);

    public Input(String password, String salt, Boolean keyring) {
      this(password, salt, keyring, null);
    }
  }

  /// Contextual repair diagnosis ordering operations by urgency and reporting local findings.
  public record Diagnosis(List<Operation> recommended, List<String> findings) {}

  /// One item produced by an automated task health check.
  public record HealthCheck(String area, boolean healthy, String summary, Operation suggestedFix) {}

  /// Automated health report partitioning checks into safe automated fixes,
  /// user-prompted credential recovery (only when stored and sibling passwords are missing or invalid),
  /// and destructive fallback operations.
  public record HealthReport(
    List<HealthCheck> checks,
    List<Operation> autoFixes,
    Operation promptFix,
    List<Operation> destructiveFixes
  ) {
    public boolean isHealthy() {
      return checks.stream().allMatch(HealthCheck::healthy);
    }
  }

  /// One selectable repair operation.
  public record Operation(String id, String label, String description, boolean destructive, PromptKind prompt) {

    public Operation(String id, String label, String description, boolean destructive) {
      this(id, label, description, destructive, PromptKind.NONE);
    }

    /// The pickers render the label alone; the description travels separately.
    @Override
    public String toString() {
      return label;
    }
  }

  /// Remove the repository locks restic considers stale (their holding process is no
  /// longer running on the same host).
  public static final Operation UNLOCK_STALE = new Operation("unlock-stale",
    "remove stale locks",
    "Remove the repository locks Restic considers stale (their holding process is no longer running on this host); "
      + "the locks of the running clients (here or on other hosts) stay",
    false);

  /// Remove every repository lock regardless of staleness.
  public static final Operation UNLOCK_ALL = new Operation("unlock-all",
    "remove all locks",
    "Remove every Restic repository lock, including the ones of the possibly running clients on this or other hosts; "
      + "destructive - proceed only when the holders are known dead",
    true);

  /// Rebuild Bitferry's repository maintenance cadence file (.bitferry.json).
  public static final Operation REPAIR_STATE = new Operation("repair-state",
    "rebuild maintenance state",
    "Rebuild Bitferry's repository maintenance state (.bitferry.json) from live tasks sharing this repository",
    false);

  /// Rebuild the Restic repository index from pack files.
  public static final Operation REPAIR_INDEX = new Operation("repair-index",
    "rebuild index",
    "Rebuild the Restic repository index from pack files (non-destructive to snapshots and packs; dry-run runs restic check)",
    false);

  /// Scan and rewrite damaged Restic snapshots (drops unreadable files/directories).
  public static final Operation REPAIR_SNAPSHOTS = new Operation("repair-snapshots",
    "repair broken snapshots",
    "Scan and rewrite broken snapshots by dropping damaged files/directories (destructive - run 'rebuild index' first; causes data loss in damaged snapshots)",
    true);

  /// Restore missing or stale Restic repository password without rotating keys.
  public static final Operation RESTORE_RESTIC_CREDENTIALS = new Operation("restore-credentials",
    "restore password",
    "Verify and store a repository password for this task (e.g. after keyring loss) without rotating repository keys",
    false,
    PromptKind.RESTIC_PASSWORD);

  /// Remove only stale bisync lock and interrupted crash listing artifacts (.lck, .lst-err, .lst-new).
  public static final Operation BISYNC_CLEANUP = new Operation("bisync-cleanup",
    "clear bisync lock/crash files",
    "Remove stale bisync lock and interrupted listing files (.lck, .lst-err, .lst-new) while preserving the sync baseline",
    false);

  /// Reset bisync state and run `rclone bisync --resync` with an optional conflict mode.
  public static final Operation RESYNC = new Operation("resync",
    "bisync --resync",
    "Remove stale bisync lock or listing state and run rclone bisync --resync to rebuild the baseline "
      + "(defaults to --resync-mode path1 unless another mode is chosen; unpropagated deletions may reappear)",
    true,
    PromptKind.RESYNC_MODE);

  /// Restore missing Rclone crypt encryption credentials without deleting the task.
  public static final Operation RESTORE_RCLONE_CREDENTIALS = new Operation("restore-credentials",
    "restore encryption password",
    "Verify and store the encryption password (and optional salt) for this task without recreating it",
    false,
    PromptKind.RCLONE_CRYPT_PAIR);

  private static final Set<String> VALID_RESYNC_MODES = Set.of("path1", "path2", "newer", "older", "larger", "smaller");

  private Repair() {}

  /// Validate an optional `--resync-mode` value, returning the normalized lowercase mode or null.
  public static String normalizeResyncMode(String mode) {
    if (mode == null || mode.isBlank()) return null;
    String normalized = mode.trim().toLowerCase(Locale.ROOT);
    if (!VALID_RESYNC_MODES.contains(normalized)) {
      throw new BitferryError("Unsupported bisync resync mode '" + mode + "'; expected one of: path1, path2, newer, older, larger, smaller");
    }
    return normalized;
  }

  /// Return the repair operations applicable to the specified task (empty when none apply).
  public static List<Operation> operationsFor(Task task) {
    if (task instanceof Restic) {
      return List.of(
        UNLOCK_STALE,
        UNLOCK_ALL,
        REPAIR_STATE,
        REPAIR_INDEX,
        REPAIR_SNAPSHOTS,
        RESTORE_RESTIC_CREDENTIALS
      );
    }
    if (task instanceof Equalize equalize) {
      if (equalize.usesVault()) {
        return List.of(BISYNC_CLEANUP, RESYNC, RESTORE_RCLONE_CREDENTIALS);
      }
      return List.of(BISYNC_CLEANUP, RESYNC);
    }
    if (task instanceof Rclone && task.usesVault()) {
      return List.of(RESTORE_RCLONE_CREDENTIALS);
    }
    return List.of();
  }

  /// Inspect local task health (missing credentials, corrupt maintenance state,
  /// interrupted bisync residue) and return operations ordered by priority alongside notes.
  public static Diagnosis diagnose(Task task) {
    List<Operation> available = operationsFor(task);
    if (available.isEmpty()) {
      return new Diagnosis(List.of(), List.of());
    }
    List<Operation> prioritized = new ArrayList<>();
    List<String> findings = new ArrayList<>();

    boolean missingCreds = task.hasMissingCredentials();
    if (missingCreds) {
      findings.add("Stored password credentials are missing (e.g. deleted from keyring)");
      available.stream()
        .filter(op -> "restore-credentials".equals(op.id()))
        .findFirst()
        .ifPresent(prioritized::add);
    }

    if (task instanceof Restic restic) {
      try {
        Path repoDir = Path.of(restic.repoEndpoint().processOpts());
        Path stateFile = repoDir.resolve(ResticRepositoryState.FILENAME);
        if (Files.exists(stateFile) && ResticRepositoryState.load(repoDir).isCorruptOrMissing()) {
          findings.add("Repository maintenance state file (" + ResticRepositoryState.FILENAME + ") is unreadable or corrupt");
          prioritized.add(REPAIR_STATE);
        }
      } catch (RuntimeException ignored) {
        // Offline endpoint is handled by staleness status
      }
    }

    if (task instanceof Equalize equalize) {
      Path wd = equalize.workdir();
      if (Files.isDirectory(wd)) {
        try (Stream<Path> entries = Files.list(wd)) {
          List<String> names = entries.map(p -> p.getFileName().toString()).toList();
          boolean hasBaseline = names.stream().anyMatch(n -> n.endsWith(".path1.lst"));
          boolean hasTransient = names.stream().anyMatch(n -> n.endsWith(".lck") || n.endsWith(".lst-err") || n.endsWith(".lst-new"));
          if (hasTransient) {
            if (hasBaseline) {
              findings.add("Bisync lock or crash residue present alongside an existing baseline");
              prioritized.add(BISYNC_CLEANUP);
            } else {
              findings.add("Interrupted bisync files present without an established baseline");
              prioritized.add(RESYNC);
            }
          }
        } catch (Exception ignored) {
          // Workdir unreadable
        }
      }
    }

    for (Operation op : available) {
      if (!prioritized.contains(op)) prioritized.add(op);
    }
    return new Diagnosis(List.copyOf(prioritized), List.copyOf(findings));
  }
}
