package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import static org.junit.jupiter.api.Assertions.*;

/// The endpoint specifier built by the task form controller's smart browse button:
/// resolves right away to the concrete endpoint specifier — `:tag:path` when
/// encompassed by a registered volume, or `local:<path>` outside all volumes.
class EndpointSpecifierTest {

  @TempDir
  Path dir;

  Manager manager;
  Volume outer;
  Volume inner;

  @BeforeEach
  void setUp() throws Exception {
    manager = new Manager();
    Files.createDirectories(dir.resolve("outer"));
    outer = Volume.create(manager, dir.resolve("outer"));
    // The nested volume: the most concrete encompassing volume must win
    Files.createDirectories(dir.resolve("outer").resolve("nested"));
    inner = Volume.create(manager, dir.resolve("outer").resolve("nested"));
  }

  @Test
  void encompassedDirectoriesResolveIntoVolumeForm() {
    Path inside = dir.resolve("outer").resolve("data");
    String specifier = TaskFormController.endpointSpecifier(manager, inside);
    assertEquals(":" + outer.tag() + ":data", specifier);
    assertEquals(
      manager.endpoint(Bitferry.canonicalize(inside)).describe(),
      Endpoints.parse(manager, specifier).describe());
  }

  @Test
  void encompassedVolumeRootResolvesIntoEmptySubpathForm() {
    Path root = dir.resolve("outer");
    String specifier = TaskFormController.endpointSpecifier(manager, root);
    assertEquals(":" + outer.tag() + ":", specifier);
    VolumeEndpoint endpoint = (VolumeEndpoint) Endpoints.parse(manager, specifier);
    assertEquals(outer.tag(), endpoint.vtag());
  }

  @Test
  void nestedVolumesResolveIntoTheMostConcreteOne() {
    Path inside = dir.resolve("outer").resolve("nested").resolve("data");
    String specifier = TaskFormController.endpointSpecifier(manager, inside);
    assertEquals(":" + inner.tag() + ":data", specifier);
    VolumeEndpoint endpoint = (VolumeEndpoint) Endpoints.parse(manager, specifier);
    assertEquals(inner.tag(), endpoint.vtag());
  }

  @Test
  void outsideDirectoriesResolveIntoTheLocalForm() {
    Path outside = dir.resolve("plain");
    String specifier = TaskFormController.endpointSpecifier(manager, outside);
    assertEquals("local:" + Bitferry.canonicalize(outside), specifier);
    assertInstanceOf(LocalEndpoint.class, Endpoints.parse(manager, specifier));
  }

  @Test
  void volumeSpecifierInsideSelectedVolumeResolvesToTagForm() {
    Path inside = dir.resolve("outer").resolve("data");
    String specifier = TaskFormController.volumeSpecifier(outer, inside);
    assertEquals(":" + outer.tag() + ":data", specifier);
    VolumeEndpoint endpoint = (VolumeEndpoint) Endpoints.parse(manager, specifier);
    assertEquals(outer.tag(), endpoint.vtag());
  }

  @Test
  void volumeSpecifierAtVolumeRootResolvesToEmptySubpath() {
    Path root = dir.resolve("outer");
    String specifier = TaskFormController.volumeSpecifier(outer, root);
    assertEquals(":" + outer.tag() + ":", specifier);
    VolumeEndpoint endpoint = (VolumeEndpoint) Endpoints.parse(manager, specifier);
    assertEquals(outer.tag(), endpoint.vtag());
  }

  @Test
  void volumeSpecifierNavigatedToSiblingVolumeReturnsNull() throws Exception {
    Files.createDirectories(dir.resolve("sibling"));
    Volume.create(manager, dir.resolve("sibling"));
    Path siblingData = dir.resolve("sibling").resolve("sub");
    // User selected 'outer', so navigating into 'sibling/sub' must not leak into 'sibling'
    String specifier = TaskFormController.volumeSpecifier(outer, siblingData);
    assertNull(specifier);
  }

  @Test
  void volumeSpecifierOutsideAllVolumesReturnsNull() {
    Path outside = dir.resolve("plain");
    // Does not silently fall back to local: returns null so browseVolume can warn and reject
    String specifier = TaskFormController.volumeSpecifier(outer, outside);
    assertNull(specifier);
  }
}
