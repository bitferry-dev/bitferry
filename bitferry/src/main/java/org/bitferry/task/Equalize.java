package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import com.fasterxml.jackson.annotation.*;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/// Two way synchronization.
public class Equalize extends Rclone {

  public static final String OPERATION = "equalize";

  private static final System.Logger LOG = System.getLogger(Equalize.class.getName());

  /// Processing options profiles for equalize; the null key denotes the default profile.
  // The modify window mirrors [Rclone.PROCESS]: the bisync equality check rides the
  // same default size+modtime comparison and drifts past the 1ns default window on
  // the coarse destination filesystems (see there for the why).
  public static final Map<String, List<String>> PROCESS = route(
    Map.of(
      "default", List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient", "--force"),
      "safe", List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient")
    ),
    List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient", "--force")
  );

  /// Constructor for a new task instance.
  public Equalize(Manager manager, Endpoint source, Endpoint destination, String process, Collection<String> include, Collection<String> exclude) {
    super(manager, source, destination, process, PROCESS, include, exclude);
  }

  /// Jackson creator restoring an existing task from the storage descriptor;
  /// the manager is injected as it is not a part of the descriptor.
  @JsonCreator
  Equalize(
    @JacksonInject("manager") Manager manager,
    @JsonProperty("source") Endpoint source,
    @JsonProperty("destination") Endpoint destination,
    @JsonProperty("task") String tag,
    @JsonProperty("backend") String backend,
    @JsonProperty("modified") OffsetDateTime modified,
    @JsonProperty("include") List<String> include,
    @JsonProperty("exclude") List<String> exclude,
    @JsonProperty("rclone") Backend backendOpts
  ) {
    super(manager, source, destination, tag, modified, include, exclude, backendOpts, PROCESS);
    if (backend != null && !BACKEND.equals(backend)) {
      throw new BitferryError("Invalid task backend: expected " + BACKEND + " but got " + backend);
    }
  }

  /// Resolve the endpoint hosting the bisync workdir: for encrypted tasks, the unencrypted
  /// endpoint is strictly required to avoid leaking plaintext filenames; for unencrypted
  /// tasks, preference is given to a local (host) endpoint to keep I/O fast and isolated
  /// from removable media.
  public Endpoint workdirEndpoint() {
    if (usesVault()) {
      String enc = encryption.encryptedSide(this);
      return enc != null && enc.equals(source.processOpts()) ? destination : source;
    }
    if (source instanceof LocalEndpoint) {
      return source;
    }
    if (destination instanceof LocalEndpoint) {
      return destination;
    }
    return source;
  }

  // The isolated workdir of the currently executing simulated run on the running thread.
  // Unset outside that run (and invisible to other threads), so concurrent observers
  // and real runs address the persistent baseline directly.
  private final ThreadLocal<Path> simulatedWorkdir = new ThreadLocal<>();

  /// The root-contained hidden directory for this task's bisync listings and state:
  /// <endpoint-root>/.bitferry.<task_id>. During a simulated run this returns the
  /// temporary copy instead, keeping both Bitferry's preparation and rclone's own
  /// dry-run listing files away from the persistent baseline.
  public Path workdir() {
    Path temporary = simulatedWorkdir.get();
    return temporary != null ? temporary : persistentWorkdir();
  }

  private Path persistentWorkdir() {
    return Path.of(workdirEndpoint().processOpts()).resolve(Bitferry.STORAGE + "." + tag());
  }

  /// Copy the persistent bisync state into a temporary workdir for an accurate dry run:
  /// an existing baseline keeps the run in plain bisync mode, while its absence leaves
  /// the simulated run in the initial --resync mode. The temporary state is removed by
  /// cleanupAfterRun() regardless of the backend outcome.
  private void prepareSimulatedWorkdir() {
    cleanupSimulatedWorkdir();
    Path persistent = persistentWorkdir();
    try {
      Path temp = Files.createTempDirectory("bitferry-" + tag() + "-bisync-dry-run-");
      simulatedWorkdir.set(temp);
      if (Files.isDirectory(persistent)) {
        try (var stream = Files.walk(persistent)) {
          for (Path source : stream.filter(p -> !p.equals(persistent)).toList()) {
            Path target = temp.resolve(persistent.relativize(source).toString());
            if (Files.isDirectory(source)) {
              Files.createDirectories(target);
            } else {
              Files.copy(source, target);
            }
          }
        }
      }
    } catch (IOException e) {
      cleanupSimulatedWorkdir();
      throw BitferryError.structured("Failed to isolate the simulated bisync workdir", e)
        .taskTag("Task", tag())
        .message("Failed to isolate the simulated bisync workdir for task " + tag() + ": " + e.getMessage())
        .build();
    }
  }

  private void cleanupSimulatedWorkdir() {
    Path temporary = simulatedWorkdir.get();
    simulatedWorkdir.remove();
    if (temporary == null) return;
    try (var stream = Files.walk(temporary)) {
      for (Path entry : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(entry);
      }
    } catch (IOException e) {
      LOG.log(Level.WARNING, () -> "Failed to remove the simulated bisync workdir " + temporary + ": " + e.getMessage());
    }
  }

  @Override
  void cleanupAfterRun() {
    cleanupSimulatedWorkdir();
  }

  @Override
  protected void prepareRelocation() {
    if (!manager.simulate) {
      deleteWorkdirs();
    }
  }

  /// Return true if the bisync baseline is established (the initial --resync has completed
  /// and listing files exist in the workdir).
  public boolean resynced() {
    try {
      Path dir = workdir();
      if (!Files.isDirectory(dir)) return false;
      try (var stream = Files.list(dir)) {
        return stream.anyMatch(p -> p.getFileName().toString().endsWith(".path1.lst"));
      }
    } catch (Exception e) {
      return false;
    }
  }

  /// Canonicalize a path string the way rclone bisync does: trim slashes and replace
  /// whitespace and special characters [\s\\/:?*] with underscores.
  public static String rcloneCanonicalPath(String remote) {
    String trimmed = remote.replaceAll("^[\\\\/]+|[\\\\/]+$", "");
    return trimmed.replaceAll("[\\s\\\\/:?*]", "_");
  }

  /// Form the session name the way rclone bisync does: the canonical paths joined
  /// with "..", each with its `{...}` span removed (rclone's StripHexString drops the
  /// first brace span of a path - the backend option hash travels in one on the
  /// remotes so named, and rclone strips any path alike). A path with a brace span
  /// kept whole would make [prepareWorkdir] rename the listings rclone has just
  /// written under a name rclone never looks for.
  public static String rcloneSessionName(String path1, String path2) {
    return stripHexString(rcloneCanonicalPath(path1)) + ".." + stripHexString(rcloneCanonicalPath(path2));
  }

  /// Remove the span from the first `{` to the first `}` after it (rclone
  /// StripHexString); the string without such a span stays as is.
  private static String stripHexString(String path) {
    int open = path.indexOf('{');
    int close = path.indexOf('}');
    if (open >= 0 && close > open) return path.substring(0, open) + path.substring(close + 1);
    return path;
  }

  /// Prepare the workdir before running bisync: ensures the directory exists and dynamically
  /// adapts any existing listing files if the endpoints' canonical paths have changed
  /// (e.g. removable drive mount point or drive letter change on this host).
  public void prepareWorkdir(String path1, String path2) {
    Path dir = workdir();
    try {
      Files.createDirectories(dir);
      Bitferry.hideIfSupported(dir);
      if (!resynced()) {
        try (var stream = Files.list(dir)) {
          for (Path f : stream.toList()) {
            String name = f.getFileName().toString();
            if (name.endsWith(".lst-err") || name.endsWith(".lst-new") || name.endsWith(".lck")) {
              Files.deleteIfExists(f);
            }
          }
        }
      }
      String expectedSession = rcloneSessionName(path1, path2);
      try (var stream = Files.list(dir)) {
        List<Path> files = stream.toList();
        for (Path f : files) {
          String name = f.getFileName().toString();
          if (name.contains(".path1.lst") || name.contains(".path2.lst") || name.endsWith(".lck")) {
            // The session boundary is located at the concrete listing-marker suffix
            // (not the first ".path" substring): the canonicalized endpoint paths
            // keep their dots, so a directory named e.g. "my.path" inside the
            // session name would otherwise split the name at the wrong place and
            // mis-rename the listing files
            int dotIdx = name.contains(".path1.lst") ? name.indexOf(".path1.lst")
              : name.contains(".path2.lst") ? name.indexOf(".path2.lst")
              : name.endsWith(".lck") ? name.lastIndexOf(".lck")
              : -1;
            if (dotIdx > 0) {
              String oldSession = name.substring(0, dotIdx);
              if (!oldSession.equals(expectedSession)) {
                String suffix = name.substring(dotIdx);
                Files.move(f, dir.resolve(expectedSession + suffix), StandardCopyOption.REPLACE_EXISTING);
              }
            }
          }
        }
      }
    } catch (IOException e) {
      LOG.log(Level.WARNING, () -> "Failed to prepare bisync workdir " + dir + ": " + e.getMessage());
    }
  }

  /// Invalidate the baseline by deleting listing files from the workdir. The
  /// simulation skips the removal (nothing is written anywhere): the baseline
  /// survives until a real filter change invalidates it, and the following real
  /// run rebuilds it (--resync) with the new filters either way.
  public void invalidateBaseline() {
    if (manager.simulate) return;
    try {
      Path dir = workdir();
      if (Files.isDirectory(dir)) {
        try (var stream = Files.list(dir)) {
          for (Path f : stream.toList()) {
            String name = f.getFileName().toString();
            if (name.endsWith(".lst") || name.endsWith(".lst-old") || name.endsWith(".lst-new") || name.endsWith(".lst-err") || name.endsWith(".lck")) {
              Files.deleteIfExists(f);
            }
          }
        }
      }
    } catch (IOException e) {
      LOG.log(Level.WARNING, () -> "Failed to invalidate bisync baseline in " + workdir() + ": " + e.getMessage());
    }
  }

  /// The rclone subcommand and its modifiers for this operation. The initial run carries
  /// the baseline rebuild (--resync), the following ones the plain bisync: the standard
  /// run propagates the deletions through the saved listings while --resync merges both
  /// sides into a superset leaving the deletions unpropagated.
  @Override
  public List<String> operationArgs() {
    return resynced()
      ? List.of("bisync", "--workdir", workdir().toString())
      : List.of("bisync", "--resync", "--workdir", workdir().toString());
  }

  @Override
  public void prepare(List<String> endpoints) {
    if (manager.simulate) {
      prepareSimulatedWorkdir();
    }
    String path1 = endpoints.get(endpoints.size() - 2);
    String path2 = endpoints.get(endpoints.size() - 1);
    prepareWorkdir(path1, path2);
  }

  /// The saved bisync listings capture the filters: a filter change mismatches the saved
  /// state (rclone bisync refuses to run until re-resynced), so the baseline is dropped
  /// and the following run rebuilds it with the new filters.
  @Override
  public void setInclude(Collection<String> include) {
    super.setInclude(include);
    invalidateBaseline();
  }

  @Override
  public void setExclude(Collection<String> exclude) {
    super.setExclude(exclude);
    invalidateBaseline();
  }

  @Override
  public void clearInclude() {
    super.clearInclude();
    invalidateBaseline();
  }

  @Override
  public void clearExclude() {
    super.clearExclude();
    invalidateBaseline();
  }

  /// Flags specific to rclone bisync that are not recognized by rclone check.
  private static final Set<String> BISYNC_ONLY_FLAGS = Set.of(
    "--recover", "--resilient", "--force", "--resync",
    "--check-access", "--create-empty-src-dirs", "--download-hash",
    "--ignore-listing-checksum", "--max-delete-renames-aware",
    "--no-cleanup", "--no-slow-hash", "--remove-empty-dirs", "--slow-hash-sync-only"
  );

  private static final Set<String> BISYNC_VALUED_FLAGS = Set.of(
    "--resync-mode", "--workdir", "--check-filename", "--check-sync",
    "--compare", "--conflict-loser", "--conflict-resolve", "--conflict-suffix",
    "--filters-file", "--max-lock", "--backup-dir1", "--backup-dir2"
  );

  /// Return options to pass to the integrity check command (rclone check): filters out
  /// bisync-specific modifiers (--recover, --resilient, --force) which are not supported
  /// by rclone check.
  @Override
  public List<String> serveOptions() {
    return stripBisyncFlags(processOptions());
  }

  /// Strip bisync-specific flags from an option list so the remainder can be passed
  /// to non-bisync rclone commands (`rclone check` or morphed one-way tasks).
  static List<String> stripBisyncFlags(List<String> all) {
    List<String> options = new ArrayList<>();
    for (int i = 0; i < all.size(); i++) {
      String opt = all.get(i);
      if (BISYNC_ONLY_FLAGS.contains(opt)) {
        continue;
      }
      if (BISYNC_VALUED_FLAGS.contains(opt)) {
        i++; // skip flag value
        continue;
      }
      if (opt.startsWith("--")) {
        int eq = opt.indexOf('=');
        if (eq > 0) {
          String flagName = opt.substring(0, eq);
          if (BISYNC_ONLY_FLAGS.contains(flagName) || BISYNC_VALUED_FLAGS.contains(flagName)) {
            continue;
          }
        }
      }
      options.add(opt);
    }
    return options;
  }

  /// The bidirectional arrow: the equalize tasks render (and describe) differently
  /// from the one-way operations.
  @Override
  public String director() {
    return "<->";
  }

  @Override
  public String operation() {
    return OPERATION;
  }
}
