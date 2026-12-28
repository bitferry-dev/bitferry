package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import static org.junit.jupiter.api.Assertions.*;
import java.util.function.Consumer;

/// Tests for Restic repository formatting and initialization under forced/normal modes.
class ResticFormatTest {

  @TempDir
  Path dir;

  @BeforeEach
  void setUp() {
    // Windows may expose @TempDir through an 8.3 alias while endpoints canonicalize it.
    dir = Bitferry.canonicalize(dir);
  }

  @Test
  void formatWithForceAgainstNonExistentRepositoryDir() {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    Path repoDir = dir.resolve("not_yet_existing_repo");
    Endpoint repo = Endpoints.parse(manager, "local:" + repoDir);
    Endpoint source = Endpoints.parse(manager, ":" + volume.tag() + ":data");
    Backup backup = new Backup(manager, source, repo, "password", Boolean.TRUE, null, null, null, List.of());

    List<List<String>> executedCommands = new ArrayList<>();
    CommandExecutor executor = recording(executedCommands);

    ResticExecutor resticExecutor = new ResticExecutor(executor);
    assertDoesNotThrow(() -> resticExecutor.format(backup));
    assertFalse(executedCommands.isEmpty());
    assertTrue(executedCommands.get(0).contains("init"));
    assertTrue(executedCommands.get(0).contains(repoDir.toString()));
  }

  @Test
  void formatWithForceAgainstFileThrows() throws Exception {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    Path filePath = dir.resolve("file_not_dir");
    Files.writeString(filePath, "content");
    Endpoint repo = Endpoints.parse(manager, "local:" + filePath);
    Endpoint source = Endpoints.parse(manager, ":" + volume.tag() + ":data");
    Backup backup = new Backup(manager, source, repo, "password", Boolean.TRUE, null, null, null, List.of());

    ResticExecutor resticExecutor = new ResticExecutor(noop());
    BitferryError err = assertThrows(BitferryError.class, () -> resticExecutor.format(backup));
    assertTrue(err.getMessage().contains("is not a directory"));
  }

  @Test
  void formatWithForceRefusesPlaintextConfigWithUnrelatedData() throws Exception {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    Path fakeRepo = dir.resolve("ordinary_dir");
    Files.createDirectories(fakeRepo.resolve("data"));
    Files.writeString(fakeRepo.resolve("config"), "plaintext config");
    Path unrelatedFile = fakeRepo.resolve("data").resolve("file.txt");
    Files.writeString(unrelatedFile, "precious data");

    Endpoint repo = Endpoints.parse(manager, "local:" + fakeRepo);
    Endpoint source = Endpoints.parse(manager, ":" + volume.tag() + ":data");
    Backup backup = new Backup(manager, source, repo, "password", Boolean.TRUE, null, null, null, List.of());

    List<List<String>> executedCommands = new ArrayList<>();
    ResticExecutor resticExecutor = new ResticExecutor(recording(executedCommands));

    assertThrows(BitferryError.class, () -> resticExecutor.format(backup));
    assertTrue(executedCommands.isEmpty(), "restic init must not run against an unverified directory");
    assertTrue(Files.isRegularFile(unrelatedFile), "unrelated data/file.txt must not be deleted");
    assertEquals("precious data", Files.readString(unrelatedFile));
  }

  @Test
  void formatWithForceRefusesAmbiguousRepositoryWithUnexpectedEntry() throws Exception {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    Path ambiguous = dir.resolve("ambiguous_repo");
    createValidRepoLayout(ambiguous);
    Path extraFile = ambiguous.resolve("notes.txt");
    Files.writeString(extraFile, "keep me");

    Endpoint repo = Endpoints.parse(manager, "local:" + ambiguous);
    Endpoint source = Endpoints.parse(manager, ":" + volume.tag() + ":data");
    Backup backup = new Backup(manager, source, repo, "password", Boolean.TRUE, null, null, null, List.of());

    ResticExecutor resticExecutor = new ResticExecutor(noop());
    BitferryError err = assertThrows(BitferryError.class, () -> resticExecutor.format(backup));
    assertTrue(err.getMessage().contains("unexpected entry"));
    assertTrue(Files.isRegularFile(extraFile));
  }

  @Test
  void formatWithForceAcceptsValidResticRepositoryLayout() throws Exception {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    Path validRepo = dir.resolve("valid_repo");
    createValidRepoLayout(validRepo);
    Files.createDirectories(validRepo.resolve("data").resolve("ab"));
    Files.writeString(validRepo.resolve("data").resolve("ab").resolve("pack"), "data");

    Endpoint repo = Endpoints.parse(manager, "local:" + validRepo);
    Endpoint source = Endpoints.parse(manager, ":" + volume.tag() + ":data");
    Backup backup = new Backup(manager, source, repo, "password", Boolean.TRUE, null, null, null, List.of());

    List<List<String>> executedCommands = new ArrayList<>();
    ResticExecutor resticExecutor = new ResticExecutor(recording(executedCommands));

    assertDoesNotThrow(() -> resticExecutor.format(backup));
    assertEquals(1, executedCommands.size());
    assertTrue(executedCommands.get(0).contains("init"));
    assertFalse(Files.exists(validRepo.resolve("data").resolve("ab")));
  }

  private static CommandExecutor noop() {
    return recording(new ArrayList<>());
  }

  private static CommandExecutor recording(List<List<String>> executedCommands) {
    return new CommandExecutor() {
      @Override
      public int execute(List<String> cmd, Path workDir, Map<String, String> env, Consumer<String> output) {
        executedCommands.add(cmd);
        return 0;
      }

      @Override
      public Result capture(List<String> cmd, Path workDir, Map<String, String> env) {
        executedCommands.add(cmd);
        return new Result(0, "", "");
      }
    };
  }

  private static void createValidRepoLayout(Path repo) throws Exception {
    Files.createDirectories(repo.resolve("data"));
    Files.createDirectories(repo.resolve("index"));
    Files.createDirectories(repo.resolve("keys"));
    Files.createDirectories(repo.resolve("locks"));
    Files.createDirectories(repo.resolve("snapshots"));
    Files.writeString(repo.resolve("config"), "encrypted-config-bytes");
    Files.writeString(repo.resolve("keys").resolve("a".repeat(64)), "{\"id\":\"test\"}");
  }
}
