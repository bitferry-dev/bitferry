package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotTagControllerTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static AppContext context;
  private static Manager manager;
  private static Volume volume;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);

    CountDownLatch built = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        context = new AppContext();
        manager = context.manager();
        volume = Volume.create(manager, Files.createTempDirectory("bitferry-snap-tag-vol").resolve("volume"));
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        built.countDown();
      }
    });
    assertTrue(built.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void populatesTableWithLocalCandidatesAndFiltersRows() throws Exception {
    Path repoDir = Files.createTempDirectory("bitferry-snap-tag-repo");
    Endpoint repo = Endpoints.parse(manager, "local:" + repoDir);
    Backup one = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":docs"), repo,
      "secret", null, null, null, null, null, null, List.of(), false);
    Backup two = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":photos"), repo,
      "secret", null, null, null, null, null, null, List.of(), false);
    manager.registerTask(one);
    manager.registerTask(two);

    try {
      CountDownLatch done = new CountDownLatch(1);
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Platform.runLater(() -> {
        try {
          SnapshotTagController controller = SnapshotTagController.load(context, repo, "", two.tag());
          TableView<SnapshotTagController.Row> table = field(controller, "table");
          TextField filter = field(controller, "filter");

          assertEquals(2, table.getItems().size());
          assertEquals(two.tag(), controller.selectedTag());
          assertEquals(one.tag(), table.getItems().getFirst().task.get());

          SnapshotTagController.Row oneRow = table.getItems().stream()
            .filter(r -> one.tag().equals(r.tag))
            .findFirst().orElseThrow();
          assertEquals(one.tag(), oneRow.task.get());
          assertTrue(oneRow.source.get().contains("docs"));

          // Filter by source path fragment
          filter.setText("photos");
          assertEquals(1, table.getItems().size());
          assertEquals(two.tag(), table.getItems().getFirst().tag);

          // Filter with no match clears selection
          filter.setText("nonexistent-tag");
          assertEquals(0, table.getItems().size());
          assertNull(controller.selectedRowProperty().get());

          // Clearing filter restores all rows
          filter.setText("");
          assertEquals(2, table.getItems().size());

          // Non-source columns shrink to fit their content while Source auto-expands
          Scene scene = new Scene(controller.pane(), 860, 420);
          scene.getRoot().applyCss();
          scene.getRoot().layout();
          TableColumn<SnapshotTagController.Row, String> sourceCol = field(controller, "sourceColumn");
          TableColumn<SnapshotTagController.Row, String> hostCol = field(controller, "hostColumn");
          TableColumn<SnapshotTagController.Row, String> userCol = field(controller, "userColumn");
          TableColumn<SnapshotTagController.Row, String> dateCol = field(controller, "dateColumn");
          assertEquals(hostCol.getMinWidth(), hostCol.getMaxWidth());
          assertEquals(userCol.getMinWidth(), userCol.getMaxWidth());
          assertTrue(sourceCol.getWidth() > hostCol.getWidth() * 2,
            "Source column should auto-expand to take remaining width: source=" + sourceCol.getWidth()
              + ", host=" + hostCol.getWidth());
          double totalWidth = table.getColumns().stream().mapToDouble(TableColumnBase::getWidth).sum();
          assertTrue(totalWidth <= table.getWidth() + 1.0,
            "All columns including Date must fit within table width: total=" + totalWidth + ", table=" + table.getWidth());
          assertTrue(dateCol.getWidth() >= dateCol.getMinWidth(),
            "Date column must not be clipped: width=" + dateCol.getWidth());
        } catch (Throwable t) {
          failure.set(t);
        } finally {
          done.countDown();
        }
      });
      assertTrue(done.await(10, TimeUnit.SECONDS));
      if (failure.get() != null) throw new AssertionError(failure.get());
    } finally {
      manager.deregisterTask(one);
      manager.deregisterTask(two);
    }
  }

  @Test
  void extractsBitferryTaskTagOnlyWhenMarkerIsPresent() {
    Snapshot bitferrySnap = new Snapshot("id1", "short1", "2026-12-16T10:00:00Z",
      List.of("/data"), "host1", "alice", List.of("bitferry", "abc12345"));
    assertEquals("abc12345", SnapshotTagController.bitferryTaskTag(bitferrySnap));

    Snapshot foreignSnap = new Snapshot("id2", "short2", "2026-12-16T10:00:00Z",
      List.of("/other"), "host2", "bob", List.of("manual"));
    assertEquals("", SnapshotTagController.bitferryTaskTag(foreignSnap));

    Snapshot untaggedSnap = new Snapshot("id3", "short3", "2026-12-16T10:00:00Z",
      List.of("/other"), "host2", "bob", List.of());
    assertEquals("", SnapshotTagController.bitferryTaskTag(untaggedSnap));
  }

  @SuppressWarnings("unchecked")
  private static <T> T field(Object target, String name) {
    try {
      var f = target.getClass().getDeclaredField(name);
      f.setAccessible(true);
      return (T) f.get(target);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
