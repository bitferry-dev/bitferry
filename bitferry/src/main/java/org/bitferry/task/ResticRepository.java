package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.Endpoint;
import java.io.*;
import java.lang.System.Logger.Level;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;
import java.util.stream.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.core.JacksonException;

/// Restic repository lifecycle operations: conformance probing, structural validation,
/// initialization, destructive wipe, snapshot listing, and lock repair.
final class ResticRepository {

  private static final System.Logger LOG = System.getLogger(ResticRepository.class.getName());
  private static final Set<String> REPO_ENTRIES = Set.of(
    "config", "data", "index", "keys", "locks", "snapshots", ResticRepositoryState.FILENAME
  );
  private static final List<String> REQUIRED_REPO_DIRS = List.of("data", "index", "keys", "snapshots");
  private static final Pattern HEX_SHARD = Pattern.compile("[0-9a-f]{2}");
  private static final Pattern HEX_ID = Pattern.compile("[0-9a-f]{64}");

  private final CommandExecutor commandExecutor;

  ResticRepository(CommandExecutor commandExecutor) {
    this.commandExecutor = commandExecutor;
  }

  /// Perform the backup conformance check: the forced re-initialization skips it, the
  /// fresh repositories defer to the formatting, the existing ones probe the password.
  void conformBackup(Backup backup) {
    if (Boolean.TRUE.equals(backup.formatMode())) {
      return; // --force (wipe and recreate): skip conformance
    }
    String repo = backup.repoEndpoint().processOpts();
    if (!Files.isDirectory(Path.of(repo))) {
      return; // Repo directory absent: skip conformance
    }
    if (!hasRepository(repo)) {
      return; // New repository will be initialized by format()
    }
    probeRepository(backup, repo);
  }

  /// Perform the restore conformance check: the restore tasks refuse the repositories
  /// the provided password does not open.
  void conformRestore(Restore restore) {
    String repo = restore.repoEndpoint().processOpts();
    if (!Files.isDirectory(Path.of(repo))) {
      return; // Repo directory absent: skip conformance
    }
    if (!hasRepository(repo)) {
      throw new BitferryError("Invalid Restic repository at " + repo);
    }
    probeRepository(restore, repo);
  }

  /// Initialize (or wipe and recreate, or attach to) the repository of the backup task.
  void format(Backup backup) {
    Manager manager = backup.manager();
    if (manager.simulate) {
      LOG.log(Level.INFO, () -> "Simulated the Restic repository initialization for task " + backup.tag());
      return;
    }
    String repo = backup.destination().processOpts();
    if (Boolean.TRUE.equals(backup.formatMode())) {
      // The forced re-initialization destroys the snapshots: the destructive wipe is
      // guarded against the two misfires - the co-repository siblings sharing the
      // repository (the wipe would destroy their snapshots along), and the ordinary
      // (non-restic) non-empty directory that happens to sit at the repository path.
      // The --force stays the explicit override for the task's own repository only.
      if (!manager.loadErrors().isEmpty()) {
        throw new BitferryError("Refusing to wipe a repository after incomplete volume discovery");
      }
      Path repoDir = Path.of(repo);
      if (Files.exists(repoDir)) {
        if (!Files.isDirectory(repoDir)) {
          throw new BitferryError("Restic repository path " + repo + " is not a directory");
        }
        Set<String> siblings = new LinkedHashSet<>();
        ResticRepositoryState state = ResticRepositoryState.load(repoDir);
        if (state.isCorruptOrMissing() && Files.exists(repoDir.resolve(ResticRepositoryState.FILENAME))) {
          throw new BitferryError("Refusing to wipe a repository with unreadable maintenance state at " + repo);
        }
        var known = manager.tasks();
        for (String tag : state.tags()) {
          if (!tag.equals(backup.tag()) && !known.containsKey(tag)) siblings.add(tag);
        }
        for (Task t : manager.liveTasks().values()) {
          if (t == backup || !(t instanceof Restic other)) continue;
          try {
            if (Restic.sameRepository(repo, ResticCommands.repoPath(other))) siblings.add(t.tag());
          } catch (BitferryError ignored) {
            // The sibling's volume is absent (its repository membership is unknowable
            // through the endpoints): consult the maintenance state instead - it records
            // the tag of every task that ever touched the repository
            if (state.tags().contains(t.tag())) siblings.add(t.tag());
          }
        }
        if (!siblings.isEmpty()) {
          throw new BitferryError("Refusing to wipe the repository at " + repo + ": the co-repository task(s) "
            + String.join(", ", siblings) + " may share it and lose their snapshots. Check missing volumes and repository ownership first");
        }
        boolean empty;
        try {
          empty = isEmptyDirectory(repoDir);
        } catch (IOException e) {
          throw BitferryError.structured("Cannot inspect the Restic repository directory", e)
            .path("Repository", repo)
            .message("Cannot inspect the Restic repository directory " + repo + ": " + e.getMessage())
            .build();
        }
        if (!empty) {
          String invalid = invalidRepositoryForWipe(repoDir);
          if (invalid != null) {
            throw new BitferryError("Refusing to wipe " + repo + ": " + invalid + "; re-point the task or empty the directory explicitly");
          }
        }
        // The destructive wipe is announced at the warning level: at the normal
        // verbosity only the warnings and errors travel through the logger
        LOG.log(Level.WARNING, () -> "Wiping the existing Restic repository for task " + backup.tag() + " in " + repo + " - all its snapshots are destroyed");
        wipeRepository(repoDir);
      }
    } else if (hasRepository(repo)) {
      probeRepository(backup, repo);
      LOG.log(Level.INFO, () -> "Existing repository opened; attaching implicitly");
      return;
    }
    LOG.log(Level.INFO, () -> "Initializing the Restic repository for task " + backup.tag() + " in " + repo);
    List<String> cmd = new ArrayList<>();
    cmd.add(ResticCommands.resolveExecutable());
    cmd.add("init");
    cmd.add("-r");
    cmd.add(repo);
    cmd.addAll(ResticCommands.commonOptions(manager));

    try {
      ExecutorSupport.echoCommandLine(manager, cmd, null);
      int exitCode = commandExecutor.execute(cmd, null, backup.processEnvironment(), null);
      if (exitCode != 0) {
        throw new BitferryError("Restic repository initialization failure for task " + backup.tag() + " (exit code " + exitCode + ")");
      }
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw BitferryError.structured("Restic repository initialization failed", e)
        .taskTag("Task", backup.tag())
        .path("Repository", repo)
        .message("Restic repository initialization failure for task " + backup.tag() + ": " + e.getMessage())
        .build();
    }
  }

  private void probeRepository(Restic restic, String repo) {
    if (restic.isConformed()) return;
    Manager manager = restic.manager();
    List<String> cmd = new ArrayList<>();
    cmd.add(ResticCommands.resolveExecutable());
    cmd.add("-r");
    cmd.add(repo);
    cmd.add("cat");
    cmd.add("config");
    cmd.addAll(ResticCommands.commonOptions(manager));

    try {
      ExecutorSupport.echoCommandLine(manager, cmd, null);
      List<String> output = new ArrayList<>();
      int exitCode = commandExecutor.execute(cmd, null, restic.processEnvironment(), output::add);
      if (exitCode != 0) {
        // The password rejection keeps its established wording (the frontends
        // recognize it); a missing (exit code 10) or damaged repository is another
        // failure and is reported as one, with the backend's own words
        String report = ResticCommands.lastReport(output);
        throw new BitferryError(ResticCommands.wrongPassword(exitCode, output)
          ? "Restic repository at " + repo + " does not accept the provided password"
          : "Restic repository at " + repo + " could not be opened (restic exit code " + exitCode + ")"
            + (report.isEmpty() ? "" : ": " + report));
      }
      restic.markConformed();
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw BitferryError.structured("Restic repository probe failed", e)
        .taskTag("Task", restic.tag())
        .path("Repository", repo)
        .message("Restic repository probe failure for task " + restic.tag() + ": " + e.getMessage())
        .build();
    }
  }

  static boolean hasRepository(String repo) {
    return Files.isRegularFile(Path.of(repo).resolve("config"));
  }

  /// Verify that a non-empty directory has the structure of a genuine Restic repository
  /// before allowing a destructive wipe. Returns a human-readable refusal reason if the
  /// directory is invalid or ambiguous, or null if it is a verified Restic repository.
  static String invalidRepositoryForWipe(Path repoDir) {
    Path config = repoDir.resolve("config");
    if (!Files.isRegularFile(config, LinkOption.NOFOLLOW_LINKS)) {
      return "it is not a Restic repository (no config file)";
    }
    try {
      if (Files.size(config) == 0) {
        return "its config file is empty";
      }
      try (Stream<Path> entries = Files.list(repoDir)) {
        for (Path entry : entries.toList()) {
          String name = entry.getFileName().toString();
          if (!REPO_ENTRIES.contains(name)) {
            return "it contains unexpected entry '" + name + "'";
          }
        }
      }
      for (String required : REQUIRED_REPO_DIRS) {
        Path sub = repoDir.resolve(required);
        if (!Files.isDirectory(sub, LinkOption.NOFOLLOW_LINKS)) {
          return "it is missing the Restic '" + required + "' directory";
        }
      }
      Path locks = repoDir.resolve("locks");
      if (Files.exists(locks, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(locks, LinkOption.NOFOLLOW_LINKS)) {
        return "its 'locks' entry is not a directory";
      }
      try (Stream<Path> dataEntries = Files.list(repoDir.resolve("data"))) {
        for (Path entry : dataEntries.toList()) {
          String name = entry.getFileName().toString();
          if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) || !HEX_SHARD.matcher(name).matches()) {
            return "its 'data' directory contains unexpected entry '" + name + "'";
          }
        }
      }
      boolean hasKey = false;
      try (Stream<Path> keyEntries = Files.list(repoDir.resolve("keys"))) {
        for (Path entry : keyEntries.toList()) {
          String name = entry.getFileName().toString();
          if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || !HEX_ID.matcher(name).matches()) {
            return "its 'keys' directory contains unexpected entry '" + name + "'";
          }
          hasKey = true;
        }
      }
      if (!hasKey) {
        return "its 'keys' directory contains no key files";
      }
    } catch (IOException e) {
      return "its repository structure could not be verified (" + e.getMessage() + ")";
    }
    return null;
  }

  /// List snapshots in the repository of a restic task.
  List<Snapshot> snapshots(Restic restic) {
    return snapshots(restic.manager(), restic.repoEndpoint(), restic.password());
  }

  /// List snapshots in the specified repository endpoint using the provided password.
  List<Snapshot> snapshots(Manager manager, Endpoint repository, String password) {
    String repo = repository.processOpts();
    if (!Files.isDirectory(Path.of(repo)) || !hasRepository(repo)) {
      return List.of();
    }
    List<String> cmd = new ArrayList<>();
    cmd.add(ResticCommands.resolveExecutable());
    cmd.add("-r");
    cmd.add(repo);
    cmd.add("snapshots");
    cmd.add("--json");
    cmd.addAll(ResticCommands.commonOptions(manager));

    Map<String, String> env = password != null && !password.isEmpty()
      ? Map.of("RESTIC_PASSWORD", password)
      : Map.of();

    try {
      ExecutorSupport.echoCommandLine(manager, cmd, null);
      CommandExecutor.Result captured = commandExecutor.capture(cmd, null, env);
      if (captured.exitCode() != 0) {
        List<String> diagnostics = ResticCommands.diagnosticLines(captured);
        // A wrong password is reported as one (the restore-scope validation and the
        // GUI show its real cause); anything else names the exit code and the report
        if (ResticCommands.wrongPassword(captured.exitCode(), diagnostics)) {
          throw new BitferryError("Restic repository at " + repo + " does not accept the provided password");
        }
        String report = ResticCommands.lastReport(diagnostics);
        throw new BitferryError("Failed to list snapshots for the Restic repository at " + repo
          + " (restic exit code " + captured.exitCode() + ")" + (report.isEmpty() ? "" : ": " + report));
      }
      if (!captured.stderr().isBlank()) {
        LOG.log(Level.WARNING, () -> "Restic snapshots warning for " + repo + ": " + ResticCommands.lastReport(ResticCommands.nonEmptyLines(captured.stderr())));
      }
      String json = captured.stdout().trim();
      if (json.isEmpty()) return List.of();
      JsonNode root = Storage.mapper().readTree(json);
      if (!root.isArray()) {
        throw new BitferryError("Failed to read snapshots from the Restic repository at " + repo + ": expected a JSON array");
      }
      List<Snapshot> result = new ArrayList<>();
      for (JsonNode node : root) {
        String id = node.path("id").asString("");
        String shortId = node.path("short_id").asString("");
        String time = node.path("time").asString("");
        String hostname = node.path("hostname").asString("");
        String username = node.path("username").asString("");
        List<String> paths = new ArrayList<>();
        node.path("paths").forEach(p -> paths.add(p.asString()));
        List<String> tags = new ArrayList<>();
        node.path("tags").forEach(t -> tags.add(t.asString()));
        result.add(new Snapshot(id, shortId, time, paths, hostname, username, tags));
      }
      return result;
    } catch (IOException | InterruptedException | JacksonException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw BitferryError.structured("Failed to read snapshots from the Restic repository", e)
        .path("Repository", repo)
        .message("Failed to read snapshots from the Restic repository at " + repo + ": " + e.getMessage())
        .build();
    }
  }

  /// Remove the repository locks (the restic unlock repair operation). The stale-only
  /// form (the default) drops the locks restic considers stale, the explicit
  /// remove-all variant drops every lock including the ones of the possibly running
  /// clients (the destructive repair for the foreign-host locks restic never
  /// auto-classifies as stale). The dry-run form (and the simulation mode) only
  /// list the locks that would be removed.
  boolean unlock(Restic restic, boolean removeAll, boolean dryRun, Consumer<String> output) {
    Manager manager = restic.manager();
    String repo = restic.repoEndpoint().processOpts();
    List<String> cmd = new ArrayList<>();
    cmd.add(ResticCommands.resolveExecutable());
    if (manager.simulate || dryRun) {
      cmd.add("list");
      cmd.add("locks");
      cmd.add("--no-lock");
    } else {
      cmd.add("unlock");
      if (removeAll) {
        cmd.add("--remove-all");
      }
    }
    cmd.addAll(ResticCommands.commonOptions(manager));
    cmd.add("-r");
    cmd.add(repo);
    // The password rides the environment like every restic invocation: unlock may
    // not need it (it operates on the locks directory), and a host requiring it
    // still resolves - passing it is unconditionally harmless
    return ExecutorSupport.execute(commandExecutor, manager, cmd, null, restic.processEnvironment(), restic.tag(), output).ok();
  }

  /// Rebuild Bitferry's maintenance state file (`.bitferry.json`) from live intact tasks
  /// sharing this repository. Dry-run and simulation inspect and report without writing.
  boolean repairState(Restic restic, boolean dryRun, Consumer<String> output) {
    Manager manager = restic.manager();
    boolean simulated = dryRun || manager.simulate;
    String repo = ResticCommands.repoPath(restic);
    Path repoDir = Path.of(repo);
    if (!Files.isDirectory(repoDir) || !hasRepository(repo)) {
      String msg = "Invalid Restic repository at " + repo;
      if (output != null) output.accept(msg);
      return false;
    }
    List<String> coTags = new ArrayList<>();
    for (Task t : manager.liveTasks().values()) {
      if (t.isIntact() && t instanceof Restic other && Restic.sameRepository(repo, ResticCommands.repoPath(other))) {
        coTags.add(other.tag());
      }
    }
    ResticRepositoryState state = ResticRepositoryState.load(repoDir);
    boolean corrupt = state.isCorruptOrMissing() && Files.exists(repoDir.resolve(ResticRepositoryState.FILENAME));
    boolean changed = state.normalize(coTags);
    if (simulated) {
      if (output != null) {
        output.accept((corrupt ? "Maintenance state file is unreadable/corrupt; " : "")
          + "Would rebuild " + repoDir.resolve(ResticRepositoryState.FILENAME)
          + " with task(s): " + (coTags.isEmpty() ? "(none)" : String.join(", ", coTags))
          + " (simulated - nothing was written)");
      }
      return true;
    }
    if (changed || corrupt || !Files.exists(repoDir.resolve(ResticRepositoryState.FILENAME))) {
      state.save(repoDir);
      if (output != null) {
        output.accept("Rebuilt repository maintenance state " + repoDir.resolve(ResticRepositoryState.FILENAME)
          + " for task(s): " + (coTags.isEmpty() ? "(none)" : String.join(", ", coTags)));
      }
    } else if (output != null) {
      output.accept("Repository maintenance state " + repoDir.resolve(ResticRepositoryState.FILENAME) + " is already up-to-date");
    }
    return true;
  }

  /// Rebuild the Restic repository index (`restic repair index`). Because `restic repair index`
  /// offers no dry-run flag, dry-run/simulation executes a read-only `restic check` preview.
  boolean repairIndex(Restic restic, ResticCredentials credentials, boolean dryRun, Consumer<String> output) {
    Manager manager = restic.manager();
    boolean simulated = dryRun || manager.simulate;
    String repo = ResticCommands.repoPath(restic);
    List<String> cmd = new ArrayList<>();
    cmd.add(ResticCommands.resolveExecutable());
    if (simulated) {
      cmd.add("check");
      if (output != null) {
        output.accept("Dry run / simulation: verifying repository structure with 'restic check'; 'restic repair index' runs when executed for real");
      }
    } else {
      cmd.add("repair");
      cmd.add("index");
    }
    cmd.addAll(ResticCommands.commonOptions(manager));
    cmd.add("-r");
    cmd.add(repo);
    return executeAuthenticatedRepair(restic, credentials, repo, cmd, output);
  }

  /// Run a read-only automated health check across credentials, maintenance state,
  /// repository locks, and repository integrity. Never prompts for a password if
  /// the stored or co-repository sibling password already opens the repository.
  Repair.HealthReport checkHealth(Restic restic, ResticCredentials credentials, Consumer<String> output) {
    Manager manager = restic.manager();
    List<Repair.HealthCheck> checks = new ArrayList<>();
    List<Repair.Operation> autoFixes = new ArrayList<>();
    Repair.Operation promptFix = null;
    List<Repair.Operation> destructiveFixes = new ArrayList<>(List.of(Repair.UNLOCK_ALL, Repair.REPAIR_SNAPSHOTS));

    if (!restic.isIntact()) {
      checks.add(new Repair.HealthCheck("Endpoints", false, "One or more task volumes are offline", null));
      return new Repair.HealthReport(List.copyOf(checks), List.of(), null, List.of());
    }
    if (restic.isSimulatedPending()) {
      checks.add(new Repair.HealthCheck("Repository", true, "Pending creation in simulation mode", null));
      return new Repair.HealthReport(List.copyOf(checks), List.of(), null, List.of());
    }

    String repo = ResticCommands.repoPath(restic);
    Path repoDir = Path.of(repo);
    if (!Files.isDirectory(repoDir) || !hasRepository(repo)) {
      checks.add(new Repair.HealthCheck("Repository", false, "No Restic repository found at " + repo, null));
      return new Repair.HealthReport(List.copyOf(checks), List.of(), null, List.of());
    }

    // 1. Credentials check (stored password or co-repository sibling)
    String workingPassword = null;
    if (credentials.isStoredPasswordValid(restic)) {
      workingPassword = restic.password();
      checks.add(new Repair.HealthCheck("Credentials", true, "Repository password verified", null));
    } else {
      String siblingTag = credentials.findWorkingSiblingTag(restic);
      if (siblingTag != null) {
        workingPassword = credentials.findWorkingSiblingPassword(restic);
        checks.add(new Repair.HealthCheck("Credentials", false,
          "Password is missing or stale; can recover automatically from task " + siblingTag,
          Repair.RESTORE_RESTIC_CREDENTIALS));
        autoFixes.add(Repair.RESTORE_RESTIC_CREDENTIALS);
      } else {
        checks.add(new Repair.HealthCheck("Credentials", false,
          "Stored repository password is missing or rejected by " + repo,
          Repair.RESTORE_RESTIC_CREDENTIALS));
        promptFix = Repair.RESTORE_RESTIC_CREDENTIALS;
      }
    }

    // 2. Maintenance state check (.bitferry.json)
    Path stateFile = repoDir.resolve(ResticRepositoryState.FILENAME);
    if (Files.exists(stateFile) && ResticRepositoryState.load(repoDir).isCorruptOrMissing()) {
      checks.add(new Repair.HealthCheck("Maintenance state", false,
        "Maintenance state file (" + ResticRepositoryState.FILENAME + ") is unreadable", Repair.REPAIR_STATE));
      autoFixes.add(Repair.REPAIR_STATE);
    } else {
      checks.add(new Repair.HealthCheck("Maintenance state", true, "Maintenance state is healthy", null));
    }

    // 3. Repository locks check (read-only via list locks --no-lock)
    boolean hasLocks = false;
    Map<String, String> lockEnv = workingPassword != null ? Map.of("RESTIC_PASSWORD", workingPassword) : Map.of();
    try {
      List<String> lockCmd = new ArrayList<>();
      lockCmd.add(ResticCommands.resolveExecutable());
      lockCmd.add("list");
      lockCmd.add("locks");
      lockCmd.add("--no-lock");
      lockCmd.addAll(ResticCommands.commonOptions(manager));
      lockCmd.add("-r");
      lockCmd.add(repo);
      CommandExecutor.Result lockResult = commandExecutor.capture(lockCmd, null, lockEnv);
      if (lockResult.exitCode() == 0) {
        hasLocks = !ResticCommands.nonEmptyLines(lockResult.stdout()).isEmpty();
        if (hasLocks) {
          checks.add(new Repair.HealthCheck("Locks", false,
            "Active or stale lock(s) present in repository", Repair.UNLOCK_STALE));
          autoFixes.add(Repair.UNLOCK_STALE);
        } else {
          checks.add(new Repair.HealthCheck("Locks", true, "No repository locks", null));
        }
      }
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
    }

    // 4. Integrity check (when a working password is available)
    if (workingPassword != null) {
      try {
        List<String> checkCmd = new ArrayList<>();
        checkCmd.add(ResticCommands.resolveExecutable());
        checkCmd.add("check");
        checkCmd.addAll(ResticCommands.commonOptions(manager));
        checkCmd.add("-r");
        checkCmd.add(repo);
        CommandExecutor.Result checkResult = commandExecutor.capture(checkCmd, null, Map.of("RESTIC_PASSWORD", workingPassword));
        if (checkResult.exitCode() == 0) {
          checks.add(new Repair.HealthCheck("Repository integrity", true, "Repository structure and index verified", null));
        } else {
          List<String> diags = ResticCommands.diagnosticLines(checkResult);
          String lower = String.join("\n", diags).toLowerCase(Locale.ROOT);
          boolean lockFailure = lower.contains("already locked") || lower.contains("unable to create lock");
          if (lockFailure) {
            if (!hasLocks) {
              checks.add(new Repair.HealthCheck("Locks", false,
                "Repository is locked; stale lock cleanup recommended", Repair.UNLOCK_STALE));
              autoFixes.add(Repair.UNLOCK_STALE);
            }
          } else {
            String summary = ResticCommands.lastReport(diags);
            checks.add(new Repair.HealthCheck("Repository integrity", false,
              "Repository check failed" + (summary.isEmpty() ? "" : ": " + summary), Repair.REPAIR_INDEX));
            autoFixes.add(Repair.REPAIR_INDEX);
          }
        }
      } catch (IOException | InterruptedException e) {
        if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      }
    }

    if (output != null) {
      for (Repair.HealthCheck check : checks) {
        output.accept((check.healthy() ? "✓ " : "! ") + check.area() + ": " + check.summary());
      }
    }
    return new Repair.HealthReport(List.copyOf(checks), List.copyOf(autoFixes), promptFix, List.copyOf(destructiveFixes));
  }

  /// Scan and repair broken Restic snapshots (`restic repair snapshots`), using Restic's
  /// native `--dry-run` in preview and simulation modes.
  boolean repairSnapshots(Restic restic, ResticCredentials credentials, boolean dryRun, Consumer<String> output) {
    Manager manager = restic.manager();
    boolean simulated = dryRun || manager.simulate;
    String repo = ResticCommands.repoPath(restic);
    List<String> cmd = new ArrayList<>();
    cmd.add(ResticCommands.resolveExecutable());
    cmd.add("repair");
    cmd.add("snapshots");
    if (simulated) {
      cmd.add("--dry-run");
    }
    cmd.addAll(ResticCommands.commonOptions(manager));
    cmd.add("-r");
    cmd.add(repo);
    return executeAuthenticatedRepair(restic, credentials, repo, cmd, output);
  }

  private boolean executeAuthenticatedRepair(Restic restic, ResticCredentials credentials, String repo,
                                             List<String> cmd, Consumer<String> output) {
    Manager manager = restic.manager();
    Map<String, String> env;
    try {
      env = restic.processEnvironment();
    } catch (BitferryError e) {
      if (!credentials.healStaleToken(restic, repo)) {
        if (output != null) output.accept(e.getMessage());
        return false;
      }
      env = restic.processEnvironment();
    }
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, null, env, restic.tag(), output);
    if (!outcome.ok() && credentials.healStaleToken(restic, repo)) {
      if (output != null) output.accept("Retrying repair after restoring token from sibling task");
      outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, null, restic.processEnvironment(), restic.tag(), output);
    }
    return outcome.ok();
  }

  // Whether the directory carries no entries at all (the ordinary-directory
  // misfire guard of the wipe)
  private static boolean isEmptyDirectory(Path directory) throws IOException {
    try (Stream<Path> entries = Files.list(directory)) {
      return entries.findAny().isEmpty();
    }
  }

  // Remove the repository subdirectories upon the forced re-initialization. Any wipe
  // failure aborts the caller: `restic init` over the partially wiped repository would
  // layer the new repository config over the orphaned data of the old one.
  private void wipeRepository(Path repo) {
    List<String> failures = new ArrayList<>();
    // The maintenance state file travels with the wipe too: the stale cadence
    // entries over the freshly recreated repository would trigger an immediate
    // spurious service
    for (String sub : List.of("config", "data", "index", "keys", "locks", "snapshots",
      ResticRepositoryState.FILENAME)) {
      Path subDir = repo.resolve(sub);
      if (Files.exists(subDir)) {
        try (Stream<Path> stream = Files.walk(subDir)) {
          for (Path entry : stream.sorted(Comparator.reverseOrder()).toList()) {
            try {
              Files.deleteIfExists(entry);
            } catch (IOException e) {
              failures.add(entry + ": " + e.getMessage());
            }
          }
        } catch (IOException e) {
          failures.add(subDir + ": " + e.getMessage());
        }
      }
    }
    if (!failures.isEmpty()) {
      throw new BitferryError("Failed to wipe Restic repository " + repo + ": " + String.join("; ", failures));
    }
  }
}
