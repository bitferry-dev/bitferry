package org.bitferry.gui;

import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.control.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/// Tests that closed or evicted run tabs in {@link LogController} dispose their underlying
/// streams so existing {@link Consumer} sinks stop buffering lines and scheduling UI work.
class LogControllerStreamDisposalTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the FX toolkit did not start");
    } catch (IllegalStateException ignored) {
      // Already started in this JVM
    }
  }

  @Test
  void evictionAndCloseOtherTabsDisposeStreams() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();

    Platform.runLater(() -> {
      try {
        FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/log.fxml"));
        TabPane root = loader.load();
        LogController controller = loader.getController();

        List<Consumer<String>> sinks = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
          Consumer<String> sink = controller.openRun("Run " + i);
          sink.accept("line " + i);
          sinks.add(sink);
        }

        // Wait one pulse so all 12 run tabs are attached and flushed
        Platform.runLater(() -> {
          try {
            assertEquals(13, root.getTabs().size());
            Tab firstRunTab = root.getTabs().get(1);
            @SuppressWarnings("unchecked")
            ListView<String> firstList = (ListView<String>) firstRunTab.getContent();
            assertEquals(1, firstList.getItems().size());

            // Open a 13th run tab, evicting firstRunTab
            Consumer<String> sink12 = controller.openRun("Run 12");
            sink12.accept("line 12");

            Platform.runLater(() -> {
              try {
                assertEquals(13, root.getTabs().size());
                assertFalse(root.getTabs().contains(firstRunTab));
                assertTrue(firstList.getItems().isEmpty(), "evicted tab list should be cleared");
                assertTrue(firstRunTab.getProperties().isEmpty(), "evicted tab stream property should be removed");

                // Appending to the evicted sink must not populate the old list or re-attach a tab
                sinks.get(0).accept("after eviction");

                // Now fire "Close Other Tabs" from the newest run tab's context menu
                Tab newestTab = root.getTabs().get(root.getTabs().size() - 1);
                @SuppressWarnings("unchecked")
                ListView<String> newestList = (ListView<String>) newestTab.getContent();
                Tab secondTab = root.getTabs().get(1);
                @SuppressWarnings("unchecked")
                ListView<String> secondList = (ListView<String>) secondTab.getContent();

                MenuItem closeOthers = newestList.getContextMenu().getItems().stream()
                    .filter(item -> "Close Other Tabs".equals(item.getText()))
                    .findFirst().orElseThrow();
                closeOthers.fire();

                assertEquals(2, root.getTabs().size(), "only general tab and current run tab should remain");
                assertTrue(secondList.getItems().isEmpty(), "closed tab list should be cleared");
                assertTrue(secondTab.getProperties().isEmpty(), "closed tab stream property should be removed");

                // Appending to a closed tab's sink must be ignored
                sinks.get(1).accept("after close others");

                Platform.runLater(() -> {
                  try {
                    assertEquals(2, root.getTabs().size());
                    assertTrue(firstList.getItems().isEmpty());
                    assertTrue(secondList.getItems().isEmpty());
                  } catch (Throwable t) {
                    err.set(t);
                  } finally {
                    done.countDown();
                  }
                });
              } catch (Throwable t) {
                err.set(t);
                done.countDown();
              }
            });
          } catch (Throwable t) {
            err.set(t);
            done.countDown();
          }
        });
      } catch (Throwable t) {
        err.set(t);
        done.countDown();
      }
    });

    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (err.get() != null) throw new AssertionError(err.get());
  }
}
