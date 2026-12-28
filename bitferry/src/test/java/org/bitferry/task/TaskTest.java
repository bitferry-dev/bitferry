package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import tools.jackson.databind.*;
import tools.jackson.databind.node.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskTest {

  @TempDir
  Path dir;

  Manager manager;
  Volume volume;

  @BeforeEach
  void setUp() {
    manager = new Manager();
    volume = Volume.create(manager, dir.resolve("volume"));
  }

  private Endpoint source() {
    return Endpoints.parse(manager, "local:" + dir.resolve("data"));
  }

  private Endpoint destination() {
    return Endpoints.parse(manager, ":" + volume.tag() + ":backup");
  }

  // The volume-root endpoint serving as the volume-bound source for the restic tasks
  private Endpoint volumeSource() {
    return Endpoints.parse(manager, ":" + volume.tag() + ":");
  }

  // The volume-bound restored path endpoint serving as the volume-bound destination for the restore tasks
  private Endpoint volumeRestored() {
    return Endpoints.parse(manager, ":" + volume.tag() + ":restored");
  }

  @Test
  void rcloneOperationsCarryTheirDescriptors() {
    assertEquals("copy", new Copy(manager, source(), destination(), null, List.of(), List.of()).operation());
    assertEquals("update", new Update(manager, source(), destination(), null, List.of(), List.of()).operation());
    assertEquals("replicate", new Replicate(manager, source(), destination(), null, List.of(), List.of()).operation());
    assertEquals("equalize", new Equalize(manager, source(), destination(), null, List.of(), List.of()).operation());
    assertEquals("backup", new Backup(manager, volumeSource(), destination(), "secret", null, null, null, null, List.of()).operation());
    assertEquals("restore", new Restore(manager, destination(), volumeRestored(), "secret", null, List.of(), List.of()).operation());
    // The tasks own their backend operation arguments
    assertEquals(List.of("copy"), new Copy(manager, source(), destination(), null, List.of(), List.of()).operationArgs());
    assertEquals(List.of("copy", "--update"), new Update(manager, source(), destination(), null, List.of(), List.of()).operationArgs());
    assertEquals(List.of("sync"), new Replicate(manager, source(), destination(), null, List.of(), List.of()).operationArgs());
    Equalize eqTask = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    assertEquals(List.of("bisync", "--resync", "--workdir", eqTask.workdir().toString()), eqTask.operationArgs());
  }

  @Test
  void tasksAreRegisteredAndIntactUponCreation() {
    Replicate task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    manager.commit(task);
    assertEquals(task, manager.task(task.tag()));
    assertTrue(task.isIntact());
    assertTrue(task.isLive());
    assertEquals("replicate " + source().describe() + " → " + destination().describe(), task.describe());
    assertTrue(task.refersVolume(volume.tag()));
    assertFalse(task.refersVolume("00000000"));
  }

  @Test
  void taskSerializationCarriesTheDescriptors() {
    Replicate task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    JsonNode data = task.serialize();
    // The operation is the discriminator property; the tag travels in-band
    assertEquals("replicate", data.get("operation").asString());
    assertEquals("rclone", data.get("backend").asString());
    assertEquals(task.tag(), data.get("task").asString());
    // The endpoint descriptors are discriminated by the 'endpoint' property
    assertEquals("local", data.get("source").get("endpoint").asString());
    assertEquals("bitferry", data.get("destination").get("endpoint").asString());
    assertEquals(volume.tag(), data.get("destination").get("volume").asString());
    assertEquals("backup", data.get("destination").get("path").asString());
    // The backend section with the default processing options is present
    assertEquals(List.of("--metadata", "--modify-window", "1s"), toStringList(data.get("rclone").get("execute")));
    // Empty include/exclude sections are omitted
    assertFalse(data.has("include"));
    assertFalse(data.has("exclude"));
    assertTrue(data.has("modified"));
  }

  @Test
  void taskRoundTripsThroughTheDescriptor() {
    Replicate task = new Replicate(manager, source(), destination(), "-X,verbose", List.of("include/**"), List.of("exclude/**"));
    Task restored = Task.restore(manager, task.serialize());
    assertInstanceOf(Replicate.class, restored);
    assertEquals(task.tag(), restored.tag());
    assertEquals(task.describe(), restored.describe());
    assertEquals(List.of("include/**"), toStringList(restored.serialize().get("include")));
  }

  @Test
  void legacyOperationNamesAreGone() {
    assertNull(Task.processRouteFor("mirror"));
    assertNull(Task.processRouteFor("synchronize"));
    Replicate task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    BitferryError err = assertThrows(BitferryError.class, () -> task.morph("mirror"));
    assertTrue(err.getMessage().contains("Invalid rclone operation mirror"));
    // The project is unreleased: no storage compatibility obligation - a legacy-named
    // descriptor fails the restoration outright (the preservation then keeps it
    // verbatim and the frontends surface the failure)
    ObjectNode legacy = task.serialize().deepCopy();
    legacy.put("operation", "mirror");
    assertThrows(BitferryError.class, () -> Task.restore(manager, legacy));
  }

  @Test
  void resticProfilesFlowIntoTheDescriptors() {
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, "@default", "@full", "@default", null, List.of(), false);
    JsonNode data = backup.serialize();
    assertEquals("restic", data.get("backend").asString());
    assertNull(data.get("restic").get("execute"));
    assertEquals(Backup.FORGET.get("default"), toStringList(data.get("restic").get("forget")));
    assertEquals(Backup.CHECK.get("full"), toStringList(data.get("restic").get("check")));
    // Empty @default prune is omitted from storage via orNull (runs bare restic prune unconditionally)
    assertNull(data.get("restic").get("prune"));
    assertEquals("PT168H", data.get("restic").get("cadence").get("duration").asString());
    assertEquals(5, data.get("restic").get("cadence").get("backups").asInt());
    // The password never travels with the descriptor
    assertFalse(data.has("password"));

    Backup restoredBackup = (Backup) Task.restore(manager, data);
    assertEquals("7d,5", restoredBackup.cadence().format());
    assertNull(restoredBackup.prune());

    // Phase lists are preserved in storage even when cadence is disabled ('-')
    Backup cadenceOffPhasesOn = new Backup(manager, volumeSource(), destination(), "secret", null, null, "@default", "@full", "--max-unused,5%", "-", List.of(), false);
    JsonNode offJson = cadenceOffPhasesOn.serialize();
    assertFalse(offJson.get("restic").has("cadence"));
    Backup restoredOff = (Backup) Task.restore(manager, offJson);
    assertNull(restoredOff.cadence());
    assertEquals(Backup.FORGET.get("default"), restoredOff.forget());
    assertEquals(List.of("--read-data"), restoredOff.check());
    assertEquals(List.of("--max-unused", "5%"), restoredOff.prune());

    ObjectNode missingPruneJson = cadenceOffPhasesOn.serialize().deepCopy();
    ((ObjectNode) missingPruneJson.get("restic")).remove("prune");
    Backup restoredMissingPrune = (Backup) Task.restore(manager, missingPruneJson);
    assertNull(restoredMissingPrune.prune());

    Restore restore = new Restore(manager, destination(), volumeRestored(), "secret", "@default", List.of(), List.of());
    assertEquals("restic", restore.serialize().get("backend").asString());
    assertEquals(List.of("--sparse"), toStringList(restore.serialize().get("restic").get("execute")));
    assertNull(restore.serialize().get("restic").get("check"));

    restore.setCheck("@full");
    JsonNode fullCheckRestore = restore.serialize();
    assertEquals(Restic.CHECK.get("full"), toStringList(fullCheckRestore.get("restic").get("check")));
    Restore reloadedCheckRestore = (Restore) Task.restore(manager, fullCheckRestore);
    assertEquals(List.of("--read-data"), reloadedCheckRestore.check());

    reloadedCheckRestore.setCheck("-");
    assertNull(reloadedCheckRestore.check());
    assertNull(reloadedCheckRestore.serialize().get("restic").get("check"));
  }

  @Test
  void structuredCadenceSerializationAndOmissionSemantics() throws Exception {
    // 1. Duration-only omits backups; backups-only omits duration
    Backup durOnly = new Backup(manager, volumeSource(), destination(), "secret", null, null, "-", "-", "14d", List.of());
    JsonNode durCadence = durOnly.serialize().get("restic").get("cadence");
    assertEquals("PT336H", durCadence.get("duration").asString());
    assertFalse(durCadence.has("backups"));
    assertEquals("14d", ((Backup) Task.restore(manager, durOnly.serialize())).cadence().format());

    Backup cntOnly = new Backup(manager, volumeSource(), destination(), "secret", null, null, "-", "-", "10", List.of());
    JsonNode cntCadence = cntOnly.serialize().get("restic").get("cadence");
    assertFalse(cntCadence.has("duration"));
    assertEquals(10, cntCadence.get("backups").asInt());
    assertEquals("10", ((Backup) Task.restore(manager, cntOnly.serialize())).cadence().format());

    // 2. Disabled cadence omits cadence (and omits restic when all fields disabled); load keeps null (no @default fallback)
    Backup disabled = new Backup(manager, volumeSource(), destination(), "secret", null, null, "-", "-", "-", List.of());
    ObjectNode disabledJson = disabled.serialize();
    assertFalse(disabledJson.has("restic"));
    assertNull(((Backup) Task.restore(manager, disabledJson)).cadence());

    // Hand-edited standard ISO-8601 P7D duration parses cleanly (enabled defaults to true when omitted),
    // and enabled=false preserves thresholds across serialization
    ObjectNode p7d = disabledJson.deepCopy();
    ObjectNode cadenceObj = p7d.putObject("restic").putObject("cadence");
    cadenceObj.put("duration", "P7D");
    Cadence restoredP7d = ((Backup) Task.restore(manager, p7d)).cadence();
    assertTrue(restoredP7d.enabled());
    assertEquals(Duration.ofDays(7), restoredP7d.duration());

    Backup preservedDisabled = new Backup(manager, volumeSource(), destination(), "secret", null, null, "-", "-", "14d,10", List.of());
    preservedDisabled.setCadence(preservedDisabled.cadence().withEnabled(false));
    JsonNode preservedNode = preservedDisabled.serialize();
    assertFalse(preservedNode.get("restic").get("cadence").get("enabled").asBoolean());
    Backup reloadedDisabled = (Backup) Task.restore(manager, preservedNode);
    assertFalse(reloadedDisabled.cadence().enabled());
    assertEquals("14d,10", reloadedDisabled.cadence().format());

    // 4. Legacy flat-string cadence, empty cadence objects, and legacy count/serve keys fail cleanly (no legacy fallback)
    ObjectNode legacyFlat = disabledJson.deepCopy();
    legacyFlat.putObject("restic").put("cadence", "7d,5");
    assertThrows(RuntimeException.class, () -> Task.restore(manager, legacyFlat));

    ObjectNode emptyCadence = disabledJson.deepCopy();
    emptyCadence.putObject("restic").putObject("cadence");
    assertThrows(RuntimeException.class, () -> Task.restore(manager, emptyCadence));

    ObjectNode legacyCount = disabledJson.deepCopy();
    legacyCount.putObject("restic").putObject("cadence").put("count", 5);
    assertThrows(RuntimeException.class, () -> Task.restore(manager, legacyCount));
  }

  @Test
  void descriptorsCarryExactlyTheExpectedFieldSet() {
    // The stray bean properties leak into the persisted storages (e.g. an is-getter
    // without @JsonIgnore): the descriptor shape is pinned here as the regression guard
    // (the field order is not asserted - the discriminator/section placement may vary)
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, "@default", "@full", List.of());
    assertIterableEquals(
      List.of("backend", "destination", "modified", "operation", "restic", "source", "task"),
      sortedNames(backup.serialize()));

    Replicate task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    assertIterableEquals(
      List.of("backend", "destination", "modified", "operation", "rclone", "source", "task"),
      sortedNames(task.serialize()));

    // The runtime flags (the conformance state) never travel with the descriptor
    assertFalse(sortedNames(backup.serialize()).contains("conformed"));
  }

  private static List<String> keyNames(JsonNode node) {
    List<String> names = new ArrayList<>();
    node.properties().forEach(e -> names.add(e.getKey()));
    return names;
  }

  private static List<String> sortedNames(JsonNode node) {
    List<String> names = keyNames(node);
    java.util.Collections.sort(names);
    return names;
  }

  @Test
  void directOptionsWithoutAtArePassedVerbatim() {
    // Both options starting with '-' and options without '-' are treated as raw options
    Copy task = new Copy(manager, source(), destination(), "--transfers,4", List.of(), List.of());
    assertEquals(List.of("--transfers", "4"), toStringList(task.serialize().get("rclone").get("execute")));

    Copy raw = new Copy(manager, source(), destination(), "custom,options", List.of(), List.of());
    assertEquals(List.of("custom", "options"), toStringList(raw.serialize().get("rclone").get("execute")));

    // '-' disables execution options: the cleared state persists as the explicit
    // empty list (an absent key would resolve into the default profile at the restore)
    Copy disabled = new Copy(manager, source(), destination(), "-", List.of(), List.of());
    assertEquals(List.of(), toStringList(disabled.serialize().get("rclone").get("execute")));
  }

  @Test
  void clearedExecutionOptionsSurviveTheRestoration() {
    // The cleared ('-') execution options must not resolve back into the backend's
    // default profile upon the restoration (the rclone --metadata, the restore --sparse)
    Copy copy = new Copy(manager, source(), destination(), null, List.of(), List.of());
    copy.setProcessOptions("-");
    Task restored = Task.restore(manager, copy.serialize());
    assertEquals(List.of(), restored.processOptions());

    Restore restore = new Restore(manager, destination(), volumeRestored(), "secret", "@default", List.of(), List.of());
    restore.setProcessOptions("-");
    Task restoredRestore = Task.restore(manager, restore.serialize());
    assertEquals(List.of(), restoredRestore.processOptions());

    // The round trip through the actual volume storage keeps the cleared state too.
    // Restoring descriptors above does not dirty the volume, so force the explicit save.
    manager.force = true;
    manager.commit(copy);
    Manager reloaded = new Manager().restore(dir.resolve("volume"));
    Task stored = reloaded.tasks().get(copy.tag());
    assertEquals(List.of(), stored.processOptions());
  }

  @Test
  void emptyCommandOptionsListOnRestoreDoesNotTriggerDefaultList() {
    tools.jackson.databind.node.ObjectNode data = Storage.mapper().createObjectNode();
    data.put("operation", "copy");
    data.put("task", "test-tag-empty-exec");
    data.put("modified", java.time.OffsetDateTime.now().toString());
    data.set("source", Endpoints.parse(manager, "local:/src").serialize());
    data.set("destination", Endpoints.parse(manager, "local:/dst").serialize());

    // 1. Explicit empty execute list []
    tools.jackson.databind.node.ObjectNode rclone = Storage.mapper().createObjectNode();
    rclone.putArray("execute");
    data.set("rclone", rclone);
    Task t1 = Task.restore(manager, data);
    assertEquals(List.of(), t1.processOptions());

    // 2. rclone section without execute key
    data.put("task", "test-tag-no-exec-key");
    data.set("rclone", Storage.mapper().createObjectNode());
    Task t2 = Task.restore(manager, data);
    assertEquals(List.of(), t2.processOptions());

    // 3. No rclone section at all
    data.put("task", "test-tag-no-rclone");
    data.remove("rclone");
    Task t3 = Task.restore(manager, data);
    assertEquals(List.of(), t3.processOptions());
  }

  @Test
  void unknownOptionsProfilesAreRejected() {
    assertThrows(BitferryError.class, () -> new Copy(manager, source(), destination(), "@nonexistent", List.of(), List.of()));
    assertThrows(BitferryError.class, () -> new Backup(manager, volumeSource(), destination(), "secret", null, null, "@nonexistent", null, List.of()));
  }

  @Test
  void processingIsDelegatedToTheStubExecutor() {
    manager.backendExecutor(Executor.stub());
    Replicate task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    manager.registerTask(task);
    assertEquals(Task.Outcome.FAILURE, task.process(null));
    assertFalse(manager.process());
  }

  @Test
  void deletionFlagsTheTaskAndItsVolumes() {
    Replicate task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    manager.registerTask(task);
    assertTrue(volume.isModified());
    task.delete();
    // The tombstone: the task stays live (the marker must persist) yet invisible
    assertTrue(task.isDeleted());
    assertTrue(task.isLive());
    assertTrue(volume.staleTasks().isEmpty());
    assertTrue(volume.intactTasks().isEmpty());
  }

  @Test
  void failedInitializationAbortsTheRegistration() {
    // The backend executor whose repository initialization (the format) fails - e.g.
    // the restic init over the existing repository
    manager.backendExecutor(new Executor() {
      public Task.Outcome run(Task task, java.util.function.Consumer<String> output) { return Task.Outcome.FAILURE; }
      public void format(Task task) { throw new BitferryError("repository initialization failure"); }
    });
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, null, null, List.of());

    // The commit raises the initialization failure and aborts the registration
    BitferryError error = assertThrows(BitferryError.class, () -> manager.commit(backup));
    assertTrue(error.getMessage().contains("repository initialization failure"), error.getMessage());
    assertFalse(manager.tasks().containsKey(backup.tag()));
    assertEquals(0, volume.generation());

    // The storage dump excludes the aborted task: nothing resurrects upon the restore
    Manager reloaded = new Manager().restore(dir.resolve("volume"));
    assertTrue(reloaded.tasks().isEmpty());
  }

  @Test
  void failedConformanceAbortsTheRegistration() {
    manager.backendExecutor(new Executor() {
      public Task.Outcome run(Task task, java.util.function.Consumer<String> output) { return Task.Outcome.FAILURE; }
      public void conform(Task task) { throw new BitferryError("encryption conformance failure"); }
    });
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, null, null, List.of());

    BitferryError error = assertThrows(BitferryError.class, () -> manager.commit(backup));
    assertTrue(error.getMessage().contains("encryption conformance failure"), error.getMessage());
    assertFalse(manager.tasks().containsKey(backup.tag()));
    assertEquals(0, volume.generation());

    Manager reloaded = new Manager().restore(dir.resolve("volume"));
    assertTrue(reloaded.tasks().isEmpty());
  }

  @Test
  void optionsParsingTrimsWhitespaceAndIgnoresEmptyTokens() {
    Copy copy = new Copy(manager, source(), destination(), "--fast-list, --transfers, 4", List.of(), List.of());
    assertEquals(List.of("--fast-list", "--transfers", "4"), copy.processOptions());

    copy.setProcessOptions("--checkers, 8, , --metadata");
    assertEquals(List.of("--checkers", "8", "--metadata"), copy.processOptions());

    copy.setProcessOptions("-");
    assertEquals(List.of(), copy.processOptions());
  }

  @Test
  void equalizeResyncsOnlyUntilTheBaselineIsEstablished() {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    String workdir = task.workdir().toString();
    // The fresh task carries the initial baseline rebuild (--resync)
    assertFalse(task.resynced());
    assertEquals(List.of("bisync", "--resync", "--workdir", workdir), task.operationArgs());
    assertNull(task.serialize().get("resynced"));

    // The failed run leaves the baseline pending
    manager.backendExecutor(Executor.stub());
    assertEquals(Task.Outcome.FAILURE, task.process(null));
    assertFalse(task.resynced());
    assertEquals(List.of("bisync", "--resync", "--workdir", workdir), task.operationArgs());

    // Commit the newly created task so manager is clean
    manager.commit();
    assertFalse(manager.isModified());

    // The successful run establishes the baseline (rclone creates listings in workdir):
    // following runs execute plain bisync without mutating task descriptor or touching volume
    manager.backendExecutor(new Executor() {
      public Task.Outcome run(Task t, java.util.function.Consumer<String> output) {
        try {
          Files.createDirectories(task.workdir());
          Files.createFile(task.workdir().resolve("test.path1.lst"));
          return Task.Outcome.SUCCESS;
        } catch (IOException e) {
          throw new RuntimeException(e);
        }
      }
    });
    assertEquals(Task.Outcome.SUCCESS, task.process(null));
    assertTrue(task.resynced());
    assertEquals(List.of("bisync", "--workdir", workdir), task.operationArgs());
    assertNull(task.serialize().get("resynced"));
    assertFalse(manager.isModified()); // Execution does not mutate descriptor or trigger commits!

    // The state is held in workdir; the descriptor round-trip remains clean
    Task.restore(manager, task.serialize());
    assertSame(task, manager.task(task.tag()));
    assertTrue(((Equalize) manager.task(task.tag())).resynced());

    // The filter change invalidates the saved-listings baseline by removing listings
    task.setInclude(List.of("*.txt"));
    assertFalse(task.resynced());
    assertEquals(List.of("bisync", "--resync", "--workdir", workdir), task.operationArgs());
    assertNull(task.serialize().get("resynced"));
  }

  @Test
  void equalizeAdaptsListingNamesOnPathShift() throws IOException {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Path workdir = task.workdir();
    Files.createDirectories(workdir);

    // Old session from a previous mount
    String oldSession = "old_mount_src..dest";
    Files.createFile(workdir.resolve(oldSession + ".path1.lst"));
    Files.createFile(workdir.resolve(oldSession + ".path2.lst"));
    assertTrue(task.resynced());

    // Prepare workdir with new paths
    String newP1 = "/new/mount/src";
    String newP2 = "/new/mount/dest";
    String expectedSession = Equalize.rcloneSessionName(newP1, newP2);
    task.prepareWorkdir(newP1, newP2);

    // Old listing files should be renamed to match expectedSession
    assertTrue(Files.exists(workdir.resolve(expectedSession + ".path1.lst")));
    assertTrue(Files.exists(workdir.resolve(expectedSession + ".path2.lst")));
    assertFalse(Files.exists(workdir.resolve(oldSession + ".path1.lst")));
    assertTrue(task.resynced());
  }

  @Test
  void equalizeSessionNameDropsTheBraceSpanTheWayRcloneDoes() throws IOException {
    // rclone 1.76.1 names the listings of the pair plain <-> b{c}d "..._plain....._bd.path1.lst":
    // bilib.SessionName strips the first brace span of either side (the first "{" to
    // the first "}" after it); the rest of the canonicalization is identical
    assertEquals("plain..bd", Equalize.rcloneSessionName("/plain/", "/b{c}d"));
    // Only the first closing brace ends the span; the rest of the path stays
    assertEquals("bd..y}c", Equalize.rcloneSessionName("/b{c}d", "/{x}y}c"));
    // No closed span: the path stays whole
    assertEquals("a{b..c}d", Equalize.rcloneSessionName("/a{b", "/c}d"));
    // The encrypted end (":crypt:") names its side "_crypt_" - as observed from rclone
    assertEquals("plain.._crypt_", Equalize.rcloneSessionName("/plain", ":crypt:"));

    // The listings rclone wrote for a brace-bearing path stay under the name rclone
    // looks for (the rename pass used to move them under the brace-keeping name)
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Path workdir = task.workdir();
    Files.createDirectories(workdir);
    Files.createFile(workdir.resolve("src..bd.path1.lst"));
    Files.createFile(workdir.resolve("src..bd.path2.lst"));
    task.prepareWorkdir("/src", "/b{c}d");
    assertEquals(2, Files.list(workdir).count());
    assertTrue(Files.exists(workdir.resolve("src..bd.path1.lst")));
    assertTrue(Files.exists(workdir.resolve("src..bd.path2.lst")));
    assertTrue(task.resynced());
  }

  @Test
  void equalizeProcessProfilesResolveCorrectly() {
    Equalize def = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    assertEquals(List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient", "--force"), def.processOptions());

    Equalize explicitDefault = new Equalize(manager, source(), destination(), "@default", List.of(), List.of());
    assertEquals(List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient", "--force"), explicitDefault.processOptions());

    Equalize safe = new Equalize(manager, source(), destination(), "@safe", List.of(), List.of());
    assertEquals(List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient"), safe.processOptions());

    def.setProcessOptions("@safe");
    assertEquals(List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient"), def.processOptions());

    def.setProcessOptions("@default");
    assertEquals(List.of("--metadata", "--modify-window", "1s", "--recover", "--resilient", "--force"), def.processOptions());
  }

  @Test
  void massRunParticipationDefaultsAndPersists() {
    var task = new Replicate(manager, source(), destination(), null, List.of(), List.of());
    manager.commit(task);
    // The default: every task participates in the mass runs (the descriptor omits the flag)
    assertTrue(task.isRunnable());
    assertFalse(task.isManual());
    assertNull(task.serialize().get("manual"));

    // The runtime opt-out: the checkbox toggles the execution status without touching
    // the persisted descriptor (the mass run skips the task, the explicit tag runs it)
    task.setRunnable(false);
    assertFalse(task.isRunnable());
    assertFalse(task.isManual());
    assertNull(task.serialize().get("manual"));
    assertFalse(manager.selectTasks(List.of()).containsKey(task.tag()));
    assertTrue(manager.selectTasks(task.tag()).containsKey(task.tag()));

    // The persisted manual flag (set via the dialog): the descriptor carries it and
    // the mass run skips the task
    task.setManual(true);
    assertTrue(task.isManual());
    assertFalse(task.isRunnable());
    assertEquals(Boolean.TRUE, task.serialize().get("manual").asBoolean());
    assertFalse(manager.selectTasks(List.of()).containsKey(task.tag()));

    // The descriptor round-trip: the restored execution status mirrors the persisted flag
    task.setManual(false);
    var restored = (Replicate) Task.restore(manager, task.serialize());
    assertFalse(restored.isManual());
    assertTrue(restored.isRunnable());

    task.setManual(true);
    restored = (Replicate) Task.restore(manager, task.serialize());
    assertTrue(restored.isManual());
    assertFalse(restored.isRunnable());
    assertSame(task, manager.task(task.tag()));
  }


  @Test
  void equalTimestampConflictsPreferTheTombstone() {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    manager.commit(task);

    // The equal-mtime plain copy keeps the registered one: the tie is resolved
    // deterministically instead of by the registration order alone
    Task.restore(manager, task.serialize());
    assertSame(task, manager.task(task.tag()));

    // The equal-mtime tombstoned copy wins: the deletions never lose a tie
    ObjectNode tombstone = task.serialize();
    tombstone.put("deleted", true);
    Task marker = Task.restore(manager, tombstone);
    assertSame(marker, manager.task(task.tag()));
    assertTrue(marker.isDeleted());
  }

  @Test
  void theIncludeCapabilityIsStructural() {
    // The rclone family and the restore tasks carry the include filters
    assertTrue(new Replicate(manager, source(), destination(), null, List.of(), List.of()) instanceof IncludeFilters);
    assertTrue(new Restore(manager, destination(), volumeRestored(), "secret", null, List.of(), List.of()) instanceof IncludeFilters);
    // The backup carries neither the state nor the accessors: the type check decides
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, null, null, List.of());
    assertFalse(backup instanceof IncludeFilters);
  }

  @Test
  void backupIgnoresTheIncludeFiltersCarriedByTheDescriptor() {
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, null, null, List.of());
    // The hand-edited (or legacy) storage descriptor carrying the include filters:
    // the creator holds no such property, so the mapper's lenient unknown-section
    // policy ignores the node - and the next commit heals it out of the storage
    ObjectNode data = backup.serialize();
    ArrayNode legacy = data.putArray("include");
    legacy.add("legacy/**");
    legacy.add("smuggled/**");
    Task restored = Task.restore(manager, data);
    assertInstanceOf(Backup.class, restored);
    // The filters do not round-trip back into the storage
    assertFalse(restored.serialize().has("include"));
  }

  @Test
  void restoreRoundTripsTheIncludeFilters() {
    Restore restore = new Restore(manager, destination(), volumeRestored(), "secret", null, List.of("keep/**"), List.of());
    // Legacy descriptors with both kinds of filters must remain editable.
    restore.setExclude(List.of("skip/**"));
    Task restored = Task.restore(manager, restore.serialize());
    assertInstanceOf(Restore.class, restored);
    assertInstanceOf(IncludeFilters.class, restored);
    assertEquals(List.of("keep/**"), ((IncludeFilters) restored).include());
    assertEquals(List.of("skip/**"), restored.exclude());
  }

  @Test
  void rcloneDeleteCleansUpWorkdirEvenIfMorphed() throws IOException {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Path workdir = task.workdir();
    Files.createDirectories(workdir);
    Files.writeString(workdir.resolve("test.lst"), "dummy content");
    assertTrue(Files.exists(workdir.resolve("test.lst")));

    // 1. Morph to Replicate cleans up old equalize workdir
    Rclone morphed = task.morph("replicate");
    assertFalse(Files.exists(workdir));

    // 2. Re-create workdir and test deleting a non-equalize Rclone task removes it
    Files.createDirectories(workdir);
    Files.writeString(workdir.resolve("test.lst"), "dummy content");
    assertTrue(Files.exists(workdir));

    morphed.delete();
    assertFalse(Files.exists(workdir));
  }

  @Test
  void commandPreviewLeavesTheDiskUntouched() throws IOException {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());

    // The fresh task: the preview builds the command line without creating the workdir
    // ('info task' must stay read-only - the workdir creation, the stale listings'
    // cleanup and the renames ride with the runs only)
    assertEquals(1, task.commands().size());
    assertFalse(Files.exists(task.workdir()));

    // The pre-seeded stale session listings: the preview neither renames nor deletes them
    Path workdir = task.workdir();
    Files.createDirectories(workdir);
    Files.writeString(workdir.resolve("stale-session.path1.lst"), "one");
    Files.writeString(workdir.resolve("stale-session.path2.lst"), "two");
    Files.writeString(workdir.resolve("stale-session.path1.lst-err"), "err");
    task.commands();
    List<String> names = new ArrayList<>();
    try (var stream = Files.list(workdir)) {
      stream.forEach(p -> names.add(p.getFileName().toString()));
    }
    Collections.sort(names);
    assertEquals(List.of("stale-session.path1.lst", "stale-session.path1.lst-err", "stale-session.path2.lst"), names);

    // In contrast, the run preparation renames the listings to the expected session:
    // the fixture proves the preview assertions are live (the files are renamable)
    task.prepareWorkdir("/src", "/dst");
    assertFalse(Files.exists(workdir.resolve("stale-session.path1.lst")));
    boolean renamed = false;
    try (var stream = Files.list(workdir)) {
      renamed = stream.anyMatch(p -> p.getFileName().toString().endsWith(".path1.lst") && !p.getFileName().toString().startsWith("stale-session"));
    }
    assertTrue(renamed);
  }

  @Test
  void sameRepositoryUsesTheFileSystemForTheExistingPaths() throws IOException {
    Path one = Files.createDirectories(dir.resolve("repo-one"));
    Path two = Files.createDirectories(dir.resolve("repo-two"));
    assertFalse(Restic.sameRepository(one.toString(), two.toString()));

    // The textual variants of the same existing directory resolve identically
    assertTrue(Restic.sameRepository(one.toString(), one.resolve("..").resolve(one.getFileName().toString()).toString()));

    // The symlink alias: the file system identity decides, not the textual form
    Path alias = dir.resolve("repo-alias");
    try {
      Files.createSymbolicLink(alias, one);
    } catch (UnsupportedOperationException | IOException e) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "symbolic links are not available: " + e);
    }
    assertTrue(Restic.sameRepository(alias.toString(), one.toString()));

    // The not-yet-created paths fall back to the normalized textual form
    assertFalse(Restic.sameRepository(dir.resolve("ghost-a").toString(), dir.resolve("ghost-b").toString()));
    assertTrue(Restic.sameRepository(dir.resolve("ghost").toString(), dir.resolve("ghost").toString()));

    // The remote protocol specs keep the exact string equality
    assertTrue(Restic.sameRepository("b2:bucket:dir", "b2:bucket:dir"));
    assertFalse(Restic.sameRepository("b2:bucket:dir", "b2:bucket:other"));
  }

  @Test
  void simulatedDeletionKeepsTheWorkdirsAndTheVaultTokens() throws IOException {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Path workdir = task.workdir();
    Files.createDirectories(workdir);
    Files.writeString(workdir.resolve("session.path1.lst"), "listing");
    // The restic task's repository password rides the volume vault after its commit
    manager.backendExecutor(Executor.system(new CommandExecutor() {
      @Override
      public int execute(List<String> command, Path workingDirectory, Map<String, String> environment, java.util.function.Consumer<String> output) {
        return 0;
      }

      @Override
      public Result capture(List<String> command, Path workingDirectory, Map<String, String> environment) {
        return new Result(0, "", "");
      }
    }));
    Backup backup = new Backup(manager, volumeSource(), destination(), "secret", null, null, null, null, List.of());
    manager.commit(backup);
    assertNotNull(volume.readVault(backup.tag()));

    // The simulated deletion touches nothing: the workdir and the vault token survive
    // (the delete commands promise "nothing was written" under --dry-run, and the
    // keyring entries live outside the storages - consuming them is irreversible)
    manager.simulate = true;
    task.delete();
    backup.delete();
    assertTrue(Files.exists(workdir.resolve("session.path1.lst")), "the simulated delete must not destroy the bisync baseline");
    assertNotNull(volume.readVault(backup.tag()), "the simulated delete must not drop the vault token");

    // The real deletion removes both
    manager.simulate = false;
    task.delete();
    backup.delete();
    assertFalse(Files.exists(workdir));
    assertNull(volume.readVault(backup.tag()));
  }

  @Test
  void simulatedFilterChangeKeepsTheBaseline() throws IOException {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Path workdir = task.workdir();
    Files.createDirectories(workdir);
    Files.writeString(workdir.resolve("session.path1.lst"), "listing");
    assertTrue(task.resynced());

    // The simulated modify updates the in-memory filters without destroying the baseline
    manager.simulate = true;
    task.setInclude(List.of("keep/**"));
    assertEquals(List.of("keep/**"), task.include());
    assertTrue(Files.exists(workdir.resolve("session.path1.lst")), "the simulated modify must not destroy the bisync baseline");

    // The real modify invalidates the stale baseline (the following run re-resyncs)
    manager.simulate = false;
    task.setExclude(List.of("drop/**"));
    assertFalse(Files.exists(workdir.resolve("session.path1.lst")));
    assertFalse(task.resynced());
  }

  @Test
  void simulatedMorphKeepsTheEqualizeWorkdir() throws IOException {
    Equalize task = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Path workdir = task.workdir();
    Files.createDirectories(workdir);
    Files.writeString(workdir.resolve("session.path1.lst"), "listing");

    // The simulated morph leaves the baseline in place (mirroring the deferred deletion)
    manager.simulate = true;
    Rclone morphed = task.morph("replicate");
    assertTrue(Files.exists(workdir.resolve("session.path1.lst")), "the simulated morph must not destroy the bisync baseline");

    // The real deletion of the morphed task cleans the workdir up
    manager.simulate = false;
    morphed.delete();
    assertFalse(Files.exists(workdir));
  }

  @Test
  void endpointRelocationEnforcesGuardsMigratesVaultsAndFlushesOldVolumes() throws Exception {
    Path vol2Root = dir.resolve("vol2");
    Files.createDirectories(vol2Root);
    Volume volume2 = Volume.create(manager, vol2Root);
    manager.commit();

    // 1. Copy task moves from volume -> volume2: drops from old volume storage and persists on new
    Copy copy = new Copy(manager,
      Endpoints.parse(manager, ":" + volume.tag() + ":srcA"),
      source(), null, List.of(), List.of());
    manager.commit(copy);

    copy.setEndpoints(Endpoints.parse(manager, ":" + volume2.tag() + ":srcB"), copy.destination());
    manager.commit();

    Manager v1Reload = new Manager().restore(volume.root());
    assertFalse(v1Reload.tasks().containsKey(copy.tag()), "relocated task must be flushed from old volume");
    Manager v2Reload = new Manager().restore(volume2.root());
    assertTrue(v2Reload.tasks().containsKey(copy.tag()), "relocated task must persist on new volume");

    // Reject moving off all volumes
    assertThrows(BitferryError.class, () ->
      copy.setEndpoints(source(), Endpoints.parse(manager, "local:" + dir.resolve("otherLocal"))));

    // Reject colliding with another live task's endpoints
    Copy twin = new Copy(manager,
      Endpoints.parse(manager, ":" + volume.tag() + ":twinSrc"),
      source(), null, List.of(), List.of());
    manager.commit(twin);
    assertThrows(BitferryError.class, () -> copy.setEndpoints(twin.source(), twin.destination()));

    // 2. Backup: source moves across volumes migrating VolumeVault token; destination (repository) is immutable
    Backup backup = new Backup(manager,
      Endpoints.parse(manager, ":" + volume.tag() + ":bsrc"),
      Endpoints.parse(manager, "local:" + dir.resolve("brepo")),
      "bpass", null, null, null, null, null, List.of(), false);
    manager.commit(backup);
    assertNotNull(volume.readVault(backup.tag()));

    assertThrows(BitferryError.class, () ->
      backup.setEndpoints(backup.source(), Endpoints.parse(manager, "local:" + dir.resolve("otherRepo"))));

    backup.setEndpoints(Endpoints.parse(manager, ":" + volume2.tag() + ":bsrc2"), backup.destination());
    manager.commit();
    assertNull(volume.readVault(backup.tag()), "vault token must be removed from old volume");
    assertNotNull(volume2.readVault(backup.tag()), "vault token must migrate to new volume");
    assertEquals("bpass", ((Backup) new Manager().restore(volume2.root()).tasks().get(backup.tag())).password());

    // 3. Restore: destination moves across volumes migrating VolumeVault token; source (repository) is immutable
    Restore restore = new Restore(manager,
      Endpoints.parse(manager, "local:" + dir.resolve("rrepo")),
      Endpoints.parse(manager, ":" + volume.tag() + ":rdst"),
      "rpass", null, List.of(), List.of());
    manager.commit(restore);
    assertThrows(BitferryError.class, () ->
      restore.setEndpoints(Endpoints.parse(manager, "local:" + dir.resolve("otherRepo")), restore.destination()));
    restore.setEndpoints(restore.source(), Endpoints.parse(manager, ":" + volume2.tag() + ":rdst2"));
    manager.commit();
    assertNull(volume.readVault(restore.tag()));
    assertEquals("rpass", ((Restore) new Manager().restore(volume2.root()).tasks().get(restore.tag())).password());

    // 4. Equalize relocation clears stale bisync baseline only outside simulate mode
    Equalize eq = new Equalize(manager,
      Endpoints.parse(manager, ":" + volume.tag() + ":eq1"),
      destination(), null, List.of(), List.of());
    Path eqWorkdir = eq.workdir();
    Files.createDirectories(eqWorkdir);
    Files.writeString(eqWorkdir.resolve("session.path1.lst"), "listing");

    manager.simulate = true;
    eq.setEndpoints(Endpoints.parse(manager, ":" + volume.tag() + ":eq2"), destination());
    assertTrue(Files.exists(eqWorkdir.resolve("session.path1.lst")), "simulation must not delete bisync baseline");

    manager.simulate = false;
    Equalize eqReal = new Equalize(manager,
      Endpoints.parse(manager, ":" + volume.tag() + ":eqReal1"),
      Endpoints.parse(manager, "local:" + dir.resolve("eqRealDst")),
      null, List.of(), List.of());
    Path eqRealWorkdir = eqReal.workdir();
    Files.createDirectories(eqRealWorkdir);
    Files.writeString(eqRealWorkdir.resolve("session.path1.lst"), "listing");
    eqReal.setEndpoints(Endpoints.parse(manager, ":" + volume.tag() + ":eqReal2"), eqReal.destination());
    assertFalse(Files.exists(eqRealWorkdir), "real relocation must remove old bisync baseline");

    // 5. Stale task cannot modify endpoints
    Path v3Root = dir.resolve("vol3");
    Files.createDirectories(v3Root);
    Volume v3 = Volume.create(manager, v3Root);
    Copy willGoStale = new Copy(manager,
      Endpoints.parse(manager, ":" + v3.tag() + ":staleSrc"),
      Endpoints.parse(manager, ":" + volume.tag() + ":staleDst"),
      null, List.of(), List.of());
    manager.commit(willGoStale);
    Manager partial = new Manager().restore(volume.root());
    Task staleTask = partial.tasks().get(willGoStale.tag());
    assertFalse(staleTask.isIntact());
    assertThrows(BitferryError.class, () ->
      staleTask.setEndpoints(staleTask.source(), Endpoints.parse(partial, ":" + volume.tag() + ":otherDst")));
  }

  @Test
  void morphPreservesDefaultProfilesAndStripsBisyncOnlyFlags() {
    Equalize eqDefault = new Equalize(manager, source(), destination(), null, List.of(), List.of());
    Rclone rep = eqDefault.morph(Replicate.OPERATION);
    assertEquals(Rclone.PROCESS.get(null), rep.processOptions());
    assertFalse(rep.processOptions().contains("--recover"));
    assertFalse(rep.processOptions().contains("--resilient"));

    Rclone backToEq = rep.morph(Equalize.OPERATION);
    assertEquals(Equalize.PROCESS.get(null), backToEq.processOptions());

    Equalize eqCustom = new Equalize(manager, source(), destination(), "--metadata,--recover,--bwlimit,1M", List.of(), List.of());
    Rclone copyCustom = eqCustom.morph(Copy.OPERATION);
    assertEquals(List.of("--metadata", "--bwlimit", "1M"), copyCustom.processOptions());
  }

  @Test
  void failedEncryptCallDoesNotClobberPreviousEncryptionAndPristineRelocationSucceeds() throws Exception {
    Path vol2Root = dir.resolve("vol2-pristine");
    Files.createDirectories(vol2Root);
    Volume volume2 = Volume.create(manager, vol2Root);
    manager.commit();

    Copy task = new Copy(manager,
      Endpoints.parse(manager, ":" + volume.tag() + ":src"),
      Endpoints.parse(manager, "local:" + dir.resolve("dst")),
      null, List.of(), List.of());
    task.encrypt("secret", null, null, false);
    assertThrows(BitferryError.class, () -> task.encrypt("", null, null, false));
    assertEquals("encrypt", task.encryption().operation());
    assertEquals("secret", task.encryption().password());

    // Relocating a PRISTINE task with staged credentials across volumes succeeds and commits to the new vault volume
    task.setEndpoints(Endpoints.parse(manager, ":" + volume2.tag() + ":src2"), task.destination());
    manager.commit(task);
    assertNull(volume.readVault(task.tag()));
    assertNotNull(volume2.readVault(task.tag()));
  }

  private static List<String> toStringList(JsonNode node) {
    return Task.strings(node, false);
  }
}
