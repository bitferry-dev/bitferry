package org.bitferry.endpoint;

import org.bitferry.*;
import org.bitferry.task.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class EndpointChainTest {

  @TempDir
  Path dir;

  private Manager manager;
  private Volume srcVolume;
  private Volume dstVolume;

  @BeforeEach
  void setUp() throws Exception {
    manager = new Manager();
    srcVolume = Volume.create(manager, Files.createDirectories(dir.resolve("src-vol")));
    dstVolume = Volume.create(manager, Files.createDirectories(dir.resolve("dst-vol")));
  }

  @Test
  void resolvesSourceAndDestinationWithAliasesAndPartialTags() throws Exception {
    Path srcDir = Files.createDirectories(srcVolume.root().resolve("photos"));
    Path dstDir = Files.createDirectories(dir.resolve("plain-dst"));
    Copy copy = new Copy(manager,
      new VolumeEndpoint(manager, srcVolume.tag(), "photos"),
      new LocalEndpoint(dstDir),
      null, List.of(), List.of());
    manager.registerTask(copy);

    String prefix = copy.tag().substring(0, 4);
    EndpointChain.Resolved fromSrc = EndpointChain.resolve(manager, "@" + prefix + ":src", EndpointChain.Side.DESTINATION);
    assertTrue(fromSrc.isChained());
    assertEquals(copy, fromSrc.donor());
    assertEquals(EndpointChain.Side.SOURCE, fromSrc.donorSide());
    assertInstanceOf(VolumeEndpoint.class, fromSrc.endpoint());
    assertEquals("photos", ((VolumeEndpoint) fromSrc.endpoint()).path());
    assertNull(fromSrc.borrowed());

    EndpointChain.Resolved fromDst = EndpointChain.resolve(manager, "@" + copy.tag() + ":destination", EndpointChain.Side.SOURCE);
    assertInstanceOf(LocalEndpoint.class, fromDst.endpoint());
    assertEquals(Bitferry.canonicalize(dstDir), ((LocalEndpoint) fromDst.endpoint()).root());
    assertNull(fromDst.borrowed());

    // Endpoints.parse also resolves @tag:side
    Endpoint parsed = Endpoints.parse(manager, "@" + prefix + ":dst");
    assertEquals(Bitferry.canonicalize(dstDir), ((LocalEndpoint) parsed).root());
  }

  @Test
  void borrowsRcloneCryptSettingsFromEncryptedEndOnly() throws Exception {
    Path encDir = Files.createDirectories(dstVolume.root().resolve("enc"));
    Replicate rep = new Replicate(manager,
      new VolumeEndpoint(manager, srcVolume.tag(), "plain"),
      new VolumeEndpoint(manager, dstVolume.tag(), "enc"),
      null, List.of(), List.of());
    rep.encrypt("crypt-pw", "crypt-salt", Rclone.Encryption.options("@extended"), false);
    manager.registerTask(rep);

    // Chaining the encrypted destination as a new task's source borrows decrypt mode + secrets
    EndpointChain.Resolved asSource = EndpointChain.resolve(manager, "@" + rep.tag() + ":dst", EndpointChain.Side.SOURCE);
    assertNotNull(asSource.borrowed());
    assertEquals("rclone", asSource.borrowed().backend());
    assertEquals("decrypt", asSource.borrowed().encryptionMode());
    assertEquals(Rclone.Encryption.options("@extended"), asSource.borrowed().options());
    assertEquals("crypt-pw", asSource.borrowed().password());
    assertEquals("crypt-salt", asSource.borrowed().salt());
    assertFalse(asSource.borrowed().keyring());

    // Chaining the encrypted destination as another task's destination borrows encrypt mode
    EndpointChain.Resolved asDest = EndpointChain.resolve(manager, "@" + rep.tag() + ":destination", EndpointChain.Side.DESTINATION);
    assertEquals("encrypt", asDest.borrowed().encryptionMode());

    // Chaining the unencrypted source borrows nothing
    EndpointChain.Resolved plainSrc = EndpointChain.resolve(manager, "@" + rep.tag() + ":source", EndpointChain.Side.SOURCE);
    assertNull(plainSrc.borrowed());
  }

  @Test
  void borrowsResticRepositorySettingsAndBackupScope() throws Exception {
    Path repoDir = Files.createDirectories(dir.resolve("repo"));
    Backup backup = new Backup(manager,
      new VolumeEndpoint(manager, srcVolume.tag(), "data"),
      new LocalEndpoint(repoDir),
      "repo-secret", null, null, null, null, null, null, List.of(), false);
    manager.registerTask(backup);

    EndpointChain.Resolved fromRepo = EndpointChain.resolve(manager, "@" + backup.tag() + ":dst", EndpointChain.Side.SOURCE);
    assertNotNull(fromRepo.borrowed());
    assertEquals("restic", fromRepo.borrowed().backend());
    assertEquals("repo-secret", fromRepo.borrowed().password());
    assertEquals(backup.tag(), fromRepo.borrowed().snapshotScope());
    assertFalse(fromRepo.borrowed().keyring());

    // Source of backup is plain data, not a repository
    assertNull(EndpointChain.resolve(manager, "@" + backup.tag() + ":src", EndpointChain.Side.SOURCE).borrowed());
  }

  @Test
  void staleTaskEndpointCanStillBeChainedEvenWhenVaultIsOffline() throws Exception {
    Path srcData = Files.createDirectories(srcVolume.root().resolve("data"));
    Path dstData = Files.createDirectories(dstVolume.root().resolve("replica"));
    Copy copy = new Copy(manager,
      new VolumeEndpoint(manager, srcVolume.tag(), "data"),
      new VolumeEndpoint(manager, dstVolume.tag(), "replica"),
      null, List.of(), List.of());
    manager.registerTask(copy);
    manager.commit();

    // Restore only dstVolume: srcVolume is absent, so the task is stale (!isIntact())
    Manager partial = new Manager().restore(dstVolume.root());
    Task stale = partial.tasks().get(copy.tag());
    assertNotNull(stale);
    assertFalse(stale.isIntact());

    EndpointChain.Resolved resolved = EndpointChain.resolve(partial, "@" + copy.tag() + ":src", EndpointChain.Side.SOURCE);
    assertTrue(resolved.isChained());
    assertInstanceOf(VolumeEndpoint.class, resolved.endpoint());
    assertEquals(srcVolume.tag(), ((VolumeEndpoint) resolved.endpoint()).vtag());
    assertEquals("data", ((VolumeEndpoint) resolved.endpoint()).path());
  }
}
