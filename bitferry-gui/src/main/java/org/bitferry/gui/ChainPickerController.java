package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.*;
import javafx.beans.property.*;
import javafx.collections.*;
import javafx.collections.transformation.*;
import javafx.fxml.*;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.text.*;

import java.io.IOException;
import java.util.*;
import java.util.function.*;

/// Controller for the chained endpoint picker dialog (`chain_picker.fxml`).
/// Displays all existing tasks' endpoints (both intact and stale) in a sortable,
/// filterable table and previews any settings that will be borrowed.
public final class ChainPickerController {

  static final class Row {
    final Dialogs.ChainedEndpointChoice choice;
    final SimpleStringProperty tag;
    final SimpleStringProperty operation;
    final SimpleStringProperty side;
    final SimpleStringProperty endpoint;
    final SimpleStringProperty directory;
    final SimpleStringProperty type;
    final SimpleStringProperty encrypted;
    final SimpleStringProperty status;
    final boolean intact;
    final EndpointChain.BorrowedSettings borrowed;
    /// The donor task's endpoint offered for chaining (the `endpoint` text describes it)
    final Endpoint donorEndpoint;

    Row(Dialogs.ChainedEndpointChoice choice, EndpointChain.Side targetSide) {
      this.choice = choice;
      Task donor = choice.donor();
      EndpointChain.Side donorSide = choice.donorSide();
      this.tag = new SimpleStringProperty(donor.tag());

      String op = donor.operation();
      if (donor instanceof Rclone rclone && rclone.usesVault()) {
        op = rclone.encryption().operation() + "+" + op;
      }
      this.operation = new SimpleStringProperty(op);

      String sideName = (donor instanceof Restore && donorSide == EndpointChain.Side.SOURCE)
        || (donor instanceof Backup && donorSide == EndpointChain.Side.DESTINATION)
        ? "repository"
        : donorSide == EndpointChain.Side.SOURCE ? "source" : "destination";
      this.side = new SimpleStringProperty(sideName);

      Endpoint ep = donorSide == EndpointChain.Side.SOURCE ? donor.source() : donor.destination();
      this.donorEndpoint = ep;
      this.endpoint = new SimpleStringProperty(ep.describe());
      this.directory = new SimpleStringProperty(ep instanceof VolumeEndpoint && ep.isIntact() ? ep.processOpts() : "");
      this.borrowed = EndpointChain.borrow(donor, donorSide, targetSide);

      boolean repository = (donor instanceof Backup && donorSide == EndpointChain.Side.DESTINATION)
        || (donor instanceof Restore && donorSide == EndpointChain.Side.SOURCE);
      this.type = new SimpleStringProperty(repository ? "repository" : "directory");
      this.encrypted = new SimpleStringProperty(repository || borrowed != null ? "encrypted" : "");

      this.intact = donor.isIntact();
      this.status = new SimpleStringProperty(intact ? "\u2713 intact" : "\u2717 stale");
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
  private TableColumn<Row, String> operationColumn;

  @FXML
  private TableColumn<Row, String> sideColumn;

  @FXML
  private TableColumn<Row, String> endpointColumn;

  @FXML
  private TableColumn<Row, String> directoryColumn;

  @FXML
  private TableColumn<Row, String> typeColumn;

  @FXML
  private TableColumn<Row, String> encryptedColumn;

  @FXML
  private TableColumn<Row, String> statusColumn;

  @FXML
  private Label borrowNote;

  private final ObservableList<Row> masterRows = FXCollections.observableArrayList();
  private FilteredList<Row> filteredRows;
  private Runnable onConfirm;
  private boolean fittingColumns;
  private boolean resizeFitPending;

  public ChainPickerController() {}

  @FXML
  private void initialize() {
    tagColumn.setCellValueFactory(d -> d.getValue().tag);
    operationColumn.setCellValueFactory(d -> d.getValue().operation);
    sideColumn.setCellValueFactory(d -> d.getValue().side);
    endpointColumn.setCellValueFactory(d -> d.getValue().endpoint);
    directoryColumn.setCellValueFactory(d -> d.getValue().directory);
    typeColumn.setCellValueFactory(d -> d.getValue().type);
    encryptedColumn.setCellValueFactory(d -> d.getValue().encrypted);
    statusColumn.setCellValueFactory(d -> d.getValue().status);

    endpointColumn.setCellFactory(col -> new EndpointTableCell());
    directoryColumn.setCellFactory(col -> tooltipCell());

    statusColumn.setCellFactory(col -> new TableCell<>() {
      {
        TasksController.trackSelectionBar(this, this::updateColors);
      }

      @Override
      protected void updateItem(String item, boolean empty) {
        super.updateItem(item, empty);
        if (empty || item == null) {
          setText(null);
          setTextFill(TasksController.EndpointTableCell.pathColor(false));
          return;
        }
        setText(item);
        updateColors();
      }

      private void updateColors() {
        Row row = getTableRow() != null && getTableRow().getItem() instanceof Row r ? r : null;
        setTextFill(row != null
          ? TasksController.statusColor(row.intact, TasksController.onSelectionBar(this))
          : TasksController.EndpointTableCell.pathColor(false));
      }
    });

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
    table.getSelectionModel().selectedItemProperty().addListener((obs, was, now) -> updateBorrowNote(now));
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

  void init(List<Dialogs.ChainedEndpointChoice> choices, EndpointChain.Side targetSide) {
    masterRows.clear();
    for (Dialogs.ChainedEndpointChoice choice : choices) {
      masterRows.add(new Row(choice, targetSide));
    }
    fitColumnsToContent();
    if (!masterRows.isEmpty()) {
      table.getSelectionModel().selectFirst();
    } else {
      updateBorrowNote(null);
    }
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

  Optional<Dialogs.ChainedEndpointChoice> selectedChoice() {
    Row row = table.getSelectionModel().getSelectedItem();
    return Optional.ofNullable(row).map(r -> r.choice);
  }

  private void applyFilter(String query) {
    String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    if (q.isEmpty()) {
      filteredRows.setPredicate(r -> true);
    } else {
      filteredRows.setPredicate(r ->
        r.tag.get().toLowerCase(Locale.ROOT).contains(q)
          || r.operation.get().toLowerCase(Locale.ROOT).contains(q)
          || r.side.get().toLowerCase(Locale.ROOT).contains(q)
          || r.endpoint.get().toLowerCase(Locale.ROOT).contains(q)
          || r.directory.get().toLowerCase(Locale.ROOT).contains(q)
          || r.type.get().toLowerCase(Locale.ROOT).contains(q)
          || r.encrypted.get().toLowerCase(Locale.ROOT).contains(q)
          || r.status.get().toLowerCase(Locale.ROOT).contains(q));
    }
  }

  private void fitColumnsToContent() {
    if (fittingColumns) return;
    fittingColumns = true;
    try {
      double fixed = fitColumn(tagColumn, r -> r.tag.get(), 20)
        + fitColumn(operationColumn, r -> r.operation.get(), 20)
        + fitColumn(sideColumn, r -> r.side.get(), 20)
        + fitColumn(typeColumn, r -> r.type.get(), 20)
        + fitColumn(encryptedColumn, r -> r.encrypted.get(), 20)
        + fitColumn(statusColumn, r -> r.status.get(), 20);
      double tableWidth = table.getWidth();
      if (tableWidth > 0) {
        double remaining = Math.max(endpointColumn.getMinWidth() + directoryColumn.getMinWidth(), tableWidth - fixed - 18);
        double half = Math.floor(remaining / 2.0);
        endpointColumn.setPrefWidth(Math.max(endpointColumn.getMinWidth(), half));
        directoryColumn.setPrefWidth(Math.max(directoryColumn.getMinWidth(), remaining - half));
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

  private void updateBorrowNote(Row row) {
    if (row == null) {
      borrowNote.setText("Select an endpoint row to chain from.");
      return;
    }
    EndpointChain.BorrowedSettings b = row.borrowed;
    if (b == null) {
      borrowNote.setText("Plain endpoint: no encryption or repository settings to borrow.");
      return;
    }
    // The donor's password is unreadable while the volume keeping it is not attached:
    // the settings come over all the same, the password is entered by hand
    if ("restic".equals(b.backend())) {
      String what = b.password() != null
        ? "repository password" + (b.snapshotScope() != null ? " and the snapshot scope (" + b.snapshotScope() + ")" : "")
        : "repository settings without the password (the volume keeping it is not attached, so the password must be entered by hand)";
      borrowNote.setText("Borrows from " + row.tag.get() + ": " + what + ".");
      return;
    }
    String pw = b.password() != null
      ? "password" + (b.salt() != null && !b.salt().isEmpty() ? " and salt" : "")
      : "crypt options without the password (the volume keeping it is not attached, so the password must be entered by hand)";
    borrowNote.setText("Borrows from " + row.tag.get() + ": " + b.encryptionMode() + " mode and " + pw + ".");
  }

  /// The endpoint cell in line with the tasks table: the volume tag in front of
  /// the path is colored (cyan for intact, red for stale) and displayed with a
  /// smaller font; the path stays volume-relative (the full path has its own column).
  /// The selected-row palette of a focused table is tracked like there (the
  /// shared `TasksController.trackSelectionBar`).
  static final class EndpointTableCell extends TableCell<Row, String> {
    private final HBox box = new HBox();
    private final Label tagLabel = new Label();
    private final Label pathLabel = new Label();
    private boolean stale;

    EndpointTableCell() {
      tagLabel.setStyle(TasksController.EndpointTableCell.TAG_STYLE);
      tagLabel.setMinWidth(Region.USE_PREF_SIZE);
      pathLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
      box.getStyleClass().add("endpoint-box");
      box.setAlignment(Pos.CENTER_LEFT);
      box.setMaxHeight(Region.USE_PREF_SIZE);
      box.getChildren().addAll(tagLabel, pathLabel);

      TasksController.trackSelectionBar(this,
        () -> updateColors(TasksController.onSelectionBar(this)));
    }

    @Override
    protected void updateItem(String item, boolean empty) {
      super.updateItem(item, empty);
      if (empty || item == null) {
        setText(null);
        setGraphic(null);
        setTooltip(null);
        return;
      }
      Row row = getTableRow() != null && getTableRow().getItem() instanceof Row r ? r : null;
      if (row == null && getTableView() != null && getIndex() >= 0 && getIndex() < getTableView().getItems().size()) {
        row = getTableView().getItems().get(getIndex());
      }
      update(row, item);
      setText(null);
      setGraphic(box);
    }

    void update(Row row, String fallback) {
      Endpoint endpoint = row != null ? row.donorEndpoint : null;
      if (endpoint instanceof VolumeEndpoint ve) {
        stale = !ve.isIntact();
        tagLabel.setText(":" + ve.vtag() + ":");
        tagLabel.setVisible(true);
        tagLabel.setManaged(true);
        pathLabel.setText(ve.path().equals(".") ? "" : ve.path());
      } else {
        stale = false;
        tagLabel.setText("");
        tagLabel.setVisible(false);
        tagLabel.setManaged(false);
        pathLabel.setText(fallback != null ? fallback : "");
      }
      setTooltip(fallback != null && !fallback.isEmpty() ? new Tooltip(fallback) : null);
      updateColors(TasksController.onSelectionBar(this));
    }

    void updateColors(boolean selected) {
      pathLabel.setTextFill(TasksController.EndpointTableCell.pathColor(selected));
      tagLabel.setTextFill(TasksController.EndpointTableCell.tagColor(stale, selected));
    }

    Label tagLabel() {
      return tagLabel;
    }

    Label pathLabel() {
      return pathLabel;
    }

    boolean isStale() {
      return stale;
    }
  }

  private static TableCell<Row, String> tooltipCell() {
    return new TableCell<>() {
      @Override
      protected void updateItem(String item, boolean empty) {
        super.updateItem(item, empty);
        if (empty || item == null || item.isEmpty()) {
          setText(item);
          setTooltip(null);
        } else {
          setText(item);
          setTooltip(new Tooltip(item));
        }
      }
    };
  }

  static ChainPickerController load(List<Dialogs.ChainedEndpointChoice> choices, EndpointChain.Side targetSide) {
    try {
      FXMLLoader loader = new FXMLLoader(ChainPickerController.class.getResource("/org/bitferry/gui/chain_picker.fxml"));
      loader.load();
      ChainPickerController controller = loader.getController();
      controller.init(choices, targetSide);
      return controller;
    } catch (IOException e) {
      throw new BitferryError("Chain picker dialog loading failure", e);
    }
  }
}
