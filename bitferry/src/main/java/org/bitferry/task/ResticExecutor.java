package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.Endpoint;
import java.lang.System.Logger.Level;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/// Restic backend executor facade coordinating [ResticRepository], [ResticCredentials],
/// and [ResticCommands] for backup, restore, and maintenance workflows.
final class ResticExecutor {

  private static final System.Logger LOG = System.getLogger(ResticExecutor.class.getName());

  private final CommandExecutor commandExecutor;
  private final ResticRepository repository;
  private final ResticCredentials credentials;

  ResticExecutor(CommandExecutor commandExecutor) {
    this.commandExecutor = commandExecutor;
    this.repository = new ResticRepository(commandExecutor);
    this.credentials = new ResticCredentials(commandExecutor);
  }

  void conformBackup(Backup backup) {
    repository.conformBackup(backup);
  }

  void conformRestore(Restore restore) {
    repository.conformRestore(restore);
  }

  void format(Backup backup) {
    repository.format(backup);
  }

  static boolean hasRepository(String repo) {
    return ResticRepository.hasRepository(repo);
  }

  static String invalidRepositoryForWipe(Path repoDir) {
    return ResticRepository.invalidRepositoryForWipe(repoDir);
  }

  List<Snapshot> snapshots(Restic restic) {
    return repository.snapshots(restic);
  }

  List<Snapshot> snapshots(Manager manager, Endpoint repository, String password) {
    return this.repository.snapshots(manager, repository, password);
  }

  List<String> passwd(Restic restic, String newPassword) {
    return credentials.passwd(restic, newPassword);
  }

  boolean unlock(Restic restic, boolean removeAll, boolean dryRun, Consumer<String> output) {
    return repository.unlock(restic, removeAll, dryRun, output);
  }

  boolean repairState(Restic restic, boolean dryRun, Consumer<String> output) {
    return repository.repairState(restic, dryRun, output);
  }

  boolean repairIndex(Restic restic, boolean dryRun, Consumer<String> output) {
    return repository.repairIndex(restic, credentials, dryRun, output);
  }

  boolean repairSnapshots(Restic restic, boolean dryRun, Consumer<String> output) {
    return repository.repairSnapshots(restic, credentials, dryRun, output);
  }

  boolean restoreCredentials(Restic restic, Repair.Input input, boolean dryRun, Consumer<String> output) {
    return credentials.restoreCredentials(restic, input, dryRun, output);
  }

  Repair.HealthReport checkHealth(Restic restic, Consumer<String> output) {
    return repository.checkHealth(restic, credentials, output);
  }

  boolean autoRepair(Restic restic, Repair.Input input, boolean dryRun, Consumer<String> output) {
    Repair.HealthReport report = checkHealth(restic, output);
    if (report.isHealthy()) {
      if (output != null) output.accept("No repairs needed for task " + restic.tag());
      return true;
    }
    Repair.Input resolved = input == null ? Repair.Input.EMPTY : input;
    if (report.promptFix() != null && (resolved.password() == null || resolved.password().isEmpty())) {
      if (output != null) {
        output.accept("Repository password is required to complete repair for task " + restic.tag());
      }
      return false;
    }
    boolean ok = true;
    if (report.promptFix() != null) {
      ok = credentials.restoreCredentials(restic, resolved, dryRun, output);
      if (!ok) return false;
    }
    for (Repair.Operation op : report.autoFixes()) {
      boolean stepOk = switch (op.id()) {
        case "restore-credentials" -> credentials.restoreCredentials(restic, resolved, dryRun, output);
        case "repair-state" -> repository.repairState(restic, dryRun, output);
        case "unlock-stale" -> repository.unlock(restic, false, dryRun, output);
        case "repair-index" -> repository.repairIndex(restic, credentials, dryRun, output);
        default -> true;
      };
      ok = ok && stepOk;
    }
    return ok;
  }

  List<String> backupCommand(Backup backup) {
    return ResticCommands.backupCommand(backup);
  }

  List<List<String>> commands(Backup backup) {
    return ResticCommands.commands(backup);
  }

  List<String> serveCheckCommand(Restic restic) {
    return ResticCommands.serveCheckCommand(restic);
  }

  List<String> serveForgetCommand(Backup backup) {
    return ResticCommands.serveForgetCommand(backup);
  }

  List<String> pruneCommand(Backup backup) {
    return ResticCommands.pruneCommand(backup);
  }

  List<List<String>> serveCommands(Backup backup) {
    return ResticCommands.serveCommands(backup);
  }

  List<List<String>> serveCommands(Restore restore) {
    return ResticCommands.serveCommands(restore);
  }

  List<String> restoreCommand(Restore restore) {
    return ResticCommands.restoreCommand(restore);
  }

  List<List<String>> commands(Restore restore) {
    return ResticCommands.commands(restore);
  }

  Task.Outcome runBackup(Backup backup, Consumer<String> output) {
    Manager manager = backup.manager();
    String repo = backup.destination().processOpts();
    Path repoDir = Path.of(repo);
    Path cwd = Path.of(backup.source().processOpts());

    // Ensure every co-repository task has an entry in the repository state upon the first touch
    List<Backup> coRepo = ResticCommands.coRepoTasks(backup);
    ResticRepositoryState state = ResticRepositoryState.load(repoDir);
    if (!manager.simulate && state.normalize(coRepo.stream().map(Task::tag).toList())) {
      state.save(repoDir);
    }

    // Service check before backup: the service covers the whole repository (every
    // co-repository retention policy), so it runs when any co-repository task's
    // cadence is due - not only this task's own one
    boolean due = coRepo.stream().anyMatch(t -> state.isDue(t.tag(), t.cadence()));
    if (due) {
      LOG.log(Level.INFO, () -> "Serve cadence triggered for task " + backup.tag() + "; running service before backup");
      ExecutorSupport.info(manager, output, () -> "Serve cadence triggered for task " + backup.tag() + "; running service before backup");
      Task.Outcome served = serveBackup(backup, output);
      if (!served.ok()) {
        String msg = "Service failed before backup for task " + backup.tag() + "; aborting backup";
        LOG.log(Level.ERROR, () -> msg);
        if (output != null) output.accept(msg);
        return Task.Outcome.FAILURE;
      }
    }

    ExecutorSupport.info(manager, output, () -> "Backing up " + backup.source().processOpts() + " into the Restic repository " + repo);

    List<String> cmd = backupCommand(backup);
    // The exit code 3 is tolerated: restic reports the snapshot written with some
    // source files unreadable - a partial success (the outright failure would skip
    // the maintenance recording and skew the backups_since_maintenance cadence)
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, cwd, resolveEnvironment(backup, repo, output), backup.tag(), output, 3);
    if (outcome == Task.Outcome.FAILURE) {
      // The stored token may have gone stale (the password rotated by a co-repository
      // task while this volume was absent): re-sync from a sibling and retry once
      if (!credentials.healStaleToken(backup, repo)) return Task.Outcome.FAILURE;
      if (output != null) output.accept("Retrying the backup after the stale token re-sync");
      outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, cwd, backup.processEnvironment(), backup.tag(), output, 3);
      if (outcome == Task.Outcome.FAILURE) return Task.Outcome.FAILURE;
    }

    // Record completed backup in the task's own repository state entry (reloaded
    // fresh: the service pass above may have reset the co-repository entries)
    if (!manager.simulate) {
      ResticRepositoryState fresh = ResticRepositoryState.load(repoDir);
      fresh.recordBackup(backup.tag());
      fresh.save(repoDir);
    }

    return outcome;
  }

  Task.Outcome serveBackup(Backup backup, Consumer<String> output) {
    Manager manager = backup.manager();
    String repo = backup.destination().processOpts();
    Map<String, String> environment = resolveEnvironment(backup, repo, output);

    ExecutorSupport.info(manager, output, () -> "Servicing the Restic repository " + repo);

    // The co-repository tasks: the service applies every sharing task's retention
    // policy (the per-task forget) and resets every sharing task's entry - whichever
    // task triggered the service, no policy starves
    List<Backup> coRepo = ResticCommands.coRepoTasks(backup);
    List<String> tags = coRepo.stream().map(Task::tag).toList();

    // Ensure every co-repository task has an entry in the repository state upon the first touch
    Path repoDir = Path.of(repo);
    ResticRepositoryState state = ResticRepositoryState.load(repoDir);
    if (!manager.simulate && state.normalize(tags)) {
      state.save(repoDir);
    }

    boolean[] tokenVerified = {false};

    // Step 1: Structural check (gatekeeper before any retention/prune; runs unconditionally)
    List<String> checkCmd = serveCheckCommand(backup);
    ExecutorSupport.info(manager, output, () -> "Checking the Restic repository " + repo);
    if (!executeServiceStep(backup, repo, checkCmd, tokenVerified, "check", output)) {
      String msg = "Service aborted for task " + backup.tag() + ": Restic repository check failed";
      LOG.log(Level.ERROR, () -> msg);
      if (output != null) output.accept(msg);
      return Task.Outcome.FAILURE;
    }
    environment = backup.processEnvironment();

    // Step 2: Retention per co-repository task (skipped when forget list is null/empty)
    for (Backup task : coRepo) {
      List<String> forgetCmd = serveForgetCommand(task);
      if (forgetCmd == null) continue; // The task holds no retention policy
      ExecutorSupport.info(manager, output, () -> "Applying retention policy of task " + task.tag() + " to the Restic repository " + repo);
      boolean forgetOk = ExecutorSupport.execute(commandExecutor, manager, forgetCmd, null, environment, backup.tag(), output).isSuccess();
      if (!forgetOk) {
        return Task.Outcome.FAILURE;
      }
    }

    // Step 3: Prune (reclaim space; runs unconditionally)
    List<String> pruneCmd = pruneCommand(backup);
    ExecutorSupport.info(manager, output, () -> "Pruning the Restic repository " + repo);
    if (!executeServiceStep(backup, repo, pruneCmd, tokenVerified, "prune", output)) {
      return Task.Outcome.FAILURE;
    }

    // Step 4: Reset every co-repository task's maintenance entry (reloaded fresh)
    if (!manager.simulate) {
      ResticRepositoryState fresh = ResticRepositoryState.load(repoDir);
      fresh.recordServe(tags);
      fresh.save(repoDir);
    }
    return Task.Outcome.SUCCESS;
  }

  private Map<String, String> resolveEnvironment(Restic restic, String repo, Consumer<String> output) {
    try {
      return restic.processEnvironment();
    } catch (BitferryError e) {
      if (!credentials.healStaleToken(restic, repo)) throw e;
      if (output != null) output.accept("Recovered missing repository password from co-repository task");
      return restic.processEnvironment();
    }
  }

  /// Execute one repository-authenticated service phase, healing a stale rotated password token
  /// once on the first failing command if Step 1 was skipped or stale.
  private boolean executeServiceStep(Backup backup, String repo, List<String> cmd,
      boolean[] tokenVerified, String phaseName, Consumer<String> output) {
    Manager manager = backup.manager();
    boolean ok = ExecutorSupport.execute(commandExecutor, manager, cmd, null, backup.processEnvironment(), backup.tag(), output).isSuccess();
    if (!ok && !tokenVerified[0] && credentials.healStaleToken(backup, repo)) {
      tokenVerified[0] = true;
      if (output != null) output.accept("Retrying the " + phaseName + " after the stale token re-sync");
      ok = ExecutorSupport.execute(commandExecutor, manager, cmd, null, backup.processEnvironment(), backup.tag(), output).isSuccess();
    } else if (ok) {
      tokenVerified[0] = true;
    }
    return ok;
  }

  Task.Outcome serveRestore(Restore restore, Consumer<String> output) {
    Manager manager = restore.manager();
    String repo = restore.source().processOpts();
    Map<String, String> environment = resolveEnvironment(restore, repo, output);

    ExecutorSupport.info(manager, output, () -> "Checking the Restic repository " + repo);

    List<String> checkCmd = serveCheckCommand(restore);
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, checkCmd, null, environment, restore.tag(), output);
    if (!outcome.ok() && credentials.healStaleToken(restore, repo)) {
      environment = restore.processEnvironment();
      outcome = ExecutorSupport.execute(commandExecutor, manager, checkCmd, null, environment, restore.tag(), output);
    }
    return outcome;
  }

  Task.Outcome runRestore(Restore restore, Consumer<String> output) {
    Manager manager = restore.manager();
    String repo = restore.source().processOpts();
    String target = restore.destination().processOpts();

    ExecutorSupport.info(manager, output, () -> "Restoring the Restic repository " + repo + " into " + target);
    ExecutorSupport.info(manager, output, () -> {
      String snapshot = restore.snapshotId();
      if (!Restore.isLatestSnapshot(snapshot)) {
        return "Snapshot ID: " + snapshot;
      }
      String scope = restore.snapshotTag();
      // The scope advisory: the repo-wide fallback may select a sibling task's data
      // on a shared repository - say so instead of restoring silently
      return scope != null && !scope.isBlank()
        ? "Snapshot scope: the newest snapshot of backup task " + scope
        : "Snapshot scope: the newest " + Tags.MARKER + "-tagged snapshot of the Restic repository (no source backup task configured)";
    });

    List<String> cmd = restoreCommand(restore);
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, null, resolveEnvironment(restore, repo, output), restore.tag(), output);
    if (!outcome.ok() && credentials.healStaleToken(restore, repo)) {
      outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, null, restore.processEnvironment(), restore.tag(), output);
    }
    return outcome;
  }
}
