package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.task.Task;
import javafx.application.*;
import javafx.beans.property.*;
import javafx.collections.*;
import javafx.collections.transformation.*;
import javafx.fxml.*;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.text.*;

import java.io.IOException;
import java.util.*;
import java.util.function.*;

/// Controller for the volume selection dialog (`volume_picker.fxml`).
/// Displays registered live volumes in a sortable, filterable table using the
/// usual volume coloring rules (cyan tags and theme-aware path colors).
public final class VolumePickerController {

  static final class Row {
    final Volume volume;
    final SimpleStringProperty tag;
    final SimpleStringProperty root;
    final SimpleStringProperty tasks;
    final SimpleStringProperty modified;

    Row(Volume volume) {
      this.volume = volume;
      this.tag = new SimpleStringProperty(volume.tag());
      this.root = new SimpleStringProperty(volume.root().toString());
      Map<String, Task> live = volume.liveTasks();
      long intact = live.values().stream().filter(Task::isIntact).count();
      this.tasks = new SimpleStringProperty(intact + " intact / " + (live.size() - intact) + " stale");
      this.modified = new SimpleStringProperty(volume.isModified() ? "out-of-date" : "up-to-date");
    }
  }

  @FXML
  private VBox root;

  @FXML
  private TextField filter;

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

  private final ObservableList<Row> masterRows = FXCollections.observableArrayList();
  private FilteredList<Row> filteredRows;
  private Runnable onConfirm;
  private boolean fittingColumns;
  private boolean resizeFitPending;

  public VolumePickerController() {}

  @FXML
  private void initialize() {
    tagColumn.setCellValueFactory(d -> d.getValue().tag);
    rootColumn.setCellValueFactory(d -> d.getValue().root);
    tasksColumn.setCellValueFactory(d -> d.getValue().tasks);
    modifiedColumn.setCellValueFactory(d -> d.getValue().modified);

    tagColumn.setCellFactory(col -> new VolumeTagCell());
    rootColumn.setCellFactory(col -> new VolumeRootCell());

    filteredRows = new FilteredList<>(masterRows, r -> true);
    SortedList<Row> sorted = new SortedList<>(filteredRows);
    sorted.comparatorProperty().bind(table.comparatorProperty());
    table.setItems(sorted);

    filter.textProperty().addListener((obs, was, now) -> applyFilter(now));
    table.widthProperty().addListener((obs, was, now) -> {
      if (now.doubleValue() <= 0) return;
      if (was.doubleValue() <= 0) {
        fitColumnsToContent();
      } else if (Math.abs(now.doubleValue() - was.doubleValue()) >= 1.0 && !resizeFitPending) {
        resizeFitPending = true;
        Platform.runLater(() -> {
          resizeFitPending = false;
          fitColumnsToContent();
        });
      }
    });
    table.setRowFactory(tv -> {
      TableRow<Row> row = new TableRow<>();
      row.setOnMouseClicked(event -> {
        if (event.getClickCount() == 2 && !row.isEmpty() && onConfirm != null) {
          onConfirm.run();
        }
      });
      return row;
    });
  }

  void init(List<Volume> volumes) {
    masterRows.clear();
    for (Volume volume : volumes) {
      masterRows.add(new Row(volume));
    }
    fitColumnsToContent();
    if (!masterRows.isEmpty()) {
      table.getSelectionModel().selectFirst();
    }
  }

  private void fitColumnsToContent() {
    if (fittingColumns) return;
    fittingColumns = true;
    try {
      double fixed = fitColumn(tagColumn, r -> r.tag.get(), 20)
        + fitColumn(tasksColumn, r -> r.tasks.get(), 20)
        + fitColumn(modifiedColumn, r -> r.modified.get(), 20);
      double tableWidth = table.getWidth();
      if (tableWidth > 0) {
        double available = Math.max(rootColumn.getMinWidth(), tableWidth - fixed - 18);
        rootColumn.setPrefWidth(available);
        table.setColumnResizePolicy(TableView.UNCONSTRAINED_RESIZE_POLICY);
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
      }
    } finally {
      fittingColumns = false;
    }
  }

  private double fitColumn(TableColumn<Row, String> column, Function<Row, String> extractor, double cellPadding) {
    double max = measureText(column.getText()) + 30;
    for (Row row : masterRows) {
      String value = extractor.apply(row);
      if (value != null && !value.isEmpty()) {
        max = Math.max(max, measureText(value) + cellPadding);
      }
    }
    double width = Math.ceil(max);
    column.setMinWidth(width);
    column.setPrefWidth(width);
    return width;
  }

  private static double measureText(String text) {
    if (text == null || text.isEmpty()) return 0;
    Text helper = new Text(text);
    helper.setFont(Font.getDefault());
    return helper.getLayoutBounds().getWidth();
  }

  void setOnConfirm(Runnable onConfirm) {
    this.onConfirm = onConfirm;
  }

  VBox pane() {
    return root;
  }

  ReadOnlyObjectProperty<Row> selectedRowProperty() {
    return table.getSelectionModel().selectedItemProperty();
  }

  Optional<Volume> selectedVolume() {
    Row row = table.getSelectionModel().getSelectedItem();
    return Optional.ofNullable(row).map(r -> r.volume);
  }

  private void applyFilter(String query) {
    String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    if (q.isEmpty()) {
      filteredRows.setPredicate(r -> true);
    } else {
      filteredRows.setPredicate(r ->
        r.tag.get().toLowerCase(Locale.ROOT).contains(q)
          || r.root.get().toLowerCase(Locale.ROOT).contains(q)
          || r.tasks.get().toLowerCase(Locale.ROOT).contains(q)
          || r.modified.get().toLowerCase(Locale.ROOT).contains(q));
    }
  }

  /// Renders a volume tag with the usual volume tag color (cyan in light/dark themes,
  /// adapting to the focused selection bar).
  static final class VolumeTagCell extends TableCell<Row, String> {
    VolumeTagCell() {
      TasksController.trackSelectionBar(this, this::updateColors);
    }

    @Override
    protected void updateItem(String item, boolean empty) {
      super.updateItem(item, empty);
      if (empty || item == null) {
        setText(null);
        setTooltip(null);
        setTextFill(TasksController.EndpointTableCell.tagColor(false, false));
        return;
      }
      setText(item);
      setTooltip(new Tooltip(item));
      updateColors();
    }

    void updateColors() {
      setTextFill(TasksController.EndpointTableCell.tagColor(false, TasksController.onSelectionBar(this)));
    }
  }

  /// Renders a volume root path with the usual path color and full-path tooltip.
  static final class VolumeRootCell extends TableCell<Row, String> {
    VolumeRootCell() {
      TasksController.trackSelectionBar(this, this::updateColors);
    }

    @Override
    protected void updateItem(String item, boolean empty) {
      super.updateItem(item, empty);
      if (empty || item == null || item.isEmpty()) {
        setText(item);
        setTooltip(null);
        setTextFill(TasksController.EndpointTableCell.pathColor(false));
        return;
      }
      setText(item);
      setTooltip(new Tooltip(item));
      updateColors();
    }

    void updateColors() {
      setTextFill(TasksController.EndpointTableCell.pathColor(TasksController.onSelectionBar(this)));
    }
  }

  static VolumePickerController load(List<Volume> volumes) {
    try {
      FXMLLoader loader = new FXMLLoader(VolumePickerController.class.getResource("/org/bitferry/gui/volume_picker.fxml"));
      loader.load();
      VolumePickerController controller = loader.getController();
      controller.init(volumes);
      return controller;
    } catch (IOException e) {
      throw new BitferryError("Volume picker dialog loading failure", e);
    }
  }
}
