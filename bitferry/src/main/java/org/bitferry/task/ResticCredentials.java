package org.bitferry.task;

import org.bitferry.*;
import java.io.*;
import java.lang.System.Logger.Level;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import tools.jackson.databind.JsonNode;

/// Restic repository key management, password rotation, stale-token auto-healing, and
/// owner-restricted temporary password file handling.
final class ResticCredentials {

  private static final System.Logger LOG = System.getLogger(ResticCredentials.class.getName());

  private final CommandExecutor commandExecutor;

  ResticCredentials(CommandExecutor commandExecutor) {
    this.commandExecutor = commandExecutor;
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
    String repo = ResticCommands.repoPath(restic);
    Path repoDir = Path.of(repo);
    if (!Files.isDirectory(repoDir) || !ResticRepository.hasRepository(repo)) {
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

  /// Re-sync the stored repository token of a task when it went stale: the repository
  /// password may have been rotated by a co-repository task while this task's volume
  /// was absent. The adoption is conservative: the task's own password must fail the
  /// repository first, and another registered co-repository task's password must
  /// verifiably open it. Return true when the token was replaced (the caller retries
  /// the failed invocation).
  boolean healStaleToken(Restic task, String repo) {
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
      if (!Restic.sameRepository(repo, ResticCommands.repoPath(sibling))) continue;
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
        if (Restic.sameRepository(repo, ResticCommands.repoPath(otherRestic))) {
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
        if (!Restic.sameRepository(repo, ResticCommands.repoPath(other))) continue;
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

  private boolean testPassword(Manager manager, String repo, String password) {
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
    var cmd = List.of(ResticCommands.resolveExecutable(), "key", action, argument, "-r", repo);
    try {
      CommandExecutor.Result result = commandExecutor.capture(cmd, null, Map.of("RESTIC_PASSWORD", password));
      if (result.exitCode() != 0) {
        throw new BitferryError("Restic key " + action + " failed (exit " + result.exitCode() + "): " + ResticCommands.lastReport(ResticCommands.diagnosticLines(result)));
      }
      if (!result.stderr().isBlank()) {
        LOG.log(Level.WARNING, () -> "Restic key " + action + " warning for " + repo + ": " + ResticCommands.lastReport(ResticCommands.nonEmptyLines(result.stderr())));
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
      cmd.add(ResticCommands.resolveExecutable());
      cmd.add("key");
      cmd.add("add");
      cmd.add("-r");
      cmd.add(repo);
      cmd.add("--new-password-file");
      cmd.add(tempFile.toString());
      cmd.addAll(ResticCommands.commonOptions(manager));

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
        scrubAndDelete(tempFile);
      }
    }
  }

  private static void scrubAndDelete(Path file) {
    // The plaintext scrubbing before the unlink: the deletion releases the blocks
    // without erasing their stale contents, and the plain temporary directories
    // (e.g. the Windows %TEMP%) are not memory-backed - the wipe shrinks the
    // recovery window of the old password on the journaled/spinning media.
    // Best-effort: the cleanup must not mask the rotation outcome.
    try {
      // The password files are tiny (<100 bytes): the bound only guards the pathological sizes
      int size = (int) Math.min(Files.size(file), 1 << 16);
      if (size > 0) {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
          ByteBuffer zeros = ByteBuffer.allocate(size);
          while (zeros.hasRemaining()) channel.write(zeros);
          channel.force(true);
        }
      }
    } catch (IOException e) {
      LOG.log(Level.DEBUG, () -> "Failed to scrub the temporary password file '" + file + "': " + e.getMessage());
    }
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      LOG.log(Level.WARNING, () -> "Failed to remove the temporary password file '" + file + "' - remove it manually");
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
}
