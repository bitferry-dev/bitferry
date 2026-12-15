package org.bitferry;

import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class AnsiFormatTest {

  @TempDir
  Path dir;

  @Test
  void tagFormatting() {
    assertEquals("", AnsiFormat.tag(null));
    assertEquals("\u001B[36mabcd1234\u001B[0m", AnsiFormat.tag("abcd1234"));
  }

  @Test
  void staleTagFormatting() {
    assertEquals("", AnsiFormat.staleTag(null));
    assertEquals("\u001B[1;31mdeadbeef\u001B[0m", AnsiFormat.staleTag("deadbeef"));
  }

  @Test
  void pathFormatting() {
    assertEquals("", AnsiFormat.path(null));
    // The expected value rides a platform-native path: the POSIX-looking literals
    // would render with the backslashes (and the drive prefix) on Windows
    // WINDOWS: confirm these go green there (the drive-prefix rendering, the
    // canonicalized LocalEndpoint roots)
    Path store = dir.resolve("data").resolve("store");
    assertEquals("\u001B[34m" + store + "\u001B[0m", AnsiFormat.path(store));
    assertEquals("\u001B[34m/data/store\u001B[0m", AnsiFormat.path("/data/store"));
  }

  @Test
  void operationFormatting() {
    assertEquals("", AnsiFormat.operation(null));
    assertEquals("\u001B[1mreplicate\u001B[0m", AnsiFormat.operation("replicate"));
  }

  @Test
  void directorFormatting() {
    assertEquals("", AnsiFormat.director(null));
    assertEquals("\u001B[32m→\u001B[0m", AnsiFormat.director("-->"));
    assertEquals("\u001B[33m↔\u001B[0m", AnsiFormat.director("<->"));
  }

  @Test
  void directorDisplayForm() {
    assertNull(Task.displayDirector(null));
    assertEquals("→", Task.displayDirector("-->"));
    assertEquals("↔", Task.displayDirector("<->"));
    assertEquals("custom", Task.displayDirector("custom"));
  }

  @Test
  void picocliMarkupFlavor() throws IOException {
    // The expected value rides the endpoint's post-canonicalization root: the
    // POSIX-looking literals would render with the backslashes (and the drive
    // prefix) on Windows
    LocalEndpoint local = new LocalEndpoint(dir.resolve("local").resolve("path"));
    assertEquals("@|blue " + local.root() + "|@", AnsiFormat.endpoint(local, AnsiFormat.Markup.PICOCLI));

    Manager manager = new Manager();
    Volume vol = Volume.create(manager, dir.resolve("vol"));

    // Intact volume endpoint
    VolumeEndpoint intact = new VolumeEndpoint(manager, vol.tag(), "backup");
    assertEquals(":@|cyan " + vol.tag() + "|@:backup", AnsiFormat.endpoint(intact, AnsiFormat.Markup.PICOCLI));

    // Stale volume endpoint (vol not registered in a fresh manager)
    Manager freshManager = new Manager();
    VolumeEndpoint stale = new VolumeEndpoint(freshManager, vol.tag(), "backup");
    assertEquals(":{@|bold,red " + vol.tag() + "|@}:backup", AnsiFormat.endpoint(stale, AnsiFormat.Markup.PICOCLI));

    assertEquals("@|green →|@", AnsiFormat.director("-->", AnsiFormat.Markup.PICOCLI));
    assertEquals("@|yellow ↔|@", AnsiFormat.director("<->", AnsiFormat.Markup.PICOCLI));
  }

  @Test
  void endpointFormatting() throws IOException {
    assertEquals("", AnsiFormat.endpoint(null));

    LocalEndpoint local = new LocalEndpoint(dir.resolve("local").resolve("path"));
    assertEquals("\u001B[34m" + local.root() + "\u001B[0m", AnsiFormat.endpoint(local));

    Manager manager = new Manager();
    Volume vol = Volume.create(manager, dir.resolve("vol"));

    // Intact volume endpoint
    VolumeEndpoint intact = new VolumeEndpoint(manager, vol.tag(), "backup");
    assertEquals(":\u001B[36m" + vol.tag() + "\u001B[0m:backup", AnsiFormat.endpoint(intact));

    // Stale volume endpoint (vol not registered in a fresh manager)
    Manager freshManager = new Manager();
    VolumeEndpoint stale = new VolumeEndpoint(freshManager, vol.tag(), "backup");
    assertEquals(":{\u001B[1;31m" + vol.tag() + "\u001B[0m}:backup", AnsiFormat.endpoint(stale));
  }

  @Test
  void taskFormatting() throws IOException {
    assertEquals("", AnsiFormat.task(null));

    Manager manager = new Manager();
    Volume vol1 = Volume.create(manager, dir.resolve("v1"));
    Volume vol2 = Volume.create(manager, dir.resolve("v2"));

    Task copyTask = new Copy(manager,
      Endpoints.parse(manager, ":" + vol1.tag() + ":src"),
      Endpoints.parse(manager, ":" + vol2.tag() + ":dst"),
      null, List.of(), List.of());

    String formattedCopy = AnsiFormat.task(copyTask);
    assertTrue(formattedCopy.contains("\u001B[1mcopy\u001B[0m"));
    assertTrue(formattedCopy.contains(":\u001B[36m" + vol1.tag() + "\u001B[0m:src"));
    assertTrue(formattedCopy.contains("\u001B[32m→\u001B[0m"));
    assertTrue(formattedCopy.contains(":\u001B[36m" + vol2.tag() + "\u001B[0m:dst"));

    Task eqTask = new Equalize(manager,
      Endpoints.parse(manager, ":" + vol1.tag() + ":src"),
      Endpoints.parse(manager, ":" + vol2.tag() + ":dst"),
      null, List.of(), List.of());

    String formattedEq = AnsiFormat.task(eqTask);
    assertTrue(formattedEq.contains("\u001B[33m↔\u001B[0m"));
  }

  @Test
  void tasksSummaryFormatting() throws IOException {
    assertEquals("0 tasks", AnsiFormat.tasksSummary(null));

    Manager manager = new Manager();
    assertEquals("0 tasks", AnsiFormat.tasksSummary(manager));

    Volume vol1 = Volume.create(manager, dir.resolve("v1"));
    Volume vol2 = Volume.create(manager, dir.resolve("v2"));

    // 1 intact task
    manager.registerTask(new Copy(manager,
      Endpoints.parse(manager, ":" + vol1.tag() + ":"),
      Endpoints.parse(manager, ":" + vol2.tag() + ":"),
      null, List.of(), List.of()));

    String summary1 = AnsiFormat.tasksSummary(manager);
    assertEquals("1 task (\u001B[32m1 intact\u001B[0m)", summary1);

    // Add a stale task (referring to non-existent volume)
    Manager freshManager = new Manager();
    Volume.create(freshManager, dir.resolve("f1")); // only one volume
    // Copy the task into freshManager
    Task staleTask = new Copy(freshManager,
      new VolumeEndpoint(freshManager, "deadbeef", "."),
      new VolumeEndpoint(freshManager, "feedface", "."),
      null, List.of(), List.of());
    freshManager.registerTask(staleTask);

    String summaryStale = AnsiFormat.tasksSummary(freshManager);
    assertEquals("1 task (0 intact, \u001B[1;31m1 stale\u001B[0m)", summaryStale);
  }

  @Test
  void countMatchesTheNounToTheNumber() {
    assertEquals("0 tasks", AnsiFormat.count(0, "task"));
    assertEquals("1 task", AnsiFormat.count(1, "task"));
    assertEquals("2 tasks", AnsiFormat.count(2, "task"));
    assertEquals("1 volume", AnsiFormat.count(1, "volume"));
  }

  @Test
  void messageAlertColors() {
    assertEquals("", AnsiFormat.error(null));
    assertEquals("\u001B[31mfailure\u001B[0m", AnsiFormat.error("failure"));

    assertEquals("", AnsiFormat.warning(null));
    assertEquals("\u001B[33mcaution\u001B[0m", AnsiFormat.warning("caution"));

    assertEquals("", AnsiFormat.success(null));
    assertEquals("\u001B[32mdone\u001B[0m", AnsiFormat.success("done"));
  }

  @Test
  void strippingAnsiCodes() {
    assertNull(AnsiFormat.strip(null));
    assertEquals("", AnsiFormat.strip(""));
    assertEquals("plain text", AnsiFormat.strip("plain text"));
    assertEquals("colorized text with tag abcd1234 and /path",
      AnsiFormat.strip("colorized text with tag \u001B[36mabcd1234\u001B[0m and \u001B[34m/path\u001B[0m"));
  }
}
