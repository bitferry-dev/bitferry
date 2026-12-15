package org.bitferry.gui;

import javafx.application.*;
import javafx.fxml.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.stage.*;
import org.junit.jupiter.api.*;

import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

class LogControllerScrollTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the FX toolkit did not start");
    } catch (IllegalStateException ignored) {
    }
    Platform.setImplicitExit(false);
  }

  @Test
  void runTabsAreCappedAndOldestEvicted() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    AtomicReference<List<String>> titles = new AtomicReference<>();
    AtomicReference<Stage> stageRef = new AtomicReference<>();

    Platform.runLater(() -> {
      try {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/log.fxml"));
        TabPane root = loader.load();
        LogController controller = loader.getController();

        Stage stage = new Stage();
        stage.setScene(new Scene(root, 400, 200));
        stage.show();
        stageRef.set(stage);

        for (int i = 1; i <= 15; i++) controller.openRun("r" + i);
        // Two pulses: the deferred attachments land on the application thread
        Platform.runLater(() -> Platform.runLater(() -> {
          try {
            List<String> found = new ArrayList<>();
            for (Tab tab : root.getTabs()) found.add(tab.getText());
            titles.set(found);
          } catch (Throwable t) {
            err.set(t);
          } finally {
            latch.countDown();
          }
        }));
      } catch (Exception e) {
        err.set(e);
        latch.countDown();
      }
    });
    assertTrue(latch.await(10, TimeUnit.SECONDS), "the probe timed out");
    if (err.get() != null) throw new RuntimeException(err.get());

    // The general tab plus the capped run tabs: the oldest (r1-r3) evicted, the
    // newest (r15) surviving
    List<String> found = titles.get();
    assertEquals(13, found.size(), "the tab inventory: " + found);
    assertEquals("Log", found.get(0));
    assertTrue(found.get(1).endsWith("r4"), "the oldest run tabs are evicted: " + found);
    assertTrue(found.get(12).endsWith("r15"), "the newest run tab survives: " + found);

    CountDownLatch closed = new CountDownLatch(1);
    Platform.runLater(() -> {
      stageRef.get().close();
      closed.countDown();
    });
    assertTrue(closed.await(5, TimeUnit.SECONDS), "the stage failed to close");
  }

  private static boolean getFollow(Object stream) throws Exception {
    Field followField = stream.getClass().getDeclaredField("follow");
    followField.setAccessible(true);
    return (boolean) followField.get(stream);
  }

  private static Object getGeneralStream(LogController controller) throws Exception {
    Field generalField = LogController.class.getDeclaredField("general");
    generalField.setAccessible(true);
    return generalField.get(controller);
  }

  private static ScrollBar verticalScrollBar(Tab tab) {
    ListView<?> list = (ListView<?>) tab.getContent();
    return (ScrollBar) list.lookup(".scroll-bar:vertical");
  }

  @Test
  void testLogAutoFollowIncremental() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    AtomicReference<Double> vvalueVal = new AtomicReference<>();

    Platform.runLater(() -> {
      try {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/log.fxml"));
        TabPane root = loader.load();
        LogController controller = loader.getController();

        Stage stage = new Stage();
        stage.setScene(new Scene(root, 400, 200));
        stage.show();

        var sink = controller.openRun("Test Run");

        new Thread(() -> {
          try {
            for (int batch = 0; batch < 5; batch++) {
              for (int i = 0; i < 15; i++) {
                sink.accept("Batch " + batch + " Line " + i + ": some output text from rclone/restic");
              }
              Thread.sleep(80);
            }
            for (int attempt = 0; attempt < 40; attempt++) {
              Thread.sleep(50);
              CountDownLatch sample = new CountDownLatch(1);
              Platform.runLater(() -> {
                try {
                  Tab runTab = root.getTabs().get(root.getTabs().size() - 1);
                  ScrollBar vbar = verticalScrollBar(runTab);
                  vvalueVal.set(vbar != null ? vbar.getValue() : 1.0);
                } catch (Exception e) {
                  err.set(e);
                } finally {
                  sample.countDown();
                }
              });
              sample.await(5, TimeUnit.SECONDS);
              if (err.get() != null || vvalueVal.get() >= 0.95) break;
            }

            Platform.runLater(() -> {
              try {
                stage.close();
              } catch (Exception e) {
                err.set(e);
              } finally {
                latch.countDown();
              }
            });
          } catch (Exception e) {
            err.set(e);
            latch.countDown();
          }
        }).start();

      } catch (Exception e) {
        err.set(e);
        latch.countDown();
      }
    });

    assertTrue(latch.await(10, TimeUnit.SECONDS));
    if (err.get() != null) throw new RuntimeException(err.get());

    assertEquals(1.0, vvalueVal.get(), 0.05, "vvalue should be near 1.0 (at the tail)");
  }

  @Test
  void testUserScrollDisarmsAndRearms() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();

    Platform.runLater(() -> {
      try {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/log.fxml"));
        TabPane root = loader.load();
        LogController controller = loader.getController();

        Stage stage = new Stage();
        stage.setScene(new Scene(root, 400, 200));
        stage.show();

        var sink = controller.openRun("Scroll Test Run");

        new Thread(() -> {
          try {
            // 1. Initial output to create scrollable content
            for (int i = 0; i < 50; i++) {
              sink.accept("Initial line " + i);
            }
            Thread.sleep(200);

            CountDownLatch step1 = new CountDownLatch(1);
            Platform.runLater(() -> {
              try {
                Tab runTab = root.getTabs().get(root.getTabs().size() - 1);
                ScrollBar vbar = verticalScrollBar(runTab);
                assertNotNull(vbar, "vertical scrollbar should exist");
                assertEquals(vbar.getMax(), vbar.getValue(), 0.05);

                // 2. User scrolls to top
                vbar.setValue(0.0);
              } catch (Throwable t) {
                err.set(t);
              } finally {
                step1.countDown();
              }
            });
            assertTrue(step1.await(5, TimeUnit.SECONDS));
            if (err.get() != null) return;

            // 3. Emit more lines while scrolled to top
            for (int i = 0; i < 20; i++) {
              sink.accept("Scrolled away line " + i);
            }
            Thread.sleep(200);

            CountDownLatch step2 = new CountDownLatch(1);
            Platform.runLater(() -> {
              try {
                Tab runTab = root.getTabs().get(root.getTabs().size() - 1);
                ScrollBar vbar = verticalScrollBar(runTab);
                // Should stay scrolled near top, not jumped to tail (1.0)
                assertTrue(vbar.getValue() < 0.5, "vvalue should not jump to bottom while user is reading history: " + vbar.getValue());

                // 4. User scrolls back to bottom (re-arm)
                vbar.setValue(vbar.getMax());
              } catch (Throwable t) {
                err.set(t);
              } finally {
                step2.countDown();
              }
            });
            assertTrue(step2.await(5, TimeUnit.SECONDS));
            if (err.get() != null) return;

            // 5. Emit more lines while re-armed at tail
            for (int i = 0; i < 20; i++) {
              sink.accept("Resumed line " + i);
            }
            Thread.sleep(200);

            Platform.runLater(() -> {
              try {
                Tab runTab = root.getTabs().get(root.getTabs().size() - 1);
                ScrollBar vbar = verticalScrollBar(runTab);
                assertEquals(vbar.getMax(), vbar.getValue(), 0.05, "vvalue should follow to the tail once re-armed");
                stage.close();
              } catch (Throwable t) {
                err.set(t);
              } finally {
                latch.countDown();
              }
            });
          } catch (Exception e) {
            err.set(e);
            latch.countDown();
          }
        }).start();

      } catch (Exception e) {
        err.set(e);
        latch.countDown();
      }
    });

    assertTrue(latch.await(15, TimeUnit.SECONDS));
    if (err.get() != null) throw new RuntimeException(err.get());
  }

  @Test
  void testGeneralLogAutoFollow() throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    AtomicReference<Double> vvalueVal = new AtomicReference<>();

    Platform.runLater(() -> {
      try {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/log.fxml"));
        TabPane root = loader.load();
        LogController controller = loader.getController();

        Stage stage = new Stage();
        stage.setScene(new Scene(root, 400, 200));
        stage.show();

        new Thread(() -> {
          try {
            for (int batch = 0; batch < 5; batch++) {
              for (int i = 0; i < 15; i++) {
                controller.log("General log message batch " + batch + " line " + i);
              }
              Thread.sleep(80);
            }
            Thread.sleep(200);

            Platform.runLater(() -> {
              try {
                Tab generalTab = root.getTabs().get(0);
                ScrollBar vbar = verticalScrollBar(generalTab);
                vvalueVal.set(vbar != null ? vbar.getValue() : 1.0);
                stage.close();
              } catch (Exception e) {
                err.set(e);
              } finally {
                latch.countDown();
              }
            });
          } catch (Exception e) {
            err.set(e);
            latch.countDown();
          }
        }).start();

      } catch (Exception e) {
        err.set(e);
        latch.countDown();
      }
    });

    assertTrue(latch.await(10, TimeUnit.SECONDS));
    if (err.get() != null) throw new RuntimeException(err.get());

    assertEquals(1.0, vvalueVal.get(), 0.05, "general tab vvalue should be near 1.0 (at the tail)");
  }
}
