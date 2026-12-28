package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.Endpoint;
import tools.jackson.databind.JsonNode;
import java.io.*;
import java.lang.System.Logger.Level;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

/// Restic backend executor: builds the restic invocations for the restic-backed tasks
/// (the repository backup with the optional integrity checking and retention policy,
/// the snapshot restore) and the repository initialization upon the task creation,
/// spawning restic with the repository password environment.
final class ResticExecutor {

  private static final System.Logger LOG = System.getLogger(ResticExecutor.class.getName());

  private final CommandExecutor commandExecutor;

  ResticExecutor(CommandExecutor commandExecutor) {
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
            if (Restic.sameRepository(repo, repoPath(other))) siblings.add(t.tag());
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
    cmd.add(resolveExecutable());
    cmd.add("init");
    cmd.add("-r");
    cmd.add(repo);
    cmd.addAll(commonOptions(manager));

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
    cmd.add(resolveExecutable());
    cmd.add("-r");
    cmd.add(repo);
    cmd.add("cat");
    cmd.add("config");
    cmd.addAll(commonOptions(manager));

    try {
      ExecutorSupport.echoCommandLine(manager, cmd, null);
      List<String> output = new ArrayList<>();
      int exitCode = commandExecutor.execute(cmd, null, restic.processEnvironment(), output::add);
      if (exitCode != 0) {
        // The password rejection keeps its established wording (the frontends
        // recognize it); a missing (exit code 10) or damaged repository is another
        // failure and is reported as one, with the backend's own words
        String report = lastReport(output);
        throw new BitferryError(wrongPassword(exitCode, output)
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

  private static final Set<String> REPO_ENTRIES = Set.of(
    "config", "data", "index", "keys", "locks", "snapshots", ResticRepositoryState.FILENAME
  );
  private static final List<String> REQUIRED_REPO_DIRS = List.of("data", "index", "keys", "snapshots");
  private static final java.util.regex.Pattern HEX_SHARD = java.util.regex.Pattern.compile("[0-9a-f]{2}");
  private static final java.util.regex.Pattern HEX_ID = java.util.regex.Pattern.compile("[0-9a-f]{64}");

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

  /// Split text into non-empty lines, returning an empty list for null or blank input.
  private static List<String> nonEmptyLines(String text) {
    if (text == null || text.isBlank()) return List.of();
    return text.lines().filter(l -> !l.isBlank()).toList();
  }

  /// Combine diagnostic stderr and stdout lines for error classification and reporting.
  private static List<String> diagnosticLines(CommandExecutor.Result result) {
    List<String> lines = new ArrayList<>();
    lines.addAll(nonEmptyLines(result.stderr()));
    lines.addAll(nonEmptyLines(result.stdout()));
    return lines;
  }

  /// Whether a non-zero restic exit means the repository rejected the password: the
  /// dedicated exit code (12 on the current restic versions) or the password complaint
  /// in the backend output (the older versions exit with the plain 1).
  private static boolean wrongPassword(int exitCode, List<String> output) {
    if (exitCode == 12) return true;
    for (String line : output) {
      String l = AnsiFormat.strip(line).toLowerCase(java.util.Locale.ROOT);
      if (l.contains("wrong password") || l.contains("no key found")) return true;
    }
    return false;
  }

  /// The backend's own last word on the failure (the leading "Fatal: " dropped; the
  /// message of a JSON error line), or an empty string when it said nothing.
  private static String lastReport(List<String> output) {
    for (int i = output.size() - 1; i >= 0; i--) {
      String line = AnsiFormat.strip(output.get(i)).trim();
      if (line.isEmpty()) continue;
      if (line.startsWith("{")) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"message\":\"([^\"]*)\"").matcher(line);
        if (m.find()) return m.group(1).replaceFirst("(?i)^Fatal:\\s*", "");
      }
      return line.replaceFirst("(?i)^Fatal:\\s*", "");
    }
    return "";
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
    cmd.add(resolveExecutable());
    cmd.add("-r");
    cmd.add(repo);
    cmd.add("snapshots");
    cmd.add("--json");
    cmd.addAll(commonOptions(manager));

    Map<String, String> env = password != null && !password.isEmpty()
      ? Map.of("RESTIC_PASSWORD", password)
      : Map.of();

    try {
      ExecutorSupport.echoCommandLine(manager, cmd, null);
      CommandExecutor.Result captured = commandExecutor.capture(cmd, null, env);
      if (captured.exitCode() != 0) {
        List<String> diagnostics = diagnosticLines(captured);
        // A wrong password is reported as one (the restore-scope validation and the
        // GUI show its real cause); anything else names the exit code and the report
        if (wrongPassword(captured.exitCode(), diagnostics)) {
          throw new BitferryError("Restic repository at " + repo + " does not accept the provided password");
        }
        String report = lastReport(diagnostics);
        throw new BitferryError("Failed to list snapshots for the Restic repository at " + repo
          + " (restic exit code " + captured.exitCode() + ")" + (report.isEmpty() ? "" : ": " + report));
      }
      if (!captured.stderr().isBlank()) {
        LOG.log(Level.WARNING, () -> "Restic snapshots warning for " + repo + ": " + lastReport(nonEmptyLines(captured.stderr())));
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
    } catch (IOException | InterruptedException | tools.jackson.core.JacksonException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw BitferryError.structured("Failed to read snapshots from the Restic repository", e)
        .path("Repository", repo)
        .message("Failed to read snapshots from the Restic repository at " + repo + ": " + e.getMessage())
        .build();
    }
  }

  /// Change or update the repository password of a restic task, propagating the new
  /// token to every registered co-repository task. Return the tags of the invisible
  /// co-repository tasks whose stored tokens could NOT be updated: the maintenance
  /// state records the tag of every task that ever touched the repository, so the
  /// recorded tags missing from the registry are the siblings (their hosting volumes
  /// are absent) left holding the stale token - their runs fail the authentication
  /// until the token is re-synced (by the auto-heal or by re-entering the password).
  List<String> passwd(Restic restic, String newPassword) {
    if (newPassword == null || newPassword.isEmpty()) {
      throw new BitferryError("New password must be specified");
    }
    String repo = repoPath(restic);
    Path repoDir = Path.of(repo);
    if (!Files.isDirectory(repoDir) || !hasRepository(repo)) {
      throw new BitferryError("Invalid Restic repository at " + repo);
    }
    Manager manager = restic.manager();
    if (manager.simulate) {
      LOG.log(Level.INFO, () -> "Simulated password change for task " + restic.tag());
      return List.of();
    }
    String oldKey = null;
    boolean alreadyMatches = testPassword(manager, repo, newPassword);
    if (!alreadyMatches) {
      if (!restic.mayRotateRepositoryKey()) {
        throw new BitferryError("Restic repository at " + repo + " does not accept the provided password (key rotation is only permitted through backup tasks)");
      }
      boolean currentValid = testPassword(manager, repo, restic.password());
      if (!currentValid) {
        throw new BitferryError("Current stored password for task " + restic.tag() + " is not accepted by the Restic repository at " + repo);
      }
      oldKey = currentKey(repo, restic.password());
      addKey(manager, repo, restic.password(), newPassword);
    }
    List<String> registered;
    try {
      registered = updateTokens(restic, repo, newPassword);
      // A partial save can leave either token on disk. Keep both keys usable
      // until every participating volume has reported a successful commit.
      if (oldKey != null) manager.commit();
    } catch (RuntimeException e) {
      if (oldKey == null) throw e;
      throw new BitferryError("Password change incomplete. Both keys remain valid. Verify the saved credentials before retiring old key "
        + oldKey + ". " + e.getMessage(), e);
    }
    if (oldKey != null) {
      try {
        keyCommand(repo, newPassword, "remove", oldKey);
      } catch (RuntimeException e) {
        throw new BitferryError("New password saved. Could not retire old Restic key " + oldKey + ". " + e.getMessage(), e);
      }
    }
    return updateRepositoryState(restic, repoDir, registered);
  }

  private List<String> updateTokens(Restic restic, String repo, String newPassword) {
    Manager manager = restic.manager();
    restic.updatePassword(newPassword);

    List<String> registered = new ArrayList<>();
    registered.add(restic.tag());
    // The live co-repository tasks only: the deletion tombstones are invisible for
    // all the operations, so they must not receive the token (nor participate in
    // the co-repository discovery below)
    for (Task t : manager.liveTasks().values()) {
      if (t != restic && t.isIntact() && t instanceof Restic otherRestic) {
        if (Restic.sameRepository(repo, repoPath(otherRestic))) {
          otherRestic.updatePassword(newPassword);
          registered.add(otherRestic.tag());
        }
      }
    }

    return registered;
  }

  private List<String> updateRepositoryState(Restic restic, Path repoDir, List<String> registered) {
    Manager manager = restic.manager();
    String repo = repoDir.toString();
    // The invisible co-repository tasks: the state tags not registered in this session.
    // The tasks deleted in this session are witnessed by their tombstones - their tags
    // can never be used again, so their maintenance entries are dropped from the state
    // instead of being reported stale forever (a deleted task holds no token anymore)
    List<String> dropped = new ArrayList<>();
    for (Task t : manager.tasks().values()) {
      if (!(t.isDeleted() && t instanceof Restic other) || t == restic) continue;
      try {
        if (!Restic.sameRepository(repo, repoPath(other))) continue;
      } catch (BitferryError e) {
        // The tombstone's endpoints cannot be resolved (the hosting volume is absent),
        // but the deletion is witnessed all the same: the tag is never reused, so the
        // entry is dropped regardless of the unknowable repository membership
      }
      dropped.add(t.tag());
    }
    ResticRepositoryState state = ResticRepositoryState.load(repoDir);
    boolean changed = state.normalize(registered) | state.drop(dropped);
    if (changed) state.save(repoDir);
    // The stale remainder: the state file is per-repository, so every recorded tag
    // (this session's invisible siblings and the other-host tasks alike) genuinely
    // shared this repository and holds the stale token now - all of them are the
    // actionable warnings (the deleted tasks were dropped above)
    List<String> stale = state.tags().stream()
      .filter(tag -> !registered.contains(tag))
      .toList();
    if (!stale.isEmpty()) {
      LOG.log(Level.WARNING, () -> "The stored passwords of the Restic co-repository task(s) " + String.join(", ", stale)
        + " could not be updated (the volumes holding them are not attached at the moment); their next runs re-sync the stored password from a sibling task automatically, or it can be re-entered");
    }
    return stale;
  }

  /// Re-sync the stored repository token of a task when it went stale: the repository
  /// password may have been rotated by a co-repository task while this task's volume
  /// was absent. The adoption is conservative: the task's own password must fail the
  /// repository first, and another registered co-repository task's password must
  /// verifiably open it. Return true when the token was replaced (the caller retries
  /// the failed invocation).
  private boolean healStaleToken(Restic task, String repo) {
    Manager manager = task.manager();
    if (manager.simulate) return false;
    String own;
    try {
      own = task.password();
    } catch (BitferryError e) {
      return false; // No token at all: the adoption cannot diagnose, let the failure stand
    }
    if (testPassword(manager, repo, own)) {
      return false; // The own token opens the repository: the failure is not an authentication one
    }
    // The live tasks only: the deletion tombstones are invisible for all the
    // operations and must not donate their tokens
    for (Task t : manager.liveTasks().values()) {
      if (t == task || !(t.isIntact() && t instanceof Restic sibling)) continue;
      if (!Restic.sameRepository(repo, repoPath(sibling))) continue;
      String candidate;
      try {
        candidate = sibling.password();
      } catch (BitferryError e) {
        continue; // The sibling holds no token: skip it
      }
      if (testPassword(manager, repo, candidate)) {
        task.updatePassword(candidate);
        LOG.log(Level.WARNING, () -> "Task " + task.tag() + " stored a stale Restic repository password (rotated by the Restic co-repository task "
          + sibling.tag() + "); the token was re-synced automatically");
        return true;
      }
    }
    return false;
  }

  private boolean testPassword(Manager manager, String repo, String password) {
    List<String> cmd = new ArrayList<>();
    cmd.add(resolveExecutable());
    cmd.add("-r");
    cmd.add(repo);
    cmd.add("cat");
    cmd.add("config");
    cmd.addAll(commonOptions(manager));
    try {
      ExecutorSupport.echoCommandLine(manager, cmd, null);
      List<String> output = new ArrayList<>();
      int exitCode = commandExecutor.execute(cmd, null, Map.of("RESTIC_PASSWORD", password), output::add);
      return exitCode == 0;
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return false;
    }
  }

  private String currentKey(String repo, String password) {
    String json = keyCommand(repo, password, "list", "--json").trim();
    JsonNode root;
    try {
      root = Storage.mapper().readTree(json);
    } catch (RuntimeException e) {
      throw new BitferryError("Failed to parse Restic key list for " + repo + ": " + e.getMessage(), e);
    }
    if (!root.isArray()) {
      throw new BitferryError("Failed to parse Restic key list for " + repo + ": expected a JSON array");
    }
    for (JsonNode key : root) {
      String id = key.path("id").asString("");
      if (key.path("current").asBoolean(false) && id.matches("[0-9a-f]{64}")) return id;
    }
    throw new BitferryError("Cannot identify the current Restic key at " + repo);
  }

  private String keyCommand(String repo, String password, String action, String argument) {
    var cmd = List.of(resolveExecutable(), "key", action, argument, "-r", repo);
    try {
      CommandExecutor.Result result = commandExecutor.capture(cmd, null, Map.of("RESTIC_PASSWORD", password));
      if (result.exitCode() != 0) {
        throw new BitferryError("Restic key " + action + " failed (exit " + result.exitCode() + "): " + lastReport(diagnosticLines(result)));
      }
      if (!result.stderr().isBlank()) {
        LOG.log(Level.WARNING, () -> "Restic key " + action + " warning for " + repo + ": " + lastReport(nonEmptyLines(result.stderr())));
      }
      return result.stdout();
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BitferryError("Restic key " + action + " failed", e);
    }
  }

  private void addKey(Manager manager, String repo, String oldPassword, String newPassword) {
    Path tempFile = null;
    try {
      // The owner-only mode rides the creation call on the POSIX file systems: no
      // window exists between the creation and the restriction (the plain form +
      // restrictToOwner covers the non-POSIX platforms)
      try {
        tempFile = Files.createTempFile("bitferry-pw-", ".tmp",
          PosixFilePermissions.asFileAttribute(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)));
      } catch (UnsupportedOperationException e) {
        tempFile = Files.createTempFile("bitferry-pw-", ".tmp");
        restrictToOwner(tempFile);
      }
      Files.writeString(tempFile, newPassword);
      // The crash-resistant cleanup fallback: a graceful exit removes the file even
      // when the rotation aborted before reaching the finally block
      tempFile.toFile().deleteOnExit();

      List<String> cmd = new ArrayList<>();
      cmd.add(resolveExecutable());
      cmd.add("key");
      cmd.add("add");
      cmd.add("-r");
      cmd.add(repo);
      cmd.add("--new-password-file");
      cmd.add(tempFile.toString());
      cmd.addAll(commonOptions(manager));

      ExecutorSupport.echoCommandLine(manager, cmd, null);
      List<String> output = new ArrayList<>();
      int exitCode = commandExecutor.execute(cmd, null, Map.of("RESTIC_PASSWORD", oldPassword), output::add);
      if (exitCode != 0) {
        throw new BitferryError("Restic key add failed (exit code " + exitCode + "): " + String.join("\n", output));
      }
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw BitferryError.structured("Failed to change the Restic repository password", e)
        .message("Failed to change the Restic repository password: " + e.getMessage())
        .build();
    } finally {
      if (tempFile != null) {
        final Path leaked = tempFile;
        // The plaintext scrubbing before the unlink: the deletion releases the blocks
        // without erasing their stale contents, and the plain temporary directories
        // (e.g. the Windows %TEMP%) are not memory-backed - the wipe shrinks the
        // recovery window of the old password on the journaled/spinning media.
        // Best-effort: the cleanup must not mask the rotation outcome.
        try {
          // The password files are tiny (<100 bytes): the bound only guards the pathological sizes
          int size = (int) Math.min(Files.size(leaked), 1 << 16);
          if (size > 0) {
            try (FileChannel channel = FileChannel.open(leaked, StandardOpenOption.WRITE)) {
              ByteBuffer zeros = ByteBuffer.allocate(size);
              while (zeros.hasRemaining()) channel.write(zeros);
              channel.force(true);
            }
          }
        } catch (IOException e) {
          LOG.log(Level.DEBUG, () -> "Failed to scrub the temporary password file '" + leaked + "': " + e.getMessage());
        }
        try {
          Files.deleteIfExists(leaked);
        } catch (IOException e) {
          LOG.log(Level.WARNING, () -> "Failed to remove the temporary password file '" + leaked + "' - remove it manually");
        }
      }
    }
  }

  /// Restrict the temporary password file to its owner: the POSIX mode bits where
  /// available, the owner-only ACL on the non-POSIX file systems (Windows). The
  /// plaintext password must never be readable by the other accounts, whatever
  /// the platform's default temporary directory permissions are.
  private static void restrictToOwner(Path file) throws IOException {
    try {
      Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      return;
    } catch (UnsupportedOperationException ignored) {
      // Not a POSIX file system (e.g. Windows): fall through to the ACL handling
    }
    AclFileAttributeView view = Files.getFileAttributeView(file, AclFileAttributeView.class);
    if (view == null) throw new BitferryError("Cannot restrict the temporary password file permissions: no ACL support");
    try {
      UserPrincipal owner = view.getOwner();
      // The single allowed entry: the owner gets the full control; every other
      // account (and the inherited entries) gets nothing
      AclEntry ownerEntry = AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
        .build();
      view.setAcl(List.of(ownerEntry));
    } catch (IOException e) {
      throw BitferryError.structured("Failed to restrict the temporary password file permissions", e)
        .path("File", file)
        .message("Failed to restrict the temporary password file permissions: " + e.getMessage())
        .build();
    }
  }

  private static String repoPath(Restic restic) {
    return restic.repoEndpoint().processOpts();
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
    cmd.add(resolveExecutable());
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
    cmd.addAll(commonOptions(manager));
    cmd.add("-r");
    cmd.add(repo);
    // The password rides the environment like every restic invocation: unlock may
    // not need it (it operates on the locks directory), and a host requiring it
    // still resolves - passing it is unconditionally harmless
    return ExecutorSupport.execute(commandExecutor, manager, cmd, null, restic.processEnvironment(), restic.tag(), output).ok();
  }

  // Remove the repository subdirectories upon the forced re-initialization. Any wipe
  // failure aborts the caller: `restic init` over the partially wiped repository would
  // layer the new repository config over the orphaned data of the old one.
  // Whether the directory carries no entries at all (the ordinary-directory
  // misfire guard of the wipe)
  private static boolean isEmptyDirectory(Path directory) throws IOException {
    try (Stream<Path> entries = Files.list(directory)) {
      return entries.findAny().isEmpty();
    }
  }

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
          for (Path entry : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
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

  List<String> backupCommand(Backup backup) {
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

  List<List<String>> commands(Backup backup) {
    return List.of(ExecutorSupport.displayCommand(backupCommand(backup)));
  }

  List<String> serveCheckCommand(Restic restic) {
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

  List<String> serveForgetCommand(Backup backup) {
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

  List<String> pruneCommand(Backup backup) {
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

  List<List<String>> serveCommands(Backup backup) {
    List<List<String>> cmds = new ArrayList<>();
    cmds.add(ExecutorSupport.displayCommand(serveCheckCommand(backup)));
    List<String> forget = serveForgetCommand(backup);
    if (forget != null) cmds.add(ExecutorSupport.displayCommand(forget));
    cmds.add(ExecutorSupport.displayCommand(pruneCommand(backup)));
    return cmds;
  }

  List<List<String>> serveCommands(Restore restore) {
    return List.of(ExecutorSupport.displayCommand(serveCheckCommand(restore)));
  }

  List<String> restoreCommand(Restore restore) {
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

  List<List<String>> commands(Restore restore) {
    return List.of(ExecutorSupport.displayCommand(restoreCommand(restore)));
  }

  /// The backup tasks sharing this task's repository (per [Restic#sameRepository]),
  /// this task included. The restore tasks do not participate: they hold neither
  /// a cadence nor a retention policy. The live tasks only: the deletion tombstones
  /// are invisible for all the operations and must not receive the service.
  private List<Backup> coRepoTasks(Backup backup) {
    String repo = repoPath(backup);
    List<Backup> sharing = new ArrayList<>();
    for (Task t : backup.manager().liveTasks().values()) {
      if (t.isIntact() && t instanceof Backup other && Restic.sameRepository(repo, repoPath(other))) {
        sharing.add(other);
      }
    }
    return sharing;
  }

  Task.Outcome runBackup(Backup backup, Consumer<String> output) {
    Manager manager = backup.manager();
    String repo = backup.destination().processOpts();
    Path repoDir = Path.of(repo);
    Path cwd = Path.of(backup.source().processOpts());

    // Ensure every co-repository task has an entry in the repository state upon the first touch
    List<Backup> coRepo = coRepoTasks(backup);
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
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, cwd, backup.processEnvironment(), backup.tag(), output, 3);
    if (outcome == Task.Outcome.FAILURE) {
      // The stored token may have gone stale (the password rotated by a co-repository
      // task while this volume was absent): re-sync from a sibling and retry once
      if (!healStaleToken(backup, repo)) return Task.Outcome.FAILURE;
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
    Map<String, String> environment = backup.processEnvironment();

    ExecutorSupport.info(manager, output, () -> "Servicing the Restic repository " + repo);

    // The co-repository tasks: the service applies every sharing task's retention
    // policy (the per-task forget) and resets every sharing task's entry - whichever
    // task triggered the service, no policy starves
    List<Backup> coRepo = coRepoTasks(backup);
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

  /// Execute one repository-authenticated service phase, healing a stale rotated password token
  /// once on the first failing command if Step 1 was skipped or stale.
  private boolean executeServiceStep(Backup backup, String repo, List<String> cmd,
      boolean[] tokenVerified, String phaseName, Consumer<String> output) {
    Manager manager = backup.manager();
    boolean ok = ExecutorSupport.execute(commandExecutor, manager, cmd, null, backup.processEnvironment(), backup.tag(), output).isSuccess();
    if (!ok && !tokenVerified[0] && healStaleToken(backup, repo)) {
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
    Map<String, String> environment = restore.processEnvironment();

    ExecutorSupport.info(manager, output, () -> "Checking the Restic repository " + repo);

    List<String> checkCmd = serveCheckCommand(restore);
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, checkCmd, null, environment, restore.tag(), output);
    if (!outcome.ok() && healStaleToken(restore, repo)) {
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
    Task.Outcome outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, null, restore.processEnvironment(), restore.tag(), output);
    if (!outcome.ok() && healStaleToken(restore, repo)) {
      outcome = ExecutorSupport.execute(commandExecutor, manager, cmd, null, restore.processEnvironment(), restore.tag(), output);
    }
    return outcome;
  }

  private static String resolveExecutable() {
    return ExecutorSupport.resolveExecutable("restic");
  }

  /// The verbosity options shared by every restic invocation. The flags apply to
  /// both execution modes by design (the passthrough terminal and the captured
  /// consumer). No progress option is ever requested: restic's interactive progress
  /// bar self-gates on stderr being a terminal, and the captured mode merges stderr
  /// into the pipe, turning the bar off.
  private static List<String> commonOptions(Manager manager) {
    List<String> opts = new ArrayList<>();
    if (manager.verbose()) opts.add("--verbose");
    if (manager.quiet) opts.add("--quiet");
    return opts;
  }
}
