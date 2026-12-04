package org.bitferry.gui;

import javafx.application.*;
import javafx.scene.*;
import javafx.scene.layout.*;
import javafx.stage.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;

import java.io.*;
import java.net.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

/// Tests for [SingleInstance] locking, loopback activation IPC, stale-endpoint
/// recovery, cross-process lock contention, and [Main#bringToFront].
class SingleInstanceTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);

  @TempDir
  Path tempDir;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the FX toolkit did not start");
    } catch (IllegalStateException ignored) {
      // Already started by another test class in this JVM
    }
  }

  @Test
  void secondaryAcquirerSignalsPrimaryAndReturnsNull() throws Exception {
    CountDownLatch activated = new CountDownLatch(1);
    try (SingleInstance primary = SingleInstance.acquire(tempDir)) {
      assertNotNull(primary);
      assertTrue(Files.isRegularFile(primary.endpointFile()));
      primary.onActivate(activated::countDown);

      assertNull(SingleInstance.acquire(tempDir));
      assertTrue(activated.await(5, TimeUnit.SECONDS), "primary activation callback must fire");
    }
  }

  @Test
  void activationArrivingBeforeHandlerRegistrationIsReplayedOnRegistration() throws Exception {
    try (SingleInstance primary = SingleInstance.acquire(tempDir)) {
      assertNotNull(primary);
      assertNull(SingleInstance.acquire(tempDir));

      AtomicInteger calls = new AtomicInteger();
      primary.onActivate(calls::incrementAndGet);
      assertEquals(1, calls.get());
    }
  }

  @Test
  void invalidActivationTokenIsIgnored() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    CountDownLatch validActivated = new CountDownLatch(1);
    try (SingleInstance primary = SingleInstance.acquire(tempDir)) {
      assertNotNull(primary);
      primary.onActivate(() -> {
        calls.incrementAndGet();
        validActivated.countDown();
      });

      try (Socket raw = new Socket(InetAddress.getLoopbackAddress(), primary.port())) {
        raw.setSoTimeout(1000);
        Writer writer = new OutputStreamWriter(raw.getOutputStream(), StandardCharsets.UTF_8);
        writer.write("wrong-token\n");
        writer.flush();
        BufferedReader reader = new BufferedReader(new InputStreamReader(raw.getInputStream(), StandardCharsets.UTF_8));
        assertNull(reader.readLine());
      }
      assertEquals(0, calls.get());

      assertNull(SingleInstance.acquire(tempDir));
      assertTrue(validActivated.await(5, TimeUnit.SECONDS));
      assertEquals(1, calls.get());
    }
  }

  @Test
  void staleEndpointWithoutLockIsReplacedByNewPrimary() throws Exception {
    Path endpoint = tempDir.resolve("gui.endpoint");
    Files.writeString(endpoint, "99999\nstale-token\n", StandardCharsets.UTF_8);

    CountDownLatch activated = new CountDownLatch(1);
    try (SingleInstance primary = SingleInstance.acquire(tempDir)) {
      assertNotNull(primary);
      primary.onActivate(activated::countDown);

      assertNull(SingleInstance.acquire(tempDir));
      assertTrue(activated.await(5, TimeUnit.SECONDS));
    }
  }

  @Test
  void reacquireSucceedsAfterCloseAndDeletesEndpoint() throws Exception {
    Path endpoint;
    try (SingleInstance first = SingleInstance.acquire(tempDir)) {
      assertNotNull(first);
      endpoint = first.endpointFile();
      assertTrue(Files.isRegularFile(endpoint));
    }
    assertFalse(Files.exists(endpoint));

    try (SingleInstance second = SingleInstance.acquire(tempDir)) {
      assertNotNull(second);
    }
  }

  @Test
  void separateJvmProcessSeesLockAndActivatesPrimary() throws Exception {
    CountDownLatch activated = new CountDownLatch(1);
    try (SingleInstance primary = SingleInstance.acquire(tempDir)) {
      assertNotNull(primary);
      primary.onActivate(activated::countDown);

      String javaExe = ProcessHandle.current().info().command()
          .orElse(Path.of(System.getProperty("java.home"), "bin", "java").toString());
      String classpath = System.getProperty("java.class.path");

      ProcessBuilder pb = new ProcessBuilder(
          javaExe, "-cp", classpath, SecondaryProbe.class.getName(), tempDir.toString());
      pb.redirectErrorStream(true);
      Process child = pb.start();
      String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(child.waitFor(15, TimeUnit.SECONDS), "child probe timed out: " + output);
      assertEquals(0, child.exitValue(), "secondary child must detect primary and exit 0: " + output);
      assertTrue(activated.await(5, TimeUnit.SECONDS), "child launch must activate primary");
    }
  }

  @Test
  void defaultLockDirectoryIsPerUserAndNonBlank() {
    Path dir = SingleInstance.defaultLockDirectory();
    assertNotNull(dir);
    assertFalse(dir.toString().isBlank());
  }

  @Test
  void bringToFrontRestoresIconifiedStage() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        Stage stage = new Stage();
        stage.setScene(new Scene(new Pane(), 200, 100));
        stage.setIconified(true);
        Main.bringToFront(stage);
        assertFalse(stage.isIconified());
        assertTrue(stage.isShowing());
        stage.close();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  /// Child-process helper launched by [separateJvmProcessSeesLockAndActivatesPrimary].
  public static final class SecondaryProbe {
    public static void main(String[] args) throws Exception {
      SingleInstance acquired = SingleInstance.acquire(Path.of(args[0]));
      if (acquired != null) {
        acquired.close();
        System.exit(2);
      }
    }
  }
}
