package org.bitferry.task;

import org.bitferry.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;
import tools.jackson.databind.*;

/// Rclone backend executor: builds the command line for the rclone-backed tasks (the
/// operation subcommand, the filters, the common options, the process options and the
/// crypt tail placing the ':crypt:' remote) and spawns rclone with the crypt password
/// environment.
final class RcloneExecutor {

  private final CommandExecutor commandExecutor;

  RcloneExecutor(CommandExecutor commandExecutor) {
    this.commandExecutor = commandExecutor;
  }

  /// Conformance test of the candidate encryption options against existing backend data.
  /// Check top-level names first, then probe file contents, descending into
  /// subdirectories when the top level holds only directories.
  void conform(Rclone rclone) {
    conform(rclone, rclone.encryption().encryptedSide(rclone));
  }

  /// Conformance test against a specified encrypted-side path (used both at creation
  /// and when relocating an encrypted rclone endpoint).
  void conform(Rclone rclone, String encryptedSide) {
    if (encryptedSide == null) {
      return;
    }

    Path encryptedDir = Path.of(encryptedSide);
    if (!Files.isDirectory(encryptedDir)) {
      return;
    }

    // The probe is depth-limited to the top level on both sides (this walk and the
    // rclone listing below): the crypt remote encrypts the directory names too, so any
    // non-storage top-level entry exercises the filename decryption, and the symmetric
    // limitation keeps the pass-through equality check below meaningful. The full-tree
    // walk is unnecessary for the validation and prohibitive on the large existing trees.
    Set<String> rawPaths = new HashSet<>();
    try (Stream<Path> stream = Files.list(encryptedDir)) {
      for (Path p : stream.toList()) {
        Path rel = encryptedDir.relativize(p);
        if (isStoragePath(rel)) continue;
        rawPaths.add(rel.toString().replace('\\', '/'));
      }
    } catch (IOException e) {
      throw BitferryError.structured("Failed to inspect the encrypted directory", e)
        .path("Location", encryptedSide)
        .message("Failed to inspect " + encryptedSide + ": " + e.getMessage())
        .build();
    }

    if (rawPaths.isEmpty()) {
      return;
    }

    List<String> cmd = new ArrayList<>();
    cmd.add(ExecutorSupport.resolveExecutable("rclone"));
    cmd.add("lsjson");
    cmd.add("-R");
    // The listing is depth-limited symmetrically with the raw walk above (the top level):
    // an asymmetric limitation would make the pass-through equality check below meaningless
    cmd.add("--max-depth");
    cmd.add("1");
    cmd.add("--config");
    cmd.add(ExecutorSupport.isWindows() ? "NUL" : "/dev/null");
    cmd.add("--filter");
    cmd.add("- " + Bitferry.STORAGE + "*");
    cmd.add("--filter");
    cmd.add("- " + Bitferry.STORAGE + "*/**");
    cmd.addAll(rclone.encryption().options());
    cmd.add("--crypt-remote");
    cmd.add(encryptedSide);
    cmd.add(":crypt:");

    ExecutorSupport.echoCommandLine(rclone.manager(), cmd, null);

    CommandExecutor.Result lsResult;
    try {
      lsResult = commandExecutor.capture(cmd, null, rclone.encryption().processEnvironment());
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BitferryError(backendFailureMessage(encryptedSide, e), e);
    }

    List<String> outputLines = diagnosticLines(lsResult);
    refuseUnusable(encryptedSide, outputLines, lsResult.exitCode());

    LsJsonListing listing = parseLsJson(encryptedSide, lsResult.stdout(), outputLines, lsResult.exitCode());
    Set<String> cryptPaths = listing.paths();
    boolean filenameEncEnabled = isFilenameEncryptionEnabled(rclone.encryption().options());
    // Nothing the crypt remote recognizes, or (with the filename encryption on) exactly
    // the raw names: the folder holds no content rclone-encrypted with these options
    if (cryptPaths.isEmpty() || (filenameEncEnabled && cryptPaths.equals(rawPaths))) {
      throw new BitferryError(plainContentMessage(encryptedSide) + probeDetail(outputLines, lsResult.exitCode()));
    }

    // Secondary probe: decrypt actual file content of a single file to verify password
    // and data format. Directory listing alone (lsjson) does not decrypt content; when
    // filename encryption is off, lsjson succeeds even with a wrong password or plaintext
    // files. Anchoring --include to one file keeps the probe O(1) on large trees.
    String firstFile = listing.firstFile();
    if (firstFile == null) {
      Path firstRaw = findFirstRegularFile(encryptedDir);
      if (firstRaw == null) {
        return; // Only empty directories exist; no file content to probe
      }
      String relPath = encryptedDir.relativize(firstRaw).toString().replace('\\', '/');
      firstFile = filenameEncEnabled
        ? decodePath(rclone, encryptedSide, relPath)
        : relPath;
    }

    List<String> catCmd = new ArrayList<>();
    catCmd.add(ExecutorSupport.resolveExecutable("rclone"));
    catCmd.add("cat");
    catCmd.add("--head");
    catCmd.add("1");
    catCmd.add("--config");
    catCmd.add(ExecutorSupport.isWindows() ? "NUL" : "/dev/null");
    if (firstFile != null) {
      catCmd.add("--include");
      catCmd.add("/" + escapeFilterGlob(firstFile));
    } else {
      catCmd.add("--filter");
      catCmd.add("- " + Bitferry.STORAGE + "*");
      catCmd.add("--filter");
      catCmd.add("- " + Bitferry.STORAGE + "*/**");
    }
    catCmd.addAll(rclone.encryption().options());
    catCmd.add("--crypt-remote");
    catCmd.add(encryptedSide);
    catCmd.add(":crypt:");

    ExecutorSupport.echoCommandLine(rclone.manager(), catCmd, null);

    List<String> catLines = new ArrayList<>();
    int catExit;
    try {
      catExit = commandExecutor.execute(catCmd, null, rclone.encryption().processEnvironment(), catLines::add);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new BitferryError(backendFailureMessage(encryptedSide, e), e);
    }

    refuseUnusable(encryptedSide, catLines, catExit);
  }

  /// Raise the refusal the backend output calls for: the content encrypted with other
  /// settings, the content that is not rclone-encrypted with these, or - when the
  /// output names neither - the failure of the check itself.
  private static void refuseUnusable(String encryptedSide, List<String> outputLines, int exitCode) {
    if (outputLines.stream().anyMatch(RcloneExecutor::isOtherSettingsError)) {
      throw new BitferryError(refusalMessage(encryptedSide) + probeDetail(outputLines, exitCode));
    }
    if (exitCode != 0) {
      boolean notEncrypted = outputLines.stream().anyMatch(RcloneExecutor::isNotEncryptedError);
      throw new BitferryError((notEncrypted ? plainContentMessage(encryptedSide) : uncheckedMessage(encryptedSide, exitCode))
        + probeDetail(outputLines, exitCode));
    }
  }

  /// The probe failure detail: the captured backend output tail appended to the error
  /// message, so the actual backend report stays visible beside the diagnosis.
  private static String probeDetail(List<String> outputLines, int exitCode) {
    List<String> tail = outputLines.size() > 5
      ? outputLines.subList(outputLines.size() - 5, outputLines.size())
      : outputLines;
    StringBuilder detail = new StringBuilder(" [probe exit code ").append(exitCode);
    if (!tail.isEmpty()) {
      detail.append(", rclone reported: ").append(String.join(" | ", tail));
    }
    return detail.append(']').toString();
  }

  /// The folder names the location in every message: with two ends to a task, the
  /// refusal that does not say where leaves the user guessing.
  ///
  /// The content there is rclone-encrypted, but with another password or filename
  /// encryption mode.
  private static String refusalMessage(String encryptedSide) {
    return "the existing encrypted content in '" + encryptedSide + "' is not compatible with the provided encryption options (wrong password or filename encryption mode)";
  }

  /// Nothing rclone-encrypted was found with the provided options: plain files, or
  /// files encrypted with settings these options cannot read.
  private static String plainContentMessage(String encryptedSide) {
    return "the existing content in '" + encryptedSide + "' is not compatible with the provided encryption options (the files there are not rclone-encrypted, or were encrypted with another password or filename encryption mode)";
  }

  /// The probe failed without telling which: the exit code is all there is to report.
  private static String uncheckedMessage(String encryptedSide, int exitCode) {
    return "the existing content in '" + encryptedSide + "' could not be checked against the encryption options (rclone exited with code " + exitCode + ")";
  }

  /// The backend could not be run at all (not installed, could not start, interrupted):
  /// a different failure than a wrong password, and reported as one.
  private static String backendFailureMessage(String encryptedSide, Exception e) {
    return "the existing content in '" + encryptedSide + "' could not be checked against the encryption options (rclone could not be run: "
      + (e instanceof InterruptedException ? "interrupted" : e.getMessage()) + ")";
  }

  private static boolean isStoragePath(Path rel) {
    for (Path element : rel) {
      String name = element.toString();
      if (name.startsWith(Bitferry.STORAGE)) {
        return true;
      }
    }
    return false;
  }

  /// Whether the backend line reports content that is rclone-encrypted, but not with
  /// the provided settings: the padding and authentication failures (another
  /// password) and the names rclone cannot decode (another filename encryption
  /// encoding or mode) alike.
  private static boolean isOtherSettingsError(String line) {
    if (line.contains(Bitferry.STORAGE)) {
      return false;
    }
    String l = line.toLowerCase(Locale.ROOT);
    return l.contains("failed to decrypt")
        || l.contains("failed to authenticate")
        || l.contains("bad pkcs")
        || l.contains("bad password")
        || l.contains("illegal base32");
  }

  /// Whether the backend line reports content that is not in the rclone crypt format
  /// under the provided options (a plain file; with the filename encryption off, also
  /// a file encrypted under another mode).
  private static boolean isNotEncryptedError(String line) {
    if (line.contains(Bitferry.STORAGE)) {
      return false;
    }
    String l = line.toLowerCase(Locale.ROOT);
    return l.contains("not an encrypted file")
        || l.contains("bad magic");
  }

  private static boolean isFilenameEncryptionEnabled(List<String> options) {
    if (options != null) {
      for (int i = 0; i < options.size(); i++) {
        String opt = options.get(i);
        if ("--crypt-filename-encryption".equals(opt) && i + 1 < options.size()) {
          if ("off".equalsIgnoreCase(options.get(i + 1))) return false;
        } else if (opt.startsWith("--crypt-filename-encryption=")) {
          if ("off".equalsIgnoreCase(opt.substring("--crypt-filename-encryption=".length()))) return false;
        }
      }
    }
    return true;
  }

  private record LsJsonListing(Set<String> paths, String firstFile) {}

  private static List<String> diagnosticLines(CommandExecutor.Result result) {
    List<String> lines = new ArrayList<>();
    if (result.stderr() != null && !result.stderr().isBlank()) {
      result.stderr().lines().filter(l -> !l.isBlank()).forEach(lines::add);
    }
    if (result.stdout() != null && !result.stdout().isBlank()) {
      result.stdout().lines().filter(l -> !l.isBlank()).forEach(lines::add);
    }
    return lines;
  }

  private static LsJsonListing parseLsJson(String encryptedSide, String stdout, List<String> diagnostics, int exitCode) {
    String jsonText = stdout == null ? "" : stdout.trim();
    if (jsonText.isEmpty()) {
      return new LsJsonListing(Set.of(), null);
    }
    JsonNode root;
    try {
      root = Storage.mapper().readTree(jsonText);
    } catch (RuntimeException e) {
      throw new BitferryError(uncheckedMessage(encryptedSide, exitCode)
        + " (malformed JSON output: " + e.getMessage() + ")" + probeDetail(diagnostics, exitCode), e);
    }
    if (!root.isArray()) {
      throw new BitferryError(uncheckedMessage(encryptedSide, exitCode)
        + " (expected a JSON array from rclone lsjson)" + probeDetail(diagnostics, exitCode));
    }
    Set<String> paths = new HashSet<>();
    String firstFile = null;
    for (JsonNode item : root) {
      if (item.has("Path")) {
        String path = item.get("Path").asString().replace('\\', '/');
        paths.add(path);
        if (firstFile == null && !item.path("IsDir").asBoolean(false)) {
          firstFile = path;
        }
      }
    }
    return new LsJsonListing(paths, firstFile);
  }

  private static Path findFirstRegularFile(Path root) {
    Path[] found = new Path[1];
    try {
      Files.walkFileTree(root, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
          if (!dir.equals(root) && dir.getFileName().toString().startsWith(Bitferry.STORAGE)) {
            return FileVisitResult.SKIP_SUBTREE;
          }
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
          if (attrs.isRegularFile() && !file.getFileName().toString().startsWith(Bitferry.STORAGE)) {
            found[0] = file;
            return FileVisitResult.TERMINATE;
          }
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException ignored) {
      return null;
    }
    return found[0];
  }

  private String decodePath(Rclone rclone, String encryptedSide, String relPath) {
    List<String> cmd = new ArrayList<>();
    cmd.add(ExecutorSupport.resolveExecutable("rclone"));
    cmd.add("backend");
    cmd.add("decode");
    cmd.add("--config");
    cmd.add(ExecutorSupport.isWindows() ? "NUL" : "/dev/null");
    cmd.addAll(rclone.encryption().options());
    cmd.add("--crypt-remote");
    cmd.add(encryptedSide);
    cmd.add(":crypt:");
    cmd.add(relPath);
    try {
      CommandExecutor.Result result = commandExecutor.capture(cmd, null, rclone.encryption().processEnvironment());
      if (result.exitCode() == 0 && result.stdout() != null) {
        String decoded = result.stdout().lines()
          .map(String::trim)
          .filter(l -> !l.isEmpty())
          .findFirst()
          .orElse("");
        if (!decoded.isEmpty()) return decoded.replace('\\', '/');
      }
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
    }
    return null;
  }

  private static String escapeFilterGlob(String path) {
    StringBuilder sb = new StringBuilder(path.length());
    for (int i = 0; i < path.length(); i++) {
      char c = path.charAt(i);
      if (c == '\\' || c == '*' || c == '?' || c == '[' || c == ']' || c == '{' || c == '}') {
        sb.append('\\');
      }
      sb.append(c);
    }
    return sb.toString();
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

  /// Repair an Equalize (bisync) task by running `rclone bisync --resync`:
  /// dry-run/simulate runs against an isolated empty temp workdir; real runs
  /// invalidate any stale lock/listing state first so `--resync` rebuilds cleanly.
  boolean resync(Equalize equalize, boolean dryRun, Consumer<String> output) {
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
      List<String> opArgs = List.of("bisync", "--resync", "--workdir", workdir.toString());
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
