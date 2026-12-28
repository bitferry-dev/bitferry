package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.*;

import java.io.IOException;
import java.lang.System.Logger.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;

/// The default backend executor routing the task processing to the per-tool executors:
/// [RcloneExecutor] for the rclone-backed tasks and [ResticExecutor] for the
/// restic-backed ones. The tool executors build the backend command lines and spawn
/// the external utilities through the shared [CommandExecutor] seam.
public class SystemExecutor implements Executor {

  private static final System.Logger LOG = System.getLogger(SystemExecutor.class.getName());

  private final CommandExecutor commandExecutor;
  private final RcloneExecutor rcloneExecutor;
  private final ResticExecutor resticExecutor;

  public SystemExecutor() {
    this(CommandExecutor.system());
  }

  public SystemExecutor(CommandExecutor commandExecutor) {
    this.commandExecutor = Objects.requireNonNull(commandExecutor);
    this.rcloneExecutor = new RcloneExecutor(commandExecutor);
    this.resticExecutor = new ResticExecutor(commandExecutor);
  }

  public CommandExecutor commandExecutor() {
    return commandExecutor;
  }

  @Override
  public Task.Outcome run(Task task, Consumer<String> output) {
    LOG.log(Level.INFO, () -> "Processing task " + task.tag());
    // The double dispatch: the task lands on its per-tool slot
    return task.runWith(this, output);
  }

  @Override
  public Task.Outcome serve(Task task, Consumer<String> output) {
    LOG.log(Level.INFO, () -> "Servicing task " + task.tag());
    return task.serveWith(this, output);
  }

  @Override
  public Task.Outcome run(Rclone task, Consumer<String> output) {
    return rcloneExecutor.run(task, output);
  }

  @Override
  public Task.Outcome serve(Rclone task, Consumer<String> output) {
    return rcloneExecutor.serve(task, output);
  }

  @Override
  public Task.Outcome run(Backup task, Consumer<String> output) {
    return resticExecutor.runBackup(task, output);
  }

  @Override
  public Task.Outcome run(Restore task, Consumer<String> output) {
    return resticExecutor.runRestore(task, output);
  }

  @Override
  public Task.Outcome serve(Backup task, Consumer<String> output) {
    return resticExecutor.serveBackup(task, output);
  }

  @Override
  public Task.Outcome serve(Restore task, Consumer<String> output) {
    return resticExecutor.serveRestore(task, output);
  }

  @Override
  public void conform(Backup task) {
    resticExecutor.conformBackup(task);
  }

  @Override
  public void conform(Restore task) {
    resticExecutor.conformRestore(task);
  }

  @Override
  public void format(Backup backup) {
    resticExecutor.format(backup);
  }

  @Override
  public void conform(Rclone rclone) {
    rcloneExecutor.conform(rclone);
  }

  @Override
  public void conform(Rclone rclone, String encryptedSide) {
    rcloneExecutor.conform(rclone, encryptedSide);
  }

  @Override
  public List<String> passwd(Restic restic, String newPassword) {
    return resticExecutor.passwd(restic, newPassword);
  }

  @Override
  public List<Snapshot> snapshots(Restic restic) {
    return resticExecutor.snapshots(restic);
  }

  @Override
  public List<Snapshot> snapshots(Manager manager, Endpoint repository, String password) {
    return resticExecutor.snapshots(manager, repository, password);
  }

  @Override
  public boolean repair(Task task, Repair.Operation operation, boolean dryRun, Consumer<String> output) {
    return repair(task, operation, Repair.Input.EMPTY, dryRun, output);
  }

  @Override
  public boolean repair(Task task, Repair.Operation operation, Repair.Input input, boolean dryRun, Consumer<String> output) {
    Repair.Input resolvedInput = input == null ? Repair.Input.EMPTY : input;
    if (task instanceof Restic restic) {
      return switch (operation.id()) {
        case "unlock-stale" -> resticExecutor.unlock(restic, false, dryRun, output);
        case "unlock-all" -> resticExecutor.unlock(restic, true, dryRun, output);
        case "repair-state" -> resticExecutor.repairState(restic, dryRun, output);
        case "repair-index" -> resticExecutor.repairIndex(restic, dryRun, output);
        case "repair-snapshots" -> resticExecutor.repairSnapshots(restic, dryRun, output);
        case "restore-credentials" -> resticExecutor.restoreCredentials(restic, resolvedInput, dryRun, output);
        default -> unknownRepairOperation(task, operation, output);
      };
    }
    if (task instanceof Equalize equalize) {
      return switch (operation.id()) {
        case "bisync-cleanup" -> rcloneExecutor.cleanupBisync(equalize, dryRun, output);
        case "resync" -> rcloneExecutor.resync(equalize, resolvedInput, dryRun, output);
        case "restore-credentials" -> rcloneExecutor.restoreCredentials(equalize, resolvedInput, dryRun, output);
        default -> unknownRepairOperation(task, operation, output);
      };
    }
    if (task instanceof Rclone rclone && rclone.usesVault() && "restore-credentials".equals(operation.id())) {
      return rcloneExecutor.restoreCredentials(rclone, resolvedInput, dryRun, output);
    }
    String message = "Repair operation " + operation.id() + " is not supported for task " + task.tag() + " (" + task.backend() + ")";
    LOG.log(Level.WARNING, () -> message);
    if (output != null) output.accept(message);
    return false;
  }

  private boolean unknownRepairOperation(Task task, Repair.Operation operation, Consumer<String> output) {
    String message = "Unknown repair operation " + operation.id() + " for task " + task.tag();
    LOG.log(Level.WARNING, () -> message);
    if (output != null) output.accept(message);
    return false;
  }

  @Override
  public Repair.HealthReport checkHealth(Task task, Consumer<String> output) {
    if (task instanceof Restic restic) {
      return resticExecutor.checkHealth(restic, output);
    }
    if (task instanceof Rclone rclone) {
      return rcloneExecutor.checkHealth(rclone, output);
    }
    return Executor.super.checkHealth(task, output);
  }

  @Override
  public boolean autoRepair(Task task, Repair.Input input, boolean dryRun, Consumer<String> output) {
    if (task instanceof Restic restic) {
      return resticExecutor.autoRepair(restic, input, dryRun, output);
    }
    if (task instanceof Rclone rclone) {
      return rcloneExecutor.autoRepair(rclone, input, dryRun, output);
    }
    return Executor.super.autoRepair(task, input, dryRun, output);
  }

  @Override
  public List<List<String>> commands(Rclone rclone) {
    return rcloneExecutor.commands(rclone);
  }

  @Override
  public List<List<String>> commands(Backup backup) {
    return resticExecutor.commands(backup);
  }

  @Override
  public List<List<String>> commands(Restore restore) {
    return resticExecutor.commands(restore);
  }

  @Override
  public List<List<String>> serveCommands(Rclone rclone) {
    return rcloneExecutor.serveCommands(rclone);
  }

  @Override
  public List<List<String>> serveCommands(Backup backup) {
    return resticExecutor.serveCommands(backup);
  }

  @Override
  public List<List<String>> serveCommands(Restore restore) {
    return resticExecutor.serveCommands(restore);
  }

  /// @see ExecutorSupport#executableName(String)
  static String executableName(String backend) {
    return ExecutorSupport.executableName(backend);
  }

  /// @see ExecutorSupport#resolveExecutable(String, Function, Path)
  static String resolveExecutable(String backend, Function<String, String> environment, Path javaHome) {
    return ExecutorSupport.resolveExecutable(backend, environment, javaHome);
  }

  /// @see ExecutorSupport#resolveExecutable(String, Function, Path, Path)
  static String resolveExecutable(String backend, Function<String, String> environment, Path javaHome, Path currentExecutable) {
    return ExecutorSupport.resolveExecutable(backend, environment, javaHome, currentExecutable);
  }

  /// @see ExecutorSupport#resolveExecutable(String)
  static String resolveExecutable(String backend) {
    return ExecutorSupport.resolveExecutable(backend);
  }

  /// Query the specified backend (`"rclone"` or `"restic"`) for its version output.
  /// Returns the captured lines, or a diagnostic line if the executable could not
  /// be invoked or exited with a non-zero status.
  public static List<String> backendVersion(String backend) {
    return backendVersion(backend, CommandExecutor.system());
  }

  static List<String> backendVersion(String backend, CommandExecutor executor) {
    String executable = ExecutorSupport.resolveExecutable(backend);
    try {
      CommandExecutor.Result result = executor.capture(List.of(executable, "version"), null, Map.of());
      if (result.exitCode() != 0) {
        return List.of(backend + ": unavailable (exit " + result.exitCode() + ")");
      }
      List<String> lines = result.stdout().isEmpty()
        ? List.of()
        : result.stdout().lines().filter(l -> !l.isEmpty()).toList();
      return lines.isEmpty() ? List.of(backend + ": unknown") : lines;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return List.of(backend + ": unavailable (" + e.getMessage() + ")");
    } catch (IOException | RuntimeException e) {
      return List.of(backend + ": unavailable (" + e.getMessage() + ")");
    }
  }

  /// @see ExecutorSupport#isBundled(String, String, Function, Path)
  static boolean isBundled(String executable, String backend, Function<String, String> environment, Path javaHome) {
    return ExecutorSupport.isBundled(executable, backend, environment, javaHome);
  }

  /// @see ExecutorSupport#isBundled(String, String, Function, Path, Path)
  static boolean isBundled(String executable, String backend, Function<String, String> environment, Path javaHome, Path currentExecutable) {
    return ExecutorSupport.isBundled(executable, backend, environment, javaHome, currentExecutable);
  }

  /// @see ExecutorSupport#isBundled(String, String)
  static boolean isBundled(String executable, String backend) {
    return ExecutorSupport.isBundled(executable, backend);
  }

  /// @see ExecutorSupport#displayExecutable(String, Function, Path)
  static String displayExecutable(String executable, Function<String, String> environment, Path javaHome) {
    return ExecutorSupport.displayExecutable(executable, environment, javaHome);
  }

  /// @see ExecutorSupport#displayExecutable(String)
  static String displayExecutable(String executable) {
    return ExecutorSupport.displayExecutable(executable);
  }

  /// @see ExecutorSupport#displayCommandLine(List)
  static String displayCommandLine(List<String> command) {
    return ExecutorSupport.displayCommandLine(command);
  }
}
