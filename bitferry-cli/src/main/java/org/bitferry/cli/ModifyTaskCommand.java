package org.bitferry.cli;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.*;
import org.bitferry.vault.KeyringVault;

/// Modify parameters of an existing task.
@Command(name = "task", aliases = {"t"}, description = "Modify parameters of an existing task.")
public class ModifyTaskCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public ModifyTaskCommand() {}

  @Option(names = {"-h", "--help"}, usageHelp = true, description = "Show this help message and exit.")
  boolean help;

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Parameters(index = "0", description = "Tag matching task to modify.", paramLabel = "TAG")
  String tag;

  @Option(names = {"-p", "--password"}, description = "Update the repository password.")
  boolean password;

  @Option(names = "--vault", description = "Migrate sensitive data storage to @|bold,cyan bitferry|@ (volume storage) or @|bold,cyan keyring|@ (OS keyring).", paramLabel = "PROVIDER")
  String vault;

  @Option(names = "-z", description = "Shorthand for --vault bitferry.")
  boolean bitferryVault;

  @Option(names = "-k", description = "Shorthand for --vault keyring.")
  boolean keyring;

  @Option(names = "--source", description = "Update the source endpoint (intact tasks; immutable for restore repositories).", paramLabel = "ENDPOINT")
  String source;

  @Option(names = "--destination", description = "Update the destination endpoint (intact tasks; immutable for backup repositories).", paramLabel = "ENDPOINT")
  String destination;

  @Option(names = {"-t", "--type"}, description = "Operation type for rclone tasks (copy, update, replicate, equalize).", paramLabel = "TYPE")
  String type;

  @Option(names = "--forget", description = "Snapshot retention policy with profile @|bold,cyan (@default)|@, options, or @|bold,cyan -|@ to disable.", paramLabel = "PROFILE|OPTS")
  String forget;

  @Option(names = "--check", description = "Repository integrity check with profile @|bold,cyan (@default, @full)|@, options, or @|bold,cyan -|@ to clear extra options.", paramLabel = "PROFILE|OPTS")
  String check;

  @Option(names = "--prune", description = "Repository pruning with profile @|bold,cyan (@default)|@, options, or @|bold,cyan -|@ to clear extra options.", paramLabel = "PROFILE|OPTS")
  String prune;

  @Option(names = "--serve", description = "Serve cadence with profile @|bold,cyan (@default)|@, @|bold,cyan <duration>,<count>|@, or @|bold,cyan -|@ to disable.", paramLabel = "CADENCE")
  String serve;

  @Option(names = {"-b", "--backup-task"}, description = "Backup task tag scoping the restore snapshot selection, or @|bold,cyan -|@ for the default scope (derived from the repository when unambiguous, otherwise the newest bitferry-tagged snapshot repo-wide; restore tasks only).", paramLabel = "TAG")
  String backupTask;

  @Option(names = "--snapshot", description = "Snapshot ID to restore, or @|bold,cyan latest|@ / @|bold,cyan -|@ for the default latest (restore tasks only).", paramLabel = "ID")
  String snapshot;

  @Option(names = {"-x", "--execute"}, description = "Backend execution options, profile @|bold,cyan (@default)|@, or @|bold,cyan -|@ to clear.", paramLabel = "PROFILE|OPTS")
  String execute;

  @Option(names = "--include", split = ",", description = "Include path specifications (comma-separated list), or @|bold,cyan -|@ to clear.", paramLabel = "PATTERN")
  List<String> include;

  @Option(names = "--include-ext", split = ",", description = "Include file extensions (comma-separated list), or @|bold,cyan -|@ to clear.", paramLabel = "EXT")
  List<String> includeExts;

  @Option(names = "--exclude", split = ",", description = "Exclude path specifications (comma-separated list), or @|bold,cyan -|@ to clear.", paramLabel = "PATTERN")
  List<String> exclude;

  @Option(names = "--exclude-ext", split = ",", description = "Exclude file extensions (comma-separated list), or @|bold,cyan -|@ to clear.", paramLabel = "EXT")
  List<String> excludeExts;

  @Option(names = "-m", description = "Shorthand for --execution manual (exclude the task from the mass runs; run it by its tag only).")
  boolean manualExecution;

  @Option(names = "--execution", description = "Mass-run participation: @|bold,cyan manual|@ (run it by its tag only) or @|bold,cyan automatic|@ (include in the mass runs).", paramLabel = "MODE")
  String execution;

  @Override
  public CommonOptions commonOptions() {
    return options;
  }

  @Override
  public Integer call() {
    PrintWriter out = spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
    CommonOptions opts = CliUtils.resolveOptions(spec, options);

    // The filter option pairs honor the global '-' clear marker: '-' in either half
    // wipes the specifications; the marker combined with the real patterns of its
    // pair (across the repeated occurrences too) is rejected
    boolean includeCleared = CliUtils.isCleared(include) || CliUtils.isCleared(includeExts);
    boolean includeSet = (include != null && !CliUtils.isCleared(include)) || (includeExts != null && !CliUtils.isCleared(includeExts));
    if (CliUtils.mixesClearMarker(include) || CliUtils.mixesClearMarker(includeExts) || (includeCleared && includeSet)) {
      throw new BitferryError("Cannot combine '-' (clear) with the include patterns");
    }
    boolean excludeCleared = CliUtils.isCleared(exclude) || CliUtils.isCleared(excludeExts);
    boolean excludeSet = (exclude != null && !CliUtils.isCleared(exclude)) || (excludeExts != null && !CliUtils.isCleared(excludeExts));
    if (CliUtils.mixesClearMarker(exclude) || CliUtils.mixesClearMarker(excludeExts) || (excludeCleared && excludeSet)) {
      throw new BitferryError("Cannot combine '-' (clear) with the exclude patterns");
    }

    // The mass-run participation is validated upfront (the bogus modes fail before any probing):
    // the shorthand and the explicit forms of the same setting are mutually exclusive
    if (manualExecution && execution != null) throw new BitferryError("Execution mode specified twice: use either -m or --execution");
    Boolean manual = manualExecution ? Boolean.TRUE : CliUtils.resolveExecution(execution);
    boolean hasExecution = manual != null;

    boolean hasForget = forget != null;
    boolean hasCheck = check != null;
    boolean hasPrune = prune != null;
    boolean hasServe = serve != null;
    boolean hasBackupTask = backupTask != null;
    boolean hasSnapshot = snapshot != null;
    boolean hasInclude = includeCleared || includeSet;
    boolean hasExclude = excludeCleared || excludeSet;
    boolean hasExecute = execute != null;
    boolean hasType = type != null;
    boolean hasSource = source != null;
    boolean hasDestination = destination != null;
    boolean hasManual = hasExecution;

    Boolean targetKeyring = CliUtils.resolveVaultMigration(vault, bitferryVault, keyring);
    boolean hasVault = targetKeyring != null;

    if (!password && !hasVault && !hasForget && !hasCheck && !hasPrune && !hasServe && !hasBackupTask && !hasSnapshot && !hasInclude && !hasExclude && !hasExecute && !hasType && !hasSource && !hasDestination && !hasManual) {
      throw new BitferryError("No modifications specified for task " + tag);
    }

    Manager m = CliUtils.restoreManager(spec, opts);
    boolean incomplete = CliUtils.noteLoadErrors(spec, m);
    List<Task> selected = m.selectLiveTasks(List.of(tag));
    Task task = selected.get(0);

    // The option applicability guards run BEFORE the morph (and any other mutation):
    // the morph is destructive (an equalize task loses its bisync baseline on disk),
    // so a rejected option after it would leave the half-applied morph behind - the
    // guards' outcomes are identical pre- and post-morph (the morph never leaves the
    // rclone family, and the backup tasks reject the morph itself)
    if (hasForget || hasPrune || hasServe) {
      if (!task.supportsRetentionPolicy()) {
        throw new BitferryError("Forget, prune, and serve options are only applicable to backup tasks");
      }
    }

    if (hasCheck && !task.supportsCheckService()) {
      throw new BitferryError("Check options are only applicable to restic tasks");
    }

    if (hasBackupTask && !(task instanceof Restore)) {
      throw new BitferryError("Backup task scope is only applicable to restore tasks");
    }

    if (hasSnapshot && !(task instanceof Restore)) {
      throw new BitferryError("Snapshot ID is only applicable to restore tasks");
    }

    // The include filters are rejected upfront (before any mutation): the capability
    // is structural (the [IncludeFilters] mixin on the rclone family and the restore
    // tasks), so the filter-less operations (the backup ones - restic backup filters
    // by exclusion only) carry neither the state nor the accessors. The clear ('-')
    // is the tolerated no-op there (only the set requests are rejected)
    if (includeSet && !(task instanceof IncludeFilters)) {
      throw new BitferryError("Include filters are not applicable to backup tasks (restic backup filters by exclusion only)");
    }

    if (task instanceof Restore restore) {
      Restore.validateFilters(
        includeCleared ? List.of() : includeSet ? CliUtils.parsePatterns(include, includeExts) : restore.include(),
        excludeCleared ? List.of() : excludeSet ? CliUtils.parsePatterns(exclude, excludeExts) : restore.exclude());
    }

    if (hasVault && !task.usesVault()) {
      throw new BitferryError("Vault storage migration is only applicable to encrypted or credential-bearing tasks");
    }

    // The structural restic check (not the polymorphic predicate): the rotation
    // support is the restic backend's property, so the passwd call below can never
    // face a non-restic task
    if (password && !(task instanceof Restic)) {
      throw new BitferryError("Password update is only applicable to restic tasks (rclone crypt encryption is immutable on existing tasks)");
    }

    // The value validation of everything applied below runs BEFORE any mutation and
    // before the password prompt: the password rotation is the only step with an
    // effect outside the storages (the repository key changes for good), so it rides
    // last among the mutations, and nothing that can still be rejected may follow it.
    //
    // The execution options are value-checked against the effective (the post-morph)
    // profile route: the morph is irreversible on disk (the equalize baseline
    // deletion), so a failing set after it would strand the half-applied morph with
    // the storage uncommitted
    if (hasExecute) {
      Task.checkProcessOptions(execute, Task.processRouteFor(hasType ? type : task.operation()));
    }

    // The policy profiles are value-checked against the routes of the task being
    // modified (the morph never leaves the rclone family, so the restic routes are
    // the effective ones already)
    if (task instanceof Backup) {
      if (hasForget) Task.checkProfileOption(forget, Backup.FORGET);
      if (hasPrune) Task.checkProfileOption(prune, Backup.PRUNE);
      if (hasServe) Cadence.parse(serve);
    }
    if (hasCheck) {
      Task.checkProfileOption(check, Restic.CHECK);
    }

    // Resolve and validate endpoint changes and keyring availability up front before
    // any destructive morph or baseline cleanup.
    Endpoint nextSource = hasSource ? Endpoints.parse(m, source) : task.source();
    Endpoint nextDestination = hasDestination ? Endpoints.parse(m, destination) : task.destination();
    if (hasSource || hasDestination) {
      task.validateEndpoints(nextSource, nextDestination);
    }
    if (hasVault && targetKeyring && !KeyringVault.INSTANCE.available()) {
      throw new BitferryError("No usable OS keyring on this host - the password storage cannot be migrated");
    }

    // The password is obtained once everything checkable has been checked
    String newPassword = password ? CliUtils.obtainPassword() : null;

    // The snapshot scope re-selection (restore tasks only, guarded upfront): '-'
    // clears the explicit scope (the default derived selection applies at the run
    // time); the explicit tag must name a live backup task (the create-path rule).
    // The resolution does not depend on the rotation below (which rides last): the
    // typed new password takes precedence - a restore task cannot rotate the
    // repository key, so the new password opens the repository already
    String scope = null;
    if (hasBackupTask && !"-".equals(backupTask)) {
      Restore restore = (Restore) task;
      String pwd = newPassword;
      if (pwd == null) {
        try {
          pwd = restore.password();
        } catch (Exception ignored) {}
      }
      scope = Restore.resolveSnapshotTag(m, task.source(), backupTask, pwd);
    }

    if (hasType) {
      task = task.morph(type);
    }

    if (hasSource || hasDestination) {
      task.setEndpoints(nextSource, nextDestination);
    }

    if (hasExecute) {
      task.setProcessOptions(execute);
    }

    // The resolved policies
    task.applyPolicyOptions(forget, check, prune, serve);

    if (hasBackupTask) {
      ((Restore) task).setSnapshotTag(scope);
    }

    if (hasSnapshot) {
      ((Restore) task).setSnapshotId(snapshot);
    }

    // The clear is the tolerated no-op for the capability-less tasks (the upfront
    // guard above has already rejected the set requests)
    if (includeCleared) {
      if (task instanceof IncludeFilters includable) includable.clearInclude();
    } else if (includeSet) {
      ((IncludeFilters) task).setInclude(CliUtils.parsePatterns(include, includeExts));
    }

    if (excludeCleared) {
      task.clearExclude();
    } else if (excludeSet) {
      task.setExclude(CliUtils.parsePatterns(exclude, excludeExts));
    }

    // The mass-run participation marker (the morph carries it over, so the position
    // relative to the morph is immaterial)
    if (hasExecution) {
      task.setManual(manual);
    }

    // The vault migration precedes the rotation: it can still fail (the keyring
    // write), and the rotation that follows stores the new password with the
    // provider holding the token anyway - the migrated-to one
    if (hasVault) {
      task.migrateVault(targetKeyring);
      CliUtils.noteKeyringStorage(spec, task, targetKeyring);
    }

    // The rotation rides last among the mutations: nothing that can still be
    // rejected may leave the repository re-keyed with the new password unpersisted.
    // The invisible co-repository tasks (their volumes are absent) keep the stale
    // token: their runs fail the authentication until re-synced (by the auto-heal
    // upon the next run, or by re-entering the password)
    if (password) {
      List<String> stale = m.passwd((Restic) task, newPassword);
      if (!stale.isEmpty()) {
        spec.commandLine().getErr().println(Ansi.AUTO.string("@|bold,yellow Warning:|@ the co-repository task(s) " + String.join(", ", stale)
          + " were not reachable - their stored passwords were not updated (their volumes are not restored, or the tasks were deleted)."
          + " The unreachable tasks' runs will fail the authentication until the token is re-synced (by the auto-heal upon their next run, or by re-entering the password)"));
      }
    }

    m.commit();
    if (!m.quiet) {
      out.println(Ansi.AUTO.string(m.simulate ? "Simulated changes to task " + task.tag() + " (nothing was written)"
        : "@|green Task " + task.tag() + " modified successfully.|@"));
    }
    return incomplete ? 1 : 0;
  }
}
