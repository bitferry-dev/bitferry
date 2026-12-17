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

class ChainPickerControllerTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static Manager manager;
  private static Volume volume;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);

    manager = new Manager();
    volume = Volume.create(manager, Files.createTempDirectory("bitferry-chain-picker-vol").resolve("volume"));
  }

  @Test
  void populatesTableFiltersRowsAndPreviewsBorrowedSettings() throws Exception {
    Path repoDir = Files.createTempDirectory("bitferry-chain-picker-repo");
    Backup backup = new Backup(manager,
      new VolumeEndpoint(manager, volume.tag(), "docs"),
      new LocalEndpoint(repoDir),
      "repo-pw", null, null, null, null, null, null, List.of(), false);
    manager.registerTask(backup);

    Replicate enc = new Replicate(manager,
      new VolumeEndpoint(manager, volume.tag(), "photos"),
      new VolumeEndpoint(manager, volume.tag(), "enc-photos"),
      null, List.of(), List.of());
    enc.encrypt("enc-pw", "enc-salt", Rclone.Encryption.options("@default"), false);
    manager.registerTask(enc);

    List<Dialogs.ChainedEndpointChoice> choices = Dialogs.chainedEndpointChoices(manager, null);
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        ChainPickerController picker = ChainPickerController.load(choices, EndpointChain.Side.SOURCE);
        TableView<ChainPickerController.Row> table = field(picker, "table");
        TextField filter = field(picker, "filter");
        Label borrowNote = field(picker, "borrowNote");

        assertEquals(4, table.getItems().size());
        assertTrue(picker.selectedChoice().isPresent());

        // Select the encrypted destination row and verify borrow preview
        ChainPickerController.Row encDst = table.getItems().stream()
          .filter(r -> r.choice.donor() == enc && r.choice.donorSide() == EndpointChain.Side.DESTINATION)
          .findFirst().orElseThrow();
        table.getSelectionModel().select(encDst);
        assertEquals("directory", encDst.type.get());
        assertEquals("encrypted", encDst.encrypted.get());
        assertEquals(volume.root().resolve("enc-photos").toString(), encDst.directory.get());
        assertEquals("\u2713 intact", encDst.status.get());
        assertTrue(borrowNote.getText().contains("decrypt mode"), borrowNote.getText());
        assertTrue(borrowNote.getText().contains("password and salt"), borrowNote.getText());

        // A plain endpoint shows a dash instead, so the borrowable security stands out
        ChainPickerController.Row plain = table.getItems().stream()
          .filter(r -> r.choice.donor() == backup && r.choice.donorSide() == EndpointChain.Side.SOURCE)
          .findFirst().orElseThrow();
        assertEquals("directory", plain.type.get());
        assertEquals("", plain.encrypted.get());

        // Select the backup repository row and verify borrow preview
        ChainPickerController.Row backupRepo = table.getItems().stream()
          .filter(r -> r.choice.donor() == backup && r.choice.donorSide() == EndpointChain.Side.DESTINATION)
          .findFirst().orElseThrow();
        table.getSelectionModel().select(backupRepo);
        assertEquals("repository", backupRepo.type.get());
        assertEquals("encrypted", backupRepo.encrypted.get());
        assertEquals("", backupRepo.directory.get());
        assertTrue(borrowNote.getText().contains("repository password"), borrowNote.getText());
        assertTrue(borrowNote.getText().contains(backup.tag()), borrowNote.getText());

        // Filter narrows rows by tag/path/security
        filter.setText("enc-photos");
        assertEquals(1, table.getItems().size());
        assertEquals(encDst, table.getItems().getFirst());

        filter.setText("");
        assertEquals(4, table.getItems().size());

        // Endpoint and Location auto-expand while other columns shrink to content
        Scene scene = new Scene(picker.pane(), 1060, 440);
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        TableColumn<ChainPickerController.Row, String> tagCol = field(picker, "tagColumn");
        TableColumn<ChainPickerController.Row, String> endpointCol = field(picker, "endpointColumn");
        TableColumn<ChainPickerController.Row, String> directoryCol = field(picker, "directoryColumn");
        TableColumn<ChainPickerController.Row, String> statusCol = field(picker, "statusColumn");
        assertTrue(tagCol.getMinWidth() < tagCol.getMaxWidth());
        assertTrue(statusCol.getMinWidth() < statusCol.getMaxWidth());
        assertTrue(endpointCol.getWidth() > tagCol.getWidth() * 2,
          "Endpoint column should auto-expand: endpoint=" + endpointCol.getWidth() + ", tag=" + tagCol.getWidth());
        assertTrue(directoryCol.getWidth() > statusCol.getWidth() * 2,
          "Location column should auto-expand: directory=" + directoryCol.getWidth() + ", status=" + statusCol.getWidth());
        double totalWidth = table.getColumns().stream().mapToDouble(TableColumnBase::getWidth).sum();
        assertTrue(totalWidth <= table.getWidth() + 1.0,
          "All columns must fit within table width: total=" + totalWidth + ", table=" + table.getWidth());

        // Resizing the dialog must keep fixed-content columns shrunk while Endpoint and Location absorb space
        double endpointWidthBefore = endpointCol.getWidth();
        double directoryWidthBefore = directoryCol.getWidth();
        picker.pane().resizeRelocate(0, 0, 1500, 440);
        picker.pane().applyCss();
        picker.pane().layout();
        Platform.runLater(() -> {
          try {
            picker.pane().applyCss();
            picker.pane().layout();
            assertEquals(tagCol.getMinWidth(), tagCol.getWidth(), 10.0, "Task column must stay shrunk to content on widen");
            assertEquals(statusCol.getMinWidth(), statusCol.getWidth(), 10.0, "Status column must stay shrunk to content on widen");
            assertTrue(endpointCol.getWidth() > endpointWidthBefore + 150, "Endpoint column must absorb added width");
            assertTrue(directoryCol.getWidth() > directoryWidthBefore + 150, "Location column must absorb added width");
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
  void endpointCellColorsVolumeTagsLikeTheTasksTable() throws Exception {
    // Left unregistered: the shared manager's task list backs the row count in the other test
    Task intact = new Copy(manager,
      new VolumeEndpoint(manager, volume.tag(), "docs"),
      new LocalEndpoint(Files.createTempDirectory("bitferry-chain-picker-local")),
      null, List.of(), List.of());
    Task stale = new Replicate(manager,
      new VolumeEndpoint(manager, "missingvol", "backup"),
      new VolumeEndpoint(manager, volume.tag(), "stale-destination"),
      null, List.of(), List.of());
    List<Dialogs.ChainedEndpointChoice> choices = List.of(
      new Dialogs.ChainedEndpointChoice(intact, EndpointChain.Side.SOURCE, ""),
      new Dialogs.ChainedEndpointChoice(intact, EndpointChain.Side.DESTINATION, ""),
      new Dialogs.ChainedEndpointChoice(stale, EndpointChain.Side.SOURCE, ""));

    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        ChainPickerController picker = ChainPickerController.load(choices, EndpointChain.Side.SOURCE);
        TableView<ChainPickerController.Row> table = field(picker, "table");
        ChainPickerController.Row intactVolume = table.getItems().get(0);
        ChainPickerController.Row local = table.getItems().get(1);
        ChainPickerController.Row staleVolume = table.getItems().get(2);

        ChainPickerController.EndpointTableCell cell = new ChainPickerController.EndpointTableCell();

        // Intact volume endpoint: smaller cyan tag in front of the volume-relative path
        cell.update(intactVolume, intactVolume.endpoint.get());
        assertEquals(":" + volume.tag() + ":", cell.tagLabel().getText());
        assertTrue(cell.tagLabel().isVisible());
        assertEquals(Color.web("#00838f"), cell.tagLabel().getTextFill(),
          "intact volume tag should be colored cyan like in the tasks table");
        assertTrue(cell.tagLabel().getStyle().contains("-fx-font-size: 0.85em;"),
          "volume tag should have the smaller font like in the tasks table");
        assertEquals("docs", cell.pathLabel().getText());
        assertEquals(Color.web("#222222"), cell.pathLabel().getTextFill());
        assertFalse(cell.isStale());

        cell.updateColors(true);
        assertEquals(Color.WHITE, cell.tagLabel().getTextFill(),
          "an existing volume should turn white on a focused table's selected row");
        assertEquals(Color.WHITE, cell.pathLabel().getTextFill());

        // Stale volume endpoint: smaller red tag
        cell.update(staleVolume, staleVolume.endpoint.get());
        assertEquals(":missingvol:", cell.tagLabel().getText());
        assertTrue(cell.tagLabel().isVisible());
        assertEquals(Color.web("#c62828"), cell.tagLabel().getTextFill(),
          "stale volume tag should be colored red like in the tasks table");
        assertTrue(cell.tagLabel().getStyle().contains("-fx-font-size: 0.85em;"),
          "stale volume tag should have the smaller font like in the tasks table");
        assertEquals("backup", cell.pathLabel().getText());
        assertTrue(cell.isStale());
        cell.updateColors(true);
        assertEquals(Color.BLACK, cell.tagLabel().getTextFill(),
          "a missing volume should turn black on a focused table's selected row");

        // Local endpoint: the plain path, no volume tag
        cell.update(local, local.endpoint.get());
        assertFalse(cell.tagLabel().isVisible());
        assertEquals(intact.destination().describe(), cell.pathLabel().getText());
        assertEquals(Color.web("#222222"), cell.pathLabel().getTextFill());
        assertFalse(cell.isStale());

        // The rendered table column (the virtual flow's empty filler cells aside):
        // the cells come out of the FXML wiring with the tag colors intact after
        // the CSS pass; the first row is the pre-selected one
        Scene scene = new Scene(picker.pane(), 920, 400);
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        @SuppressWarnings("unchecked")
        TableColumn<ChainPickerController.Row, String> endpointColumn = field(picker, "endpointColumn");
        List<ChainPickerController.EndpointTableCell> rendered = table.lookupAll(".table-cell").stream()
          .filter(ChainPickerController.EndpointTableCell.class::isInstance)
          .map(ChainPickerController.EndpointTableCell.class::cast)
          .filter(c -> c.getTableColumn() == endpointColumn && !c.isEmpty())
          .sorted(Comparator.comparingInt(TableCell::getIndex))
          .toList();
        assertEquals(List.of(0, 1, 2),
          rendered.stream().map(TableCell::getIndex).toList(),
          "every endpoint row should render one endpoint cell");
        assertEquals(":" + volume.tag() + ":", rendered.get(0).tagLabel().getText());
        assertEquals(Color.web("#00838f"), rendered.get(0).tagLabel().getTextFill());
        assertEquals("docs", rendered.get(0).pathLabel().getText());
        // The pre-selected row keeps the plain palette (the status mark included):
        // without a window the table never gains focus, so its selected row sits on
        // the light grey bar
        assertEquals(Color.web("#222222"), rendered.get(0).pathLabel().getTextFill());
        assertFalse(TasksController.onSelectionBar(rendered.get(0)));
        // ...and its intact status the plain green
        TableColumn<ChainPickerController.Row, String> statusColumn = field(picker, "statusColumn");
        TableCell<?, ?> status = table.lookupAll(".table-cell").stream()
          .map(c -> (TableCell<?, ?>) c)
          .filter(c -> c.getTableColumn() == statusColumn && c.getIndex() == 0)
          .findFirst().orElseThrow();
        assertEquals(Color.web("#2e7d32"), status.getTextFill());
        assertFalse(rendered.get(1).tagLabel().isVisible());
        assertEquals(intact.destination().describe(), rendered.get(1).pathLabel().getText());
        assertEquals(":missingvol:", rendered.get(2).tagLabel().getText());
        assertEquals(Color.web("#c62828"), rendered.get(2).tagLabel().getTextFill());
        assertEquals("backup", rendered.get(2).pathLabel().getText());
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
  void intactOnlyFilterExcludesStaleEndpoints() throws Exception {
    Task partial = new Replicate(manager,
      new VolumeEndpoint(manager, "missingvol", "backup"),
      new VolumeEndpoint(manager, volume.tag(), "intact-dst"),
      null, List.of(), List.of());
    manager.registerTask(partial);
    try {
      List<Dialogs.ChainedEndpointChoice> all = Dialogs.chainedEndpointChoices(manager, null, false);
      assertTrue(all.stream().anyMatch(c -> c.donor() == partial && c.donorSide() == EndpointChain.Side.SOURCE));
      List<Dialogs.ChainedEndpointChoice> intactOnly = Dialogs.chainedEndpointChoices(manager, null, true);
      assertTrue(intactOnly.stream().noneMatch(c -> c.donor() == partial && c.donorSide() == EndpointChain.Side.SOURCE),
        "intactOnly should exclude stale source endpoint");
      assertTrue(intactOnly.stream().anyMatch(c -> c.donor() == partial && c.donorSide() == EndpointChain.Side.DESTINATION),
        "intactOnly should keep intact destination endpoint");
    } finally {
      partial.delete();
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> T field(ChainPickerController controller, String name) throws Exception {
    var f = ChainPickerController.class.getDeclaredField(name);
    f.setAccessible(true);
    return (T) f.get(controller);
  }
}
