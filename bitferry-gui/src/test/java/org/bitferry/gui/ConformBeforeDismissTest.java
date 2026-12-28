package org.bitferry.gui;

import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.scene.Cursor;
import javafx.scene.control.*;
import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import org.junit.jupiter.api.*;

import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import javafx.scene.Scene;

/// The async conformance guard in [Dialogs#conformBeforeDismiss]: when a task dialog
/// is showing, backend probes run off the FX thread while disabling the dialog and
/// showing the wait cursor, closing with the OK result on success or surfacing the
/// validation alert and keeping the dialog open on failure.
class ConformBeforeDismissTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static Manager manager;
  private static Volume volume;

  private Consumer<Alert> originalAlertSink;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);

    manager = new Manager();
    volume = Volume.create(manager, Files.createTempDirectory("bitferry-conform-vol").resolve("volume"));
  }

  @BeforeEach
  void saveAlertSink() {
    originalAlertSink = Dialogs.alertSink;
  }

  @AfterEach
  void restoreAlertSink() {
    Dialogs.alertSink = originalAlertSink;
  }

  private static Task probingTask(Runnable probe) {
    return new Copy(manager,
      new VolumeEndpoint(manager, volume.tag(), "src"),
      new LocalEndpoint(volume.root().resolve("dst")),
      null, List.of(), List.of()) {
      @Override
      public void conform() {
        probe.run();
      }
    };
  }

  private static void runFx(Runnable action) throws Exception {
    if (Platform.isFxApplicationThread()) {
      action.run();
      return;
    }
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        action.run();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS), "FX action timed out");
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void passingProbeRunsOffFxThreadAndDismissesWithOk() throws Exception {
    AppContext context = new AppContext();
    CountDownLatch probeStarted = new CountDownLatch(1);
    CountDownLatch allowProbeFinish = new CountDownLatch(1);
    AtomicBoolean ranOnFx = new AtomicBoolean(true);

    Task candidate = probingTask(() -> {
      ranOnFx.set(Platform.isFxApplicationThread());
      probeStarted.countDown();
      try {
        assertTrue(allowProbeFinish.await(10, TimeUnit.SECONDS));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    });

    AtomicReference<Dialog<ButtonType>> dialogRef = new AtomicReference<>();
    runFx(() -> {
      Dialog<ButtonType> dialog = new Dialog<>();
      dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
      Button ok = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
      ok.addEventFilter(ActionEvent.ACTION, event ->
        Dialogs.conformBeforeDismiss(context, dialog, ButtonType.OK, candidate, event));
      dialogRef.set(dialog);
      dialog.show();
      ok.fire();
    });

    assertTrue(probeStarted.await(10, TimeUnit.SECONDS), "probe must start off FX thread");
    assertFalse(ranOnFx.get(), "conform() must not run on the FX Application Thread");

    AtomicReference<Scene> sceneRef = new AtomicReference<>();
    runFx(() -> {
      Dialog<ButtonType> dialog = dialogRef.get();
      assertTrue(dialog.isShowing(), "dialog stays open while probe is in flight");
      assertTrue(dialog.getDialogPane().isDisable(), "dialog pane is disabled while probing");
      Scene scene = dialog.getDialogPane().getScene();
      sceneRef.set(scene);
      assertEquals(Cursor.WAIT, scene.getCursor());
    });

    allowProbeFinish.countDown();
    context.operations().submit(() -> null).get(10, TimeUnit.SECONDS);

    runFx(() -> {
      Dialog<ButtonType> dialog = dialogRef.get();
      assertFalse(dialog.isShowing(), "dialog must close after passing probe");
      assertEquals(ButtonType.OK, dialog.getResult());
      assertFalse(dialog.getDialogPane().isDisable());
      assertNotEquals(Cursor.WAIT, sceneRef.get().getCursor());
    });
  }

  @Test
  void failingProbeRunsOffFxThreadShowsAlertAndKeepsDialogOpen() throws Exception {
    AppContext context = new AppContext();
    List<Alert> alerts = Collections.synchronizedList(new ArrayList<>());
    CountDownLatch alertShown = new CountDownLatch(1);
    Dialogs.alertSink = alert -> {
      alerts.add(alert);
      alertShown.countDown();
    };

    AtomicBoolean ranOnFx = new AtomicBoolean(true);
    Task candidate = probingTask(() -> {
      ranOnFx.set(Platform.isFxApplicationThread());
      throw new BitferryError("Simulated probe failure");
    });

    AtomicReference<Dialog<ButtonType>> dialogRef = new AtomicReference<>();
    try {
      runFx(() -> {
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        Button ok = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
        ok.addEventFilter(ActionEvent.ACTION, event ->
          Dialogs.conformBeforeDismiss(context, dialog, ButtonType.OK, candidate, event));
        dialogRef.set(dialog);
        dialog.show();
        ok.fire();
      });

      assertTrue(alertShown.await(10, TimeUnit.SECONDS), "validation alert must be shown");
      assertFalse(ranOnFx.get(), "conform() must not run on the FX Application Thread");
      assertEquals(1, alerts.size());
      assertTrue(alerts.getFirst().getContentText().contains("Simulated probe failure"));

      runFx(() -> {
        Dialog<ButtonType> dialog = dialogRef.get();
        assertTrue(dialog.isShowing(), "dialog must stay open on probe failure");
        assertFalse(dialog.getDialogPane().isDisable(), "dialog pane must be re-enabled after failure");
        assertNotEquals(Cursor.WAIT, dialog.getDialogPane().getScene().getCursor());
      });
    } finally {
      runFx(() -> {
        Dialog<ButtonType> dialog = dialogRef.get();
        if (dialog != null && dialog.isShowing()) dialog.close();
      });
    }
  }
}
