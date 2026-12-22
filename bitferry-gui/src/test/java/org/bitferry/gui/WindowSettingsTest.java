package org.bitferry.gui;

import javafx.application.*;
import javafx.scene.*;
import javafx.scene.layout.*;
import javafx.stage.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.prefs.*;

import static org.junit.jupiter.api.Assertions.*;

/// The window settings geometry round trip against a real shown stage: the
/// persisted bounds must survive the apply → show path, and the live bounds
/// must survive the capture → load path (the reported Windows failure: the
/// unmaximized window does not restore its size/location after the restart).
/// The user's own persisted entries are snapshotted and restored around the probes.
class WindowSettingsTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static final String[] KEYS = {"x", "y", "width", "height", "maximized", "divider", "verbose", "simulate", "showStale", "volumesSort", "tasksSort", "theme"};
  private static final Preferences node = Preferences.userNodeForPackage(WindowSettings.class);
  private static Map<String, String> savedUserEntries;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the FX toolkit did not start");
    } catch (IllegalStateException ignored) {
      // Already started by another test class in this JVM
    }
    // The probes close their stages between the runs: the implicit exit (the default)
    // would terminate the toolkit when the last window closes, silently dropping the
    // later probes' runLaters
    Platform.setImplicitExit(false);
    savedUserEntries = new HashMap<>();
    for (String key : KEYS) {
      String value = node.get(key, null);
      if (value != null) savedUserEntries.put(key, value);
    }
  }

  @AfterAll
  static void restoreUserEntries() throws Exception {
    node.clear();
    for (Map.Entry<String, String> entry : savedUserEntries.entrySet()) {
      node.put(entry.getKey(), entry.getValue());
    }
    node.flush();
  }

  // Run the action on the application thread collecting the failures for the test thread
  private static void runFx(AtomicReference<Throwable> failure, CountDownLatch done, Runnable action) {
    Platform.runLater(() -> {
      try {
        action.run();
      } catch (Throwable t) {
        failure.set(t);
        done.countDown();
      }
    });
  }

  // Two pulses: the platform geometry settles asynchronously after the show
  private static void afterSettled(Runnable action) {
    Platform.runLater(() -> Platform.runLater(action));
  }

  private static void waitUntil(java.util.function.BooleanSupplier condition, Runnable onReady,
                                AtomicReference<Throwable> failure, CountDownLatch done, Stage stage) {
    javafx.animation.Timeline poll = new javafx.animation.Timeline();
    poll.getKeyFrames().add(new javafx.animation.KeyFrame(javafx.util.Duration.millis(50), e -> {
      try {
        if (condition.getAsBoolean()) {
          poll.stop();
          onReady.run();
        }
      } catch (Throwable t) {
        poll.stop();
        failure.set(t);
        stage.close();
        done.countDown();
      }
    }));
    poll.setCycleCount(javafx.animation.Animation.INDEFINITE);
    poll.play();
  }

  @Test
  void applyRestoresThePersistedGeometryOnTheShownStage() throws Exception {
    node.putDouble("x", 150);
    node.putDouble("y", 120);
    node.putDouble("width", 900);
    node.putDouble("height", 600);
    node.putBoolean("maximized", false);
    node.flush();

    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<double[]> geometry = new AtomicReference<>();
    runFx(failure, done, () -> {
      try {
        Stage stage = new Stage();
        WindowSettings settings = WindowSettings.load();
        // The real app's ordering: the scene rides first, the settings apply after
        stage.setScene(new Scene(new Region()));
        settings.apply(stage);
        settings.attach(stage);
        stage.show();
        afterSettled(() -> {
          try {
            geometry.set(new double[]{stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()});
            stage.close();
          } finally {
            done.countDown();
          }
        });
      } catch (Throwable t) {
        failure.set(t);
        done.countDown();
      }
    });
    assertTrue(done.await(15, TimeUnit.SECONDS), "the apply probe timed out");
    if (failure.get() != null) throw new IllegalStateException("apply probe failed", failure.get());
    double[] g = geometry.get();
    assertEquals(150, g[0], 1.0, "restored x");
    assertEquals(120, g[1], 1.0, "restored y");
    assertEquals(900, g[2], 1.0, "restored width");
    assertEquals(600, g[3], 1.0, "restored height");
  }

  @Test
  void capturedGeometryRoundTripsBackThroughLoadAndApply() throws Exception {
    node.clear();
    node.flush();

    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    runFx(failure, done, () -> {
      try {
        // The live session: the window lands wherever and is moved/resized
        Stage stage = new Stage();
        stage.setScene(new Scene(new Region()));
        stage.show();
        stage.setX(210);
        stage.setY(190);
        stage.setWidth(1010);
        stage.setHeight(710);
        afterSettled(() -> {
          try {
            WindowSettings settings = new WindowSettings();
            settings.capture(stage, 0.62, false, false);
            stage.close();

            // The next launch: the loaded state applies onto the fresh stage
            Stage restored = new Stage();
            WindowSettings reloaded = WindowSettings.load();
            reloaded.apply(restored);
            restored.setScene(new Scene(new Region()));
            reloaded.attach(restored);
            restored.show();
            afterSettled(() -> {
              try {
                assertEquals(210, restored.getX(), 1.0, "round-tripped x");
                assertEquals(190, restored.getY(), 1.0, "round-tripped y");
                assertEquals(1010, restored.getWidth(), 1.0, "round-tripped width");
                assertEquals(710, restored.getHeight(), 1.0, "round-tripped height");
                restored.close();
              } finally {
                done.countDown();
              }
            });
          } catch (Throwable t) {
            failure.set(t);
            done.countDown();
          }
        });
      } catch (Throwable t) {
        failure.set(t);
        done.countDown();
      }
    });
    assertTrue(done.await(15, TimeUnit.SECONDS), "the round-trip probe timed out");
    if (failure.get() != null) throw new IllegalStateException("round-trip probe failed", failure.get());
  }

  @Test
  void unmaximizingInitiallyMaximizedStageRestoresExactNormalBounds() throws Exception {
    node.putDouble("x", 150);
    node.putDouble("y", 120);
    node.putDouble("width", 900);
    node.putDouble("height", 600);
    node.putBoolean("maximized", true);
    node.flush();

    AtomicReference<Throwable> failure = new AtomicReference<>();
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<double[]> geometry = new AtomicReference<>();
    runFx(failure, done, () -> {
      try {
        Stage stage = new Stage();
        WindowSettings settings = WindowSettings.load();
        stage.setScene(new Scene(new Region()));
        settings.apply(stage);
        settings.attach(stage);
        stage.show();

        // Wait for the deferred maximize to actually expand the window, then unmaximize and
        // wait for the window manager to finish restoring the normal size.
        waitUntil(() -> {
          geometry.set(new double[]{stage.isMaximized() ? 1 : 0, stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()});
          return stage.isMaximized() && stage.getWidth() > 1200;
        }, () -> {
          stage.setMaximized(false);
          waitUntil(() -> {
            geometry.set(new double[]{stage.isMaximized() ? 1 : 0, stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()});
            return !stage.isMaximized() && stage.getWidth() < 1200;
          }, () -> afterSettled(() -> {
            try {
              geometry.set(new double[]{stage.getX(), stage.getY(), stage.getWidth(), stage.getHeight()});
              stage.close();
            } catch (Throwable t) {
              failure.set(t);
            } finally {
              done.countDown();
            }
          }), failure, done, stage);
        }, failure, done, stage);
      } catch (Throwable t) {
        failure.set(t);
        done.countDown();
      }
    });
    if (!done.await(15, TimeUnit.SECONDS)) {
      fail("the unmaximize probe timed out; last geometry=" + Arrays.toString(geometry.get()));
    }
    if (failure.get() != null) throw new IllegalStateException("unmaximize probe failed", failure.get());
    double[] g = geometry.get();
    assertEquals(900, g[2], 1.0, "unmaximized width");
    assertEquals(600, g[3], 1.0, "unmaximized height");
  }

  @Test
  void tableSortOrderPersistsAcrossRestartAndReappliesOnRefresh() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        javafx.fxml.FXMLLoader loader1 = new javafx.fxml.FXMLLoader(Main.class.getResource("/org/bitferry/gui/tasks.fxml"));
        loader1.load();
        TasksController ctrl1 = loader1.getController();
        WindowSettings settings1 = WindowSettings.load();
        ctrl1.init(new AppContext(), new LogController(), (t, s) -> {}, settings1);

        var tableField = TasksController.class.getDeclaredField("table");
        tableField.setAccessible(true);
        @SuppressWarnings("unchecked")
        javafx.scene.control.TableView<TasksController.Row> table1 =
          (javafx.scene.control.TableView<TasksController.Row>) tableField.get(ctrl1);
        javafx.scene.control.TableColumn<TasksController.Row, ?> tagCol = table1.getColumns().stream()
          .filter(c -> "tagColumn".equals(c.getId())).findFirst().orElseThrow();

        tagCol.setSortType(javafx.scene.control.TableColumn.SortType.DESCENDING);
        table1.getSortOrder().setAll(tagCol);

        // Reload WindowSettings and bind to a fresh TasksController (simulating app restart)
        javafx.fxml.FXMLLoader loader2 = new javafx.fxml.FXMLLoader(Main.class.getResource("/org/bitferry/gui/tasks.fxml"));
        loader2.load();
        TasksController ctrl2 = loader2.getController();
        WindowSettings settings2 = WindowSettings.load();
        ctrl2.init(new AppContext(), new LogController(), (t, s) -> {}, settings2);
        @SuppressWarnings("unchecked")
        javafx.scene.control.TableView<TasksController.Row> table2 =
          (javafx.scene.control.TableView<TasksController.Row>) tableField.get(ctrl2);
        assertEquals(1, table2.getSortOrder().size());
        assertEquals("tagColumn", table2.getSortOrder().getFirst().getId());
        assertEquals(javafx.scene.control.TableColumn.SortType.DESCENDING, table2.getSortOrder().getFirst().getSortType());

        // Refreshing from manager keeps items sorted in DESCENDING order
        org.bitferry.Manager m = new org.bitferry.Manager();
        java.nio.file.Path tmp = java.nio.file.Files.createTempDirectory("bitferry-sort-test");
        org.bitferry.Volume v = org.bitferry.Volume.create(m, tmp.resolve("vol"));
        org.bitferry.task.Copy t1 = new org.bitferry.task.Copy(m,
          new org.bitferry.endpoint.VolumeEndpoint(m, v.tag(), "a"),
          new org.bitferry.endpoint.VolumeEndpoint(m, v.tag(), "b"), null, List.of(), List.of());
        org.bitferry.task.Copy t2 = new org.bitferry.task.Copy(m,
          new org.bitferry.endpoint.VolumeEndpoint(m, v.tag(), "c"),
          new org.bitferry.endpoint.VolumeEndpoint(m, v.tag(), "d"), null, List.of(), List.of());
        m.registerTask(t1);
        m.registerTask(t2);
        ctrl2.refresh(m);
        List<String> tags = table2.getItems().stream().map(r -> r.task.tag()).toList();
        List<String> expected = java.util.stream.Stream.of(t1.tag(), t2.tag()).sorted(Comparator.reverseOrder()).toList();
        assertEquals(expected, tags);
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(15, TimeUnit.SECONDS));
    if (failure.get() != null) throw new IllegalStateException("sort persistence test failed", failure.get());
  }
}
