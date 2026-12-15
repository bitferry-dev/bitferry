package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.task.Task;
import javafx.beans.property.*;
import javafx.collections.*;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;

import java.nio.file.Path;
import java.util.*;

/// The volumes tab controller: the management actions (create, delete) confirmed
/// and dispatched through the context's operations thread mirroring the CLI
/// delete/create flows, over the volumes listing.
public final class VolumesController {

  /// The display row snapshot; rebuilt wholesale upon every model change.
  public static final class Row {
    final Volume volume;
    final StringProperty tag = new SimpleStringProperty();
    final StringProperty root = new SimpleStringProperty();
    final StringProperty tasks = new SimpleStringProperty();
    final StringProperty modified = new SimpleStringProperty();

    Row(Volume volume) {
      this.volume = volume;
      tag.set(volume.tag());
      root.set(volume.root().toString());
      Map<String, Task> live = volume.liveTasks();
      long intact = live.values().stream().filter(Task::isIntact).count();
      tasks.set(intact + " intact / " + (live.size() - intact) + " stale");
      modified.set(volume.isModified() ? "out-of-date" : "up-to-date");
    }
  }

  @FXML
  private TableView<Row> table;

  @FXML
  private TableColumn<Row, String> tagColumn;

  @FXML
  private TableColumn<Row, String> rootColumn;

  @FXML
  private TableColumn<Row, String> tasksColumn;

  @FXML
  private TableColumn<Row, String> modifiedColumn;

  @FXML
  private Button create;

  @FXML
  private Button delete;


  private AppContext context;
  private LogController logs;

  // The run-in-progress lock: the management actions are disabled while a run is going
  private boolean locked;

  public VolumesController() {}

  // The display wiring (no context needed yet)
  @FXML
  private void initialize() {
    Icons.equip(create, Icons.Symbol.DRIVE);
    Icons.equip(delete, Icons.Symbol.DELETE);

    tagColumn.setCellValueFactory(data -> data.getValue().tag);
    rootColumn.setCellValueFactory(data -> data.getValue().root);
    tasksColumn.setCellValueFactory(data -> data.getValue().tasks);
    modifiedColumn.setCellValueFactory(data -> data.getValue().modified);
    table.getSelectionModel().selectedItemProperty().addListener((x, was, now) -> updateButtons());
    table.setOnKeyPressed(event -> {
      if (event.getCode() == KeyCode.DELETE && !locked) {
        if (selected() != null) {
          event.consume();
          onDelete();
        }
      } else if (event.getCode() == KeyCode.INSERT && !locked) {
        event.consume();
        onCreate();
      }
    });
    updateButtons();
  }

  /// Inject the shared context once the whole window is loaded (called by the main
  /// controller).
  public void init(AppContext context, LogController logs) {
    init(context, logs, null);
  }

  public void init(AppContext context, LogController logs, WindowSettings settings) {
    this.context = context;
    this.logs = logs;
    if (settings != null) settings.bindSortOrder(table, "volumesSort");
  }

  /// Rebuild the rows from the manager snapshot keeping the selection by tag
  /// (called on the application thread).
  public void refresh(Manager manager) {
    Row selected = table.getSelectionModel().getSelectedItem();
    String selectedTag = selected == null ? null : selected.volume.tag();
    ObservableList<Row> rows = FXCollections.observableArrayList();
    for (Volume volume : manager.liveVolumes().values()) rows.add(new Row(volume));
    table.getItems().setAll(rows);
    if (!table.getSortOrder().isEmpty()) table.sort();
    if (selectedTag != null) {
      rows.stream().filter(r -> r.volume.tag().equals(selectedTag)).findFirst()
        .ifPresent(r -> table.getSelectionModel().select(r));
    }
  }

  /// Lock/unlock the management actions (a run is in progress).
  public void setActionsDisabled(boolean disabled) {
    locked = disabled;
    updateButtons();
  }

  /// Focus the volumes table and select the first row if nothing is selected yet.
  public void focusTable() {
    if (table.getSelectionModel().getSelectedItem() == null && !table.getItems().isEmpty()) {
      table.getSelectionModel().selectFirst();
    }
    int idx = table.getSelectionModel().getSelectedIndex();
    if (idx >= 0) table.scrollTo(idx);
    table.requestFocus();
  }

  private Row selected() {
    return table.getSelectionModel().getSelectedItem();
  }

  private void updateButtons() {
    boolean none = selected() == null;
    // The creation gates on the run lock too: the queued runnable would silently
    // apply after the run ends with no feedback (mirroring the tasks pane)
    create.setDisable(locked);
    delete.setDisable(locked || none);
  }

  @FXML
  private void onCreate() {
    if (locked) return;
    Dialogs.newVolume(context, logs);
  }

  @FXML
  private void onDelete() {
    if (locked) return;
    deleteVolume();
  }

  // Delete the selected volume mirroring the CLI delete volume flow: the storage file
  // is removed while the directory contents are kept
  private void deleteVolume() {
    Row row = selected();
    if (row == null) return;
    Volume volume = row.volume;
    String title = "Delete Bitferry volume";
    // The tasks stored in the volume go with its storage file, their stored passwords
    // included: the count is the part of the consequence the user cannot see in the dialog
    int taskCount = volume.liveTasks().size();
    Dialogs.confirmAndRun(context, title, b -> b
      .detail(d -> {
        d.row("Volume", s -> s.volumeTag(volume.tag()))
          .row("Root", s -> s.path(volume.root()));
        if (taskCount > 0) {
          d.row("Stored tasks", s -> s.text(taskCount == 1 ? "1 task" : taskCount + " tasks"));
        }
      })
      .paragraph(s -> s.text("Bitferry forgets this volume")
        .text(taskCount == 0 ? "." : " together with the " + (taskCount == 1 ? "task" : taskCount + " tasks")
          + " stored in it and their passwords."))
      .paragraph(s -> s.muted("The files in the folder are not touched: no backup, repository or synced copy is removed."))
      .prompt("Delete this Bitferry volume?"), () -> {
      // Re-resolve the volume on the current manager: the captured row's volume may
      // belong to a manager swapped out by a concurrent reload
      Manager manager = context.manager();
      Volume current = manager.volume(volume.tag());
      if (current == null) throw new BitferryError("Bitferry volume " + volume.tag() + " is no longer registered");
      Path root = current.root();
      current.delete();
      manager.commit();
      if (manager.simulate) {
        logs.log("Simulated Bitferry volume " + AnsiFormat.tag(current.tag()) + " deletion at " + AnsiFormat.path(root));
        context.fireModelChanged();
        return;
      }
      logs.log("Bitferry volume " + AnsiFormat.tag(current.tag()) + " deleted at " + AnsiFormat.path(root));
      // The removal is a filesystem-level change the media watcher cannot observe
      // (the mount set is unchanged): re-probe the manager explicitly. The reload
      // restores the fresh-CLI consistency (the tasks carried only by the deleted
      // volume are dropped along with its storage, the tombstones the commit left
      // in the surviving storages are collected) and swaps the model in wholesale;
      // the reload's own model change notification refreshes the panes. Queued from
      // the operations thread onto itself: it runs right after this action returns.
      context.reload();
    }, logs);
  }
}
