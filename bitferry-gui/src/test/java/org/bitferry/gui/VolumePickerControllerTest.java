package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.paint.Color;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class VolumePickerControllerTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static Manager manager;
  private static Volume volAlpha;
  private static Volume volBeta;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);

    manager = new Manager();
    volAlpha = Volume.create(manager, Files.createTempDirectory("bitferry-vol-picker-a").resolve("alpha"));
    volBeta = Volume.create(manager, Files.createTempDirectory("bitferry-vol-picker-b").resolve("beta"));
    Task intact = new Copy(manager,
      new VolumeEndpoint(manager, volAlpha.tag(), "docs"),
      new LocalEndpoint(Files.createTempDirectory("bitferry-vol-picker-dst")),
      null, List.of(), List.of());
    manager.registerTask(intact);
  }

  @Test
  void populatesTableFiltersRowsAndTracksSelection() throws Exception {
    List<Volume> volumes = List.of(volAlpha, volBeta);
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        VolumePickerController picker = VolumePickerController.load(volumes);
        TableView<VolumePickerController.Row> table = field(picker, "table");
        TextField filter = field(picker, "filter");

        assertEquals(2, table.getItems().size());
        assertEquals(Optional.of(volAlpha), picker.selectedVolume());

        VolumePickerController.Row betaRow = table.getItems().stream()
          .filter(r -> r.volume == volBeta)
          .findFirst().orElseThrow();
        table.getSelectionModel().select(betaRow);
        assertEquals(Optional.of(volBeta), picker.selectedVolume());
        assertEquals(volBeta.tag(), betaRow.tag.get());
        assertEquals(volBeta.root().toString(), betaRow.root.get());
        assertEquals("0 intact / 0 stale", betaRow.tasks.get());

        // Filter by root path fragment
        filter.setText("alpha");
        assertEquals(1, table.getItems().size());
        assertEquals(volAlpha, table.getItems().getFirst().volume);

        // Filter by tag
        filter.setText(volBeta.tag());
        assertEquals(1, table.getItems().size());
        assertEquals(volBeta, table.getItems().getFirst().volume);

        filter.setText("");
        assertEquals(2, table.getItems().size());

        // Location column auto-expands while other columns shrink to content
        Scene scene = new Scene(picker.pane(), 760, 360);
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        TableColumn<VolumePickerController.Row, String> tagCol = field(picker, "tagColumn");
        TableColumn<VolumePickerController.Row, String> rootCol = field(picker, "rootColumn");
        TableColumn<VolumePickerController.Row, String> tasksCol = field(picker, "tasksColumn");
        TableColumn<VolumePickerController.Row, String> modifiedCol = field(picker, "modifiedColumn");
        assertTrue(tagCol.getMinWidth() < tagCol.getMaxWidth());
        assertTrue(tasksCol.getMinWidth() < tasksCol.getMaxWidth());
        assertTrue(modifiedCol.getMinWidth() < modifiedCol.getMaxWidth());
        assertTrue(rootCol.getWidth() > tagCol.getWidth() * 2,
          "Location column should auto-expand: root=" + rootCol.getWidth() + ", tag=" + tagCol.getWidth());
        double totalWidth = table.getColumns().stream().mapToDouble(TableColumnBase::getWidth).sum();
        assertTrue(totalWidth <= table.getWidth() + 1.0,
          "All columns must fit within table width: total=" + totalWidth + ", table=" + table.getWidth());

        // Resizing the dialog must keep non-location columns shrunk to content while Location expands
        double rootWidthBefore = rootCol.getWidth();
        picker.pane().resizeRelocate(0, 0, 1200, 360);
        picker.pane().applyCss();
        picker.pane().layout();
        Platform.runLater(() -> {
          try {
            picker.pane().applyCss();
            picker.pane().layout();
            assertEquals(tagCol.getMinWidth(), tagCol.getWidth(), 10.0, "Tag column must stay shrunk to content on widen");
            assertEquals(tasksCol.getMinWidth(), tasksCol.getWidth(), 10.0, "Tasks column must stay shrunk to content on widen");
            assertEquals(modifiedCol.getMinWidth(), modifiedCol.getWidth(), 10.0, "Storage column must stay shrunk to content on widen");
            assertTrue(rootCol.getWidth() > rootWidthBefore + 300, "Location column must absorb added width");
          } catch (Throwable t) {
            failure.set(t);
          } finally {
            done.countDown();
          }
        });
      } catch (Throwable t) {
        failure.set(t);
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void cellsUseUsualVolumeColoringRules() throws Exception {
    List<Volume> volumes = List.of(volAlpha, volBeta);
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        Themes.apply(Themes.Preset.MODENA);
        VolumePickerController picker = VolumePickerController.load(volumes);
        TableView<VolumePickerController.Row> table = field(picker, "table");
        Scene scene = new Scene(picker.pane(), 760, 360);
        scene.getRoot().applyCss();
        scene.getRoot().layout();

        @SuppressWarnings("unchecked")
        TableColumn<VolumePickerController.Row, String> tagColumn = field(picker, "tagColumn");
        @SuppressWarnings("unchecked")
        TableColumn<VolumePickerController.Row, String> rootColumn = field(picker, "rootColumn");

        List<VolumePickerController.VolumeTagCell> tagCells = table.lookupAll(".table-cell").stream()
          .filter(VolumePickerController.VolumeTagCell.class::isInstance)
          .map(VolumePickerController.VolumeTagCell.class::cast)
          .filter(c -> c.getTableColumn() == tagColumn && !c.isEmpty())
          .sorted(Comparator.comparingInt(TableCell::getIndex))
          .toList();
        assertEquals(2, tagCells.size());
        assertEquals(volAlpha.tag(), tagCells.get(0).getText());
        assertEquals(Color.web("#00838f"), tagCells.get(0).getTextFill(),
          "volume tag should use usual cyan volume tag color");

        List<VolumePickerController.VolumeRootCell> rootCells = table.lookupAll(".table-cell").stream()
          .filter(VolumePickerController.VolumeRootCell.class::isInstance)
          .map(VolumePickerController.VolumeRootCell.class::cast)
          .filter(c -> c.getTableColumn() == rootColumn && !c.isEmpty())
          .sorted(Comparator.comparingInt(TableCell::getIndex))
          .toList();
        assertEquals(2, rootCells.size());
        assertEquals(volAlpha.root().toString(), rootCells.get(0).getText());
        assertEquals(Color.web("#222222"), rootCells.get(0).getTextFill(),
          "volume root should use usual path color");
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void pickVolumeHonorsTestPrompterHook() {
    var oldPrompter = Dialogs.volumePrompter;
    try {
      Dialogs.volumePrompter = vols -> Optional.of(vols.getLast());
      Optional<Volume> picked = Dialogs.pickVolume(null, null, List.of(volAlpha, volBeta));
      assertEquals(Optional.of(volBeta), picked);
    } finally {
      Dialogs.volumePrompter = oldPrompter;
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> T field(VolumePickerController controller, String name) throws Exception {
    var f = VolumePickerController.class.getDeclaredField(name);
    f.setAccessible(true);
    return (T) f.get(controller);
  }
}
