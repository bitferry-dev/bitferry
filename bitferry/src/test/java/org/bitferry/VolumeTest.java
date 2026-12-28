package org.bitferry;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import tools.jackson.databind.*;
import static org.junit.jupiter.api.Assertions.*;
import java.time.OffsetDateTime;
import org.bitferry.endpoint.VolumeEndpoint;

class VolumeTest {

  @TempDir
  Path dir;

  @Test
  void newVolumeIsRegisteredAndCommitted() throws IOException {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    assertTrue(manager.volumes().containsKey(volume.tag()));
    manager.commit();
    Path storage = dir.resolve("volume").resolve(Bitferry.STORAGE);
    assertTrue(Files.isRegularFile(storage));
    JsonNode data = Storage.readJson(storage);
    // The storage format version is tagged 0
    assertEquals("0", data.get("bitferry").asString());
    assertEquals(volume.tag(), data.get("volume").asString());
    assertTrue(data.has("modified"));
    // No tasks and no vault entries yet: the empty sections are omitted
    assertFalse(data.has("tasks"));
    assertFalse(data.has("vault"));
  }

  @Test
  void volumeSurvivesTheManagerRoundTrip() throws IOException {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    manager.commit();

    Manager restored = new Manager();
    restored.restore(List.of(dir.resolve("volume")));
    assertTrue(restored.volumes().containsKey(volume.tag()));
    Volume copy = restored.volumes().get(volume.tag());
    assertEquals(volume.tag(), copy.tag());
    assertEquals(volume.root(), copy.root());
    assertFalse(copy.isModified());
  }

  @Test
  void refusedToOverwriteForeignStorage() throws IOException {
    Path root = dir.resolve("occupied");
    Files.createDirectories(root);
    Files.writeString(root.resolve(Bitferry.STORAGE), "{}");
    Manager manager = new Manager();
    assertThrows(BitferryError.class, () -> Volume.create(manager, root));
    // The refused volume registers nothing: it leaves the manager clean
    // (no refused volume stays registered re-failing every following commit)
    assertTrue(manager.volumes().isEmpty());
    assertDoesNotThrow(() -> manager.commit());
    // The explicit force overcomes the refusal on the re-created volume
    manager.force = true;
    Volume forced = Volume.create(manager, root);
    assertTrue(Files.isRegularFile(root.resolve(Bitferry.STORAGE)));
    assertNotEquals("{}", Files.readString(root.resolve(Bitferry.STORAGE)));
  }

  @Test
  void failedCreationRegistersNothing() throws IOException {
    // The failure injection parks a directory at the intermediate image path: the
    // atomic write fails on every platform (EISDIR) - the directory read-only flag
    // is a POSIX-only mechanism (a no-op for the child creation on Windows)
    // WINDOWS: confirm this test goes green there (the open-on-a-directory failure
    // mode, and the empty '~' directory cleanup in the temp dir)
    Path blockedRoot = dir.resolve("blocked");
    Files.createDirectories(blockedRoot);
    Files.createDirectories(blockedRoot.resolve(Bitferry.STORAGE_IMAGE));
    Manager manager = new Manager();
    assertThrows(BitferryError.class, () -> Volume.create(manager, blockedRoot));
    // The volume whose initial creation failed registers nothing in the manager
    assertTrue(manager.volumes().isEmpty());
    assertTrue(manager.liveVolumes().isEmpty());
    assertDoesNotThrow(() -> manager.commit());
  }

  @Test
  void simulationModeWritesNothing() {
    Manager manager = new Manager();
    manager.simulate = true;
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    manager.commit();
    assertFalse(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));
    assertTrue(manager.liveVolumes().containsKey(volume.tag()));
  }

  @Test
  void creationRefusesTheRootThatForbidsFileCreation() throws IOException {
    // The root permitting directory creation while refusing file creation (the
    // restricted drive roots, the managed shares): the storage write would fail
    // mid-commit, so the creation probe refuses upfront with the actionable message
    Path restrictedRoot = Files.createDirectories(dir.resolve("restricted-root"));
    AclFileAttributeView view = Files.getFileAttributeView(restrictedRoot, AclFileAttributeView.class);
    boolean aclApplied = false;
    if (view != null) {
      try {
        List<AclEntry> acl = new ArrayList<>(view.getAcl());
        acl.add(0, AclEntry.newBuilder()
          .setType(AclEntryType.DENY)
          .setPrincipal(view.getOwner())
          .setPermissions(AclEntryPermission.ADD_FILE, AclEntryPermission.WRITE_DATA)
          .build());
        view.setAcl(acl);
        // Verify the denial took (the file systems silently ignoring the entry
        // must not turn the probe assertion into a false pass)
        Files.createDirectories(restrictedRoot.resolve("directories-are-fine"));
        try (var out = Files.newOutputStream(restrictedRoot.resolve("file-creation-denied"))) {
          out.write(1);
        }
        aclApplied = Files.notExists(restrictedRoot.resolve("file-creation-denied"));
      } catch (IOException ignored) {
        // The ACL machinery unsupported or the denial ineffective: the probe goes untested here
      }
    }
    Assumptions.assumeTrue(aclApplied, "the file-creation ACL denial is not supported on this file system");

    Manager manager = new Manager();
    BitferryError e = assertThrows(BitferryError.class, () -> Volume.create(manager, restrictedRoot));
    assertTrue(e.getMessage().contains("denies file creation"), () -> e.getMessage());
    assertTrue(manager.volumes().isEmpty(), "the failed creation registers nothing");
    // The directory creation stays permitted (the restriction is file-creation
    // specific), the probe residue cleaned
    assertTrue(Files.isDirectory(restrictedRoot.resolve("directories-are-fine")));
    assertFalse(Files.exists(restrictedRoot.resolve(Bitferry.STORAGE_PROBE)));
  }

  @Test
  void simulationConsumesNoDurableBookkeeping() throws IOException, InterruptedException {
    Manager manager = new Manager();
    manager.simulate = true;
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    manager.commit();
    assertFalse(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));
    // The simulation leaves the write pending: a following real commit materializes it
    assertTrue(volume.isModified());
    OffsetDateTime simulated = volume.mtime();
    // The microsecond-truncated mtimes: a clock step guarantees the real commit
    // lands on a distinguishable timestamp on the fast machines
    Thread.sleep(2);
    manager.simulate = false;
    manager.commit();
    assertTrue(Files.isRegularFile(dir.resolve("volume").resolve(Bitferry.STORAGE)));
    assertFalse(volume.isModified());
    assertNotEquals(simulated, volume.mtime());
    // Persisted descriptor mtime must match the commit timestamp, not the stale pre-commit mtime
    Manager reloaded = new Manager().restore(List.of(dir.resolve("volume")));
    assertEquals(volume.mtime().toInstant(), reloaded.volume(volume.tag()).mtime().toInstant());
  }

  @Test
  void simulatedDeletionStaysPendingUntilTheRealCommit() throws IOException {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    manager.commit();
    assertTrue(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));

    manager.simulate = true;
    volume.delete();
    manager.commit();
    // The simulated deletion removes nothing and stays pending
    assertTrue(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));
    assertTrue(volume.isLive());

    manager.simulate = false;
    manager.commit();
    assertFalse(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));
    assertFalse(volume.isLive());
  }

  @Test
  void deletionRemovesTheStorage() throws IOException {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    manager.commit();
    assertTrue(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));

    volume.delete();
    manager.commit();
    assertFalse(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE)));
    assertFalse(Files.exists(dir.resolve("volume").resolve(Bitferry.STORAGE_IMAGE)));
    assertFalse(volume.isLive());
    assertFalse(manager.liveVolumes().containsKey(volume.tag()));
  }


  @Test
  void corruptedStorageIsReported() throws IOException {
    Path root = dir.resolve("broken");
    Files.createDirectories(root);
    Files.writeString(root.resolve(Bitferry.STORAGE), "{ truncated");
    Manager manager = new Manager();
    assertThrows(BitferryError.class, () -> Volume.restore(manager, root));
  }

  @Test
  void unsupportedStorageVersionIsReported() throws IOException {
    Path root = dir.resolve("future");
    Files.createDirectories(root);
    Files.writeString(root.resolve(Bitferry.STORAGE), "{\"bitferry\": \"8\", \"volume\": \"e42f2d8c\", \"modified\": \"2026-01-01T00:00:00+00:00\"}");
    Manager manager = new Manager();
    BitferryError error = assertThrows(BitferryError.class, () -> Volume.restore(manager, root));
    assertTrue(error.getMessage().toLowerCase().contains("unsupported volume storage version 8"));
  }

  @Test
  void missingStorageVersionIsReported() throws IOException {
    Path root = dir.resolve("missing-ver");
    Files.createDirectories(root);
    Files.writeString(root.resolve(Bitferry.STORAGE), "{\"volume\": \"e42f2d8c\", \"modified\": \"2026-01-01T00:00:00+00:00\"}");
    Manager manager = new Manager();
    BitferryError error = assertThrows(BitferryError.class, () -> Volume.restore(manager, root));
    assertTrue(error.getMessage().toLowerCase().contains("missing volume storage version property 'bitferry'"));
  }

  @Test
  void nonObjectStorageIsReported() throws IOException {
    Path root = dir.resolve("non-object");
    Files.createDirectories(root);
    Files.writeString(root.resolve(Bitferry.STORAGE), "[\"not an object\"]");
    Manager manager = new Manager();
    BitferryError error = assertThrows(BitferryError.class, () -> Volume.restore(manager, root));
    assertTrue(error.getMessage().toLowerCase().contains("invalid volume storage descriptor: expected a json object"));
  }

  @Test
  void endpointResolutionCoversTheVolumeScopeOnly() {
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));
    var endpoint = assertInstanceOf(VolumeEndpoint.class,
      volume.endpoint(dir.resolve("volume").resolve("sub")));
    assertEquals(volume.tag(), endpoint.vtag());
    assertThrows(BitferryError.class, () -> volume.endpoint(dir.resolve("elsewhere")));
    assertThrows(BitferryError.class, () -> manager.endpoint(dir.resolve("elsewhere")));
  }

  @Test
  void deadVolumeIsNotIntactForVolumeEndpointAndDeferredCreationGuardsExistingStorage() throws IOException {
    Manager manager = new Manager();
    manager.simulate = true;
    Path volRoot = dir.resolve("deferred-vol");
    Volume volume = Volume.create(manager, volRoot);
    assertFalse(Files.exists(volRoot.resolve(Bitferry.STORAGE)));

    // If a foreign .bitferry appears before the real commit, PRISTINE overwrite guard still blocks it
    Files.createDirectories(volRoot);
    Files.writeString(volRoot.resolve(Bitferry.STORAGE), "{\"bitferry\": \"1\", \"volume\": \"aaaaaaaa\", \"modified\": \"2026-01-01T00:00:00+00:00\"}");
    manager.simulate = false;
    assertThrows(BitferryError.class, manager::commit);
    Files.delete(volRoot.resolve(Bitferry.STORAGE));

    // Real commit materializes and transitions to LIVE, and DEAD volumes are no longer intact in VolumeEndpoint
    manager.commit();
    assertTrue(volume.isLive());
    assertTrue(Files.isRegularFile(volRoot.resolve(Bitferry.STORAGE)));
    var endpoint = volume.endpoint(volRoot.resolve("sub"));
    assertTrue(endpoint.isIntact());
    volume.delete();
    manager.commit();
    assertFalse(volume.isLive());
    assertFalse(endpoint.isIntact());
  }
}
