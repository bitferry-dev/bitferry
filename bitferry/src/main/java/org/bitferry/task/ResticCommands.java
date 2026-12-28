package org.bitferry.task;

import org.bitferry.*;
import java.util.*;
import java.util.regex.*;

/// Command-line builders, co-repository lookup, and output diagnostic helpers shared
/// across the Restic repository, credentials, and execution components.
final class ResticCommands {

  private static final Pattern JSON_MESSAGE = Pattern.compile("\"message\":\"([^\"]*)\"");

  private ResticCommands() {}

  static String resolveExecutable() {
    return ExecutorSupport.resolveExecutable("restic");
  }

  static String repoPath(Restic restic) {
    return restic.repoEndpoint().processOpts();
  }

  /// The verbosity options shared by every restic invocation. The flags apply to
  /// both execution modes by design (the passthrough terminal and the captured
  /// consumer). No progress option is ever requested: restic's interactive progress
  /// bar self-gates on stderr being a terminal, and the captured mode merges stderr
  /// into the pipe, turning the bar off.
  static List<String> commonOptions(Manager manager) {
    List<String> opts = new ArrayList<>();
    if (manager.verbose()) opts.add("--verbose");
    if (manager.quiet) opts.add("--quiet");
    return opts;
  }

  /// The backup tasks sharing this task's repository (per [Restic#sameRepository]),
  /// this task included. The restore tasks do not participate: they hold neither
  /// a cadence nor a retention policy. The live tasks only: the deletion tombstones
  /// are invisible for all the operations and must not receive the service.
  static List<Backup> coRepoTasks(Backup backup) {
    String repo = repoPath(backup);
    List<Backup> sharing = new ArrayList<>();
    for (Task t : backup.manager().liveTasks().values()) {
      if (t.isIntact() && t instanceof Backup other && Restic.sameRepository(repo, repoPath(other))) {
        sharing.add(other);
      }
    }
    return sharing;
  }

  static List<String> backupCommand(Backup backup) {
    Manager manager = backup.manager();
    String repo = backup.destination().processOpts();

    List<String> cmd = new ArrayList<>();
    cmd.add(resolveExecutable());
    cmd.add("backup");
    cmd.add(".");
    cmd.add("--tag");
    cmd.add(Tags.MARKER + "," + backup.tag());

    for (String exc : backup.exclude()) {
      cmd.add("--exclude");
      cmd.add(exc);
    }
    // Exclude Bitferry storage files and per-task metadata
    cmd.add("--exclude");
    cmd.add(Bitferry.STORAGE + "*");
    cmd.add("--exclude");
    cmd.add(Bitferry.STORAGE + "*/**");

    // Process options
    cmd.addAll(backup.processOptions());

    // Common options
    cmd.addAll(commonOptions(manager));

    // Dry run
    if (manager.simulate) {
      cmd.add("--dry-run");
    }

    // Repo
    cmd.add("-r");
    cmd.add(repo);
    return cmd;
  }

  static List<List<String>> commands(Backup backup) {
    return List.of(ExecutorSupport.displayCommand(backupCommand(backup)));
  }

  static List<String> serveCheckCommand(Restic restic) {
    Manager manager = restic.manager();
    List<String> checkCmd = new ArrayList<>();
    checkCmd.add(resolveExecutable());
    checkCmd.add("check");
    if (restic.check() != null) {
      checkCmd.addAll(restic.check());
    }
    checkCmd.addAll(commonOptions(manager));
    checkCmd.add("-r");
    checkCmd.add(restic.repoEndpoint().processOpts());
    return checkCmd;
  }

  static List<String> serveForgetCommand(Backup backup) {
    if (backup.forget() == null || backup.forget().isEmpty()) return null;
    Manager manager = backup.manager();
    List<String> forgetCmd = new ArrayList<>();
    forgetCmd.add(resolveExecutable());
    forgetCmd.add("forget");
    forgetCmd.add("--tag");
    forgetCmd.add(Tags.MARKER + "," + backup.tag());
    forgetCmd.addAll(backup.forget());
    forgetCmd.addAll(commonOptions(manager));
    if (manager.simulate) {
      forgetCmd.add("--dry-run");
    }
    forgetCmd.add("-r");
    forgetCmd.add(backup.destination().processOpts());
    return forgetCmd;
  }

  static List<String> pruneCommand(Backup backup) {
    Manager manager = backup.manager();
    List<String> pruneCmd = new ArrayList<>();
    pruneCmd.add(resolveExecutable());
    pruneCmd.add("prune");
    if (backup.prune() != null) {
      pruneCmd.addAll(backup.prune());
    }
    pruneCmd.addAll(commonOptions(manager));
    if (manager.simulate) {
      pruneCmd.add("--dry-run");
    }
    pruneCmd.add("-r");
    pruneCmd.add(backup.destination().processOpts());
    return pruneCmd;
  }

  static List<List<String>> serveCommands(Backup backup) {
    List<List<String>> cmds = new ArrayList<>();
    cmds.add(ExecutorSupport.displayCommand(serveCheckCommand(backup)));
    List<String> forget = serveForgetCommand(backup);
    if (forget != null) cmds.add(ExecutorSupport.displayCommand(forget));
    cmds.add(ExecutorSupport.displayCommand(pruneCommand(backup)));
    return cmds;
  }

  static List<List<String>> serveCommands(Restore restore) {
    return List.of(ExecutorSupport.displayCommand(serveCheckCommand(restore)));
  }

  static List<String> restoreCommand(Restore restore) {
    Manager manager = restore.manager();
    List<String> cmd = new ArrayList<>();
    cmd.add(resolveExecutable());
    cmd.add("restore");
    String snapshot = restore.snapshotId();
    cmd.add(snapshot);
    // Restic applies --tag only when snapshot ID "latest" (or "latest:subfolder") is given.
    // When restoring a specific snapshot ID directly, --tag is inapplicable and omitted.
    if (Restore.isLatestSnapshot(snapshot)) {
      cmd.add("--tag");
      String scope = restore.snapshotTag();
      cmd.add(scope != null && !scope.isBlank() ? scope : Tags.MARKER);
    }
    cmd.add("--target");
    cmd.add(restore.destination().processOpts());

    Restore.validateFilters(restore.include(), restore.exclude());
    if (!restore.include().isEmpty()) {
      for (String inc : restore.include()) {
        cmd.add("--include");
        cmd.add(inc);
      }
      // Restic disallows --exclude alongside --include. Negated include rules
      // run last so even a foreign snapshot cannot replace volume metadata.
      cmd.addAll(List.of("--include", "!" + Bitferry.STORAGE + "*",
        "--include", "!" + Bitferry.STORAGE + "*/**"));
    } else {
      for (String exc : restore.exclude()) {
        cmd.add("--exclude");
        cmd.add(exc);
      }
      // Exclude Bitferry storage files and per-task metadata
      cmd.add("--exclude");
      cmd.add(Bitferry.STORAGE + "*");
      cmd.add("--exclude");
      cmd.add(Bitferry.STORAGE + "*/**");
    }

    cmd.addAll(restore.processOptions());
    cmd.addAll(commonOptions(manager));
    if (manager.simulate) {
      cmd.add("--dry-run");
    }
    cmd.add("-r");
    cmd.add(restore.source().processOpts());
    return cmd;
  }

  static List<List<String>> commands(Restore restore) {
    return List.of(ExecutorSupport.displayCommand(restoreCommand(restore)));
  }

  /// Split text into non-empty lines, returning an empty list for null or blank input.
  static List<String> nonEmptyLines(String text) {
    if (text == null || text.isBlank()) return List.of();
    return text.lines().filter(l -> !l.isBlank()).toList();
  }

  /// Combine diagnostic stderr and stdout lines for error classification and reporting.
  static List<String> diagnosticLines(CommandExecutor.Result result) {
    List<String> lines = new ArrayList<>();
    lines.addAll(nonEmptyLines(result.stderr()));
    lines.addAll(nonEmptyLines(result.stdout()));
    return lines;
  }

  /// Whether a non-zero restic exit means the repository rejected the password: the
  /// dedicated exit code (12 on the current restic versions) or the password complaint
  /// in the backend output (the older versions exit with the plain 1).
  static boolean wrongPassword(int exitCode, List<String> output) {
    if (exitCode == 12) return true;
    for (String line : output) {
      String l = AnsiFormat.strip(line).toLowerCase(Locale.ROOT);
      if (l.contains("wrong password") || l.contains("no key found")) return true;
    }
    return false;
  }

  /// The backend's own last word on the failure (the leading "Fatal: " dropped; the
  /// message of a JSON error line), or an empty string when it said nothing.
  static String lastReport(List<String> output) {
    for (int i = output.size() - 1; i >= 0; i--) {
      String line = AnsiFormat.strip(output.get(i)).trim();
      if (line.isEmpty()) continue;
      if (line.startsWith("{")) {
        Matcher m = JSON_MESSAGE.matcher(line);
        if (m.find()) return m.group(1).replaceFirst("(?i)^Fatal:\\s*", "");
      }
      return line.replaceFirst("(?i)^Fatal:\\s*", "");
    }
    return "";
  }
}
