package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.*;
import javafx.beans.property.*;
import javafx.beans.value.*;
import javafx.fxml.*;
import javafx.geometry.*;
import javafx.scene.control.*;
import javafx.scene.control.cell.*;
import javafx.scene.input.*;
import javafx.scene.layout.*;
import javafx.scene.paint.*;
import javafx.scene.text.*;

import java.util.*;
import java.util.function.*;

/// The tasks tab controller: the management actions (create, execute, service,
/// delete) over the tasks listing. The execution/service requests travel through
/// the shared single-flight runner (via the run starter seam), the deletions
/// through the context's operations thread.
public final class TasksController {

  /// The display row snapshot; rebuilt wholesale upon every model change.
  public static final class Row {
    final Task task;
    final BooleanProperty runnable = new SimpleBooleanProperty();
    final StringProperty tag = new SimpleStringProperty();
    final StringProperty operation = new SimpleStringProperty();
    final StringProperty source = new SimpleStringProperty();
    final StringProperty destination = new SimpleStringProperty();
    final StringProperty status = new SimpleStringProperty();
    final boolean intact;
    final boolean missingCredentials;
    final StringProperty vault = new SimpleStringProperty();

    Row(Task task) {
      this.task = task;
      runnable.set(task.isRunnable());
      tag.set(task.tag());
      operation.set(task.displayOperation());
      source.set(formatEndpoint(task.source()));
      destination.set(formatEndpoint(task.destination()));
      intact = task.isIntact();
      missingCredentials = intact && task.hasMissingCredentials();
      status.set(!intact ? "✗ stale" : missingCredentials ? "⚠ missing password" : "✓ intact");
      try {
        Volume volume = task.vaultVolume();
        vault.set(volume.isLive() ? volume.tag() : volume.tag() + " (missing)");
      } catch (BitferryError e) {
        vault.set("");
      }
    }

    public Endpoint sourceEndpoint() {
      return task.source();
    }

    public Endpoint destinationEndpoint() {
      return task.destination();
    }

    public String sourceText() {
      return source.get();
    }

    public String destinationText() {
      return destination.get();
    }

    static String formatEndpoint(Endpoint endpoint) {
      if (endpoint instanceof LocalEndpoint l) {
        return l.root().toString();
      } else if (endpoint instanceof VolumeEndpoint ve) {
        if (ve.isIntact()) {
          try {
            return ":" + ve.vtag() + ": " + ve.processOpts();
          } catch (Exception ignored) {
            return ve.describe();
          }
        } else {
          String sub = ve.path().equals(".") ? "" : ve.path();
          return ":" + ve.vtag() + ": " + sub;
        }
      }
      return endpoint != null ? endpoint.describe() : "";
    }
  }

  /// The run starter seam: the controller requests a run; the main controller
  /// supplies the listener wiring (the status bar and the busy gating live there).
  interface RunStarter {
    /// Start (or request) the run over the specified tags; serve selects the
    /// servicing (integrity/retention) mode.
    void start(List<String> tags, boolean serve);
  }

  @FXML
  private TableView<Row> table;

  @FXML
  private TableColumn<Row, Boolean> runnableColumn;

  @FXML
  private TableColumn<Row, String> tagColumn;

  @FXML
  private TableColumn<Row, String> operationColumn;

  @FXML
  private TableColumn<Row, String> sourceColumn;

  @FXML
  private TableColumn<Row, String> destinationColumn;

  @FXML
  private TableColumn<Row, String> statusColumn;

  @FXML
  private TableColumn<Row, String> vaultColumn;

  @FXML
  private ScrollPane sidebarScroll;

  @FXML
  private VBox sidebar;

  @FXML
  private Button wizard;

  @FXML
  private Button create;

  @FXML
  private Button modify;

  @FXML
  private Button massAll;

  @FXML
  private Button massNone;

  @FXML
  private Button massInvert;

  @FXML
  private Button execute;

  @FXML
  private Button serve;

  @FXML
  private Button repair;

  @FXML
  private Button delete;

  private AppContext context;
  private LogController logs;
  private RunStarter runStarter;

  // The run-in-progress lock: the management actions are disabled while a run is going
  private boolean locked;

  public TasksController() {}

  // The display wiring (no context needed yet)
  @FXML
  private void initialize() {
    Icons.equip(wizard, Icons.Symbol.WAND);
    Icons.equip(create, Icons.Symbol.PLUS);
    Icons.equip(modify, Icons.Symbol.EDIT);
    Icons.equip(massAll, Icons.Symbol.ALL_ON);
    Icons.equip(massNone, Icons.Symbol.ALL_OFF);
    Icons.equip(massInvert, Icons.Symbol.INVERT);
    Icons.equip(execute, Icons.Symbol.PLAY);
    Icons.equip(serve, Icons.Symbol.SERVE);
    Icons.equip(repair, Icons.Symbol.WRENCH);
    Icons.equip(delete, Icons.Symbol.DELETE);
    sidebarScroll.setMinWidth(Region.USE_PREF_SIZE);
    sidebar.setMinWidth(Region.USE_PREF_SIZE);
    for (Button button : List.of(wizard, create, modify, massAll, massNone, massInvert, execute, serve, repair, delete)) {
      button.setMinWidth(Region.USE_PREF_SIZE);
    }

    table.setEditable(true);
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
    // The custom cell (not CheckBoxTableCell): its bidirectional binding writes the
    // STALE visual state of a reused cell into the next row's property on every
    // table rebuild — flipping the flags arbitrarily. The explicit cell sets the
    // state from the row's snapshot and persists only the user's own clicks (the
    // snapshot follows the click: the re-renders — the scrolling, the resizing —
    // must not repaint the stale pre-click state over the user's toggle).
    runnableColumn.setCellValueFactory(data -> data.getValue().runnable);
    runnableColumn.setCellFactory(column -> new TableCell<>() {
      private final CheckBox checkBox = new CheckBox();
      {
        checkBox.setOnAction(event -> {
          if (locked) {
            if (getTableRow() != null && getTableRow().getItem() instanceof Row row) {
              checkBox.setSelected(row.runnable.get());
            }
            return;
          }
          if (getTableRow() != null && getTableRow().getItem() instanceof Row row) {
            setRunnable(row, checkBox.isSelected());
          }
        });
      }

      @Override
      protected void updateItem(Boolean item, boolean empty) {
        super.updateItem(item, empty);
        Row row = getTableRow() != null && getTableRow().getItem() instanceof Row r ? r : null;
        if (empty || row == null) {
          setGraphic(null);
          return;
        }
        checkBox.setDisable(locked);
        checkBox.setSelected(row.runnable.get());
        setGraphic(checkBox);
      }
    });
    tagColumn.setCellValueFactory(data -> data.getValue().tag);
    operationColumn.setCellValueFactory(data -> data.getValue().operation);
    sourceColumn.setCellValueFactory(data -> data.getValue().source);
    sourceColumn.setCellFactory(column -> new EndpointTableCell(Row::sourceEndpoint));
    destinationColumn.setCellValueFactory(data -> data.getValue().destination);
    destinationColumn.setCellFactory(column -> new EndpointTableCell(Row::destinationEndpoint));
    vaultColumn.setCellValueFactory(data -> data.getValue().vault);
    statusColumn.setCellValueFactory(data -> data.getValue().status);
    statusColumn.setCellFactory(column -> new TableCell<>() {
      private final Label label = new Label();
      {
        trackSelectionBar(this, this::updateColors);
      }

      @Override
      protected void updateItem(String item, boolean empty) {
        super.updateItem(item, empty);
        if (empty || item == null) {
          setGraphic(null);
          return;
        }
        label.setText(item);
        updateColors();
        setGraphic(label);
      }

      private void updateColors() {
        Row row = getTableRow() != null && getTableRow().getItem() instanceof Row r ? r : null;
        label.setTextFill(row != null ? statusColor(row.intact && !row.missingCredentials, onSelectionBar(this)) : EndpointTableCell.pathColor(false));
      }
    });
    table.setRowFactory(tv -> {
      TableRow<Row> row = new TableRow<>();
      row.setOnMouseClicked(event -> {
        if (event.getClickCount() == 2 && !row.isEmpty()) {
          onModify();
        }
      });
      return row;
    });
    // The keyboard counterparts of the row double click, the Wizard button, the
    // Execute button, the Delete button and the per-task execution toggles:
    // Enter edits the selected task, consuming the key (or the window's default
    // Execute button would fire along — a selected row keeps the key to itself
    // even while a run locks the editing); Ctrl+Enter runs the selected task
    // alone; Insert starts the new task wizard; Delete requests deletion of the
    // selected task; +/-/* enable/disable/invert the selected task's execution
    // state
    KeyCombination keyModify = new KeyCodeCombination(KeyCode.ENTER);
    KeyCombination keyExecuteSelected = new KeyCodeCombination(KeyCode.ENTER, KeyCombination.SHORTCUT_DOWN);
    table.setOnKeyPressed(event -> {
      KeyCode code = event.getCode();
      if (keyModify.match(event)) {
        if (selected() != null) {
          event.consume();
          onModify();
        }
      } else if (keyExecuteSelected.match(event) && !locked) {
        if (selected() != null) {
          event.consume();
          onExecute();
        }
      } else if (code == KeyCode.INSERT && !locked) {
        event.consume();
        onCreateWizard();
      } else if (code == KeyCode.DELETE && !locked) {
        if (selected() != null) {
          event.consume();
          onDelete();
        }
      } else if (!locked && selected() instanceof Row row) {
        if (code == KeyCode.ADD || code == KeyCode.PLUS
            || (code == KeyCode.EQUALS && event.isShiftDown()) || "+".equals(event.getText())) {
          event.consume();
          setRunnable(row, true);
        } else if (code == KeyCode.SUBTRACT || code == KeyCode.MINUS || "-".equals(event.getText())) {
          event.consume();
          setRunnable(row, false);
        } else if (code == KeyCode.MULTIPLY || code == KeyCode.ASTERISK
            || (code == KeyCode.DIGIT8 && event.isShiftDown()) || "*".equals(event.getText())) {
          event.consume();
          setRunnable(row, !row.runnable.get());
        }
      }
    });
    table.getSelectionModel().selectedItemProperty().addListener((x, was, now) -> updateButtons());
    updateButtons();
  }

  /// Inject the shared context and the run starter once the whole window is loaded
  /// (called by the main controller).
  public void init(AppContext context, LogController logs, RunStarter runStarter) {
    init(context, logs, runStarter, null);
  }

  public void init(AppContext context, LogController logs, RunStarter runStarter, WindowSettings settings) {
    this.context = context;
    this.logs = logs;
    this.runStarter = runStarter;
    if (settings != null) settings.bindSortOrder(table, "tasksSort");
  }

  /// Rebuild the rows from the manager snapshot keeping the selection by tag
  /// (called on the application thread). Stale tasks are shown only when enabled.
  public void refresh(Manager manager) {
    Row selected = table.getSelectionModel().getSelectedItem();
    String selectedTag = selected == null ? null : selected.task.tag();
    boolean showStale = context != null && context.showStale();
    List<Row> rows = new ArrayList<>();
    for (Task task : manager.liveTasks().values()) {
      if (showStale || task.isIntact()) {
        rows.add(new Row(task));
      }
    }
    table.getItems().setAll(rows);
    fitColumnsToContent();
    if (!table.getSortOrder().isEmpty()) table.sort();
    if (selectedTag != null) {
      rows.stream().filter(r -> r.task.tag().equals(selectedTag)).findFirst()
        .ifPresent(r -> table.getSelectionModel().select(r));
    }
    updateButtons();
  }

  private boolean fittingColumns;
  private boolean resizeFitPending;

  private void fitColumnsToContent() {
    if (fittingColumns) return;
    fittingColumns = true;
    try {
      double fixed = fitColumn(runnableColumn, r -> "", 20)
        + fitColumn(tagColumn, r -> r.tag.get(), 20)
        + fitColumn(operationColumn, r -> r.operation.get(), 20)
        + fitColumn(statusColumn, r -> r.status.get(), 20)
        + fitColumn(vaultColumn, r -> r.vault.get(), 20);
      double tableWidth = table.getWidth();
      if (tableWidth > 0) {
        double remaining = Math.max(sourceColumn.getMinWidth() + destinationColumn.getMinWidth(), tableWidth - fixed - 18);
        double half = Math.floor(remaining / 2.0);
        sourceColumn.setPrefWidth(Math.max(sourceColumn.getMinWidth(), half));
        destinationColumn.setPrefWidth(Math.max(destinationColumn.getMinWidth(), remaining - half));
        // Re-apply CONSTRAINED_RESIZE_POLICY so existing laid-out column widths
        // re-distribute to the updated prefWidths instead of pushing trailing columns off-screen.
        table.setColumnResizePolicy(TableView.UNCONSTRAINED_RESIZE_POLICY);
        table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
      }
    } finally {
      fittingColumns = false;
    }
  }

  private double fitColumn(TableColumn<Row, ?> column, Function<Row, String> extractor, double cellPadding) {
    double max = measureText(column.getText()) + 30;
    for (Row row : table.getItems()) {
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

  /// Lock/unlock the management actions (a run is in progress).
  public void setActionsDisabled(boolean disabled) {
    locked = disabled;
    updateButtons();
    table.refresh();
  }

  /// Focus the tasks table and select the first row if nothing is selected yet.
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
    Row row = selected();
    boolean none = row == null;
    boolean stale = none || !row.task.isIntact();
    create.setDisable(locked);
    wizard.setDisable(locked);
    massAll.setDisable(locked);
    massNone.setDisable(locked);
    massInvert.setDisable(locked);
    modify.setDisable(locked || none);
    execute.setDisable(locked || stale);
    serve.setDisable(locked || stale);
    repair.setDisable(locked || stale);
    delete.setDisable(locked || none);
  }

  /// The mass checkbox controls: all on / all off / invert over every live task.
  /// Session-only: the toggles change the runtime execution status without
  /// touching the persisted descriptor. The model change notification rides the
  /// mutation: without it the row snapshots (and hence the checkboxes) keep
  /// rendering the stale states while the mass runs honor the flipped flags —
  /// "All Off" followed by Execute All runs nothing, looking like the buttons
  /// do nothing at all.
  /// Update the row's runnable snapshot immediately and marshal the model mutation
  /// onto the operations executor (mirroring the mass toggles).
  private void setRunnable(Row row, boolean selected) {
    row.runnable.set(selected);
    table.refresh();
    context.operations().execute(() -> {
      Task current = context.manager().task(row.task.tag());
      if (current != null) current.setRunnable(selected);
      context.fireModelChanged();
    });
  }

  private void setMassAll(boolean value) {
    context.operations().execute(() -> {
      Manager manager = context.manager();
      for (Task t : manager.liveTasks().values()) t.setRunnable(value);
      context.fireModelChanged();
    });
  }

  private void invertMass() {
    context.operations().execute(() -> {
      Manager manager = context.manager();
      for (Task t : manager.liveTasks().values()) t.setRunnable(!t.isRunnable());
      context.fireModelChanged();
    });
  }

  @FXML
  private void onMassAll() {
    if (locked) return;
    setMassAll(true);
  }

  @FXML
  private void onMassNone() {
    if (locked) return;
    setMassAll(false);
  }

  @FXML
  private void onMassInvert() {
    if (locked) return;
    invertMass();
  }

  @FXML
  private void onCreate() {
    Dialogs.newTask(context, logs, () -> locked);
  }

  // The guided creation for the users the advanced form does not serve
  @FXML
  private void onCreateWizard() {
    Dialogs.newTaskWizard(context, logs, () -> locked);
  }

  @FXML
  private void onModify() {
    Row row = selected();
    if (row == null || locked) return;
    Dialogs.modifyTask(context, logs, row.task, () -> locked);
  }

  // Run or service the selected task through the shared single-flight runner
  @FXML
  private void onExecute() {
    Row row = selected();
    if (row == null || locked || !row.task.isIntact()) return;
    runStarter.start(List.of(row.task.tag()), false);
  }

  @FXML
  private void onServe() {
    Row row = selected();
    if (row == null || locked || !row.task.isIntact()) return;
    runStarter.start(List.of(row.task.tag()), true);
  }

  // Repair the selected task's backend via the repair operations registry (e.g.
  // removing the stale repository locks): the dialog previews the operation's
  // dry-run report before the explicit confirmation
  @FXML
  private void onRepair() {
    Row row = selected();
    if (row == null || locked || !row.task.isIntact()) return;
    Dialogs.repairTask(context, logs, row.task);
  }

  // Delete the selected task recording the deletion tombstone into the storages
  @FXML
  private void onDelete() {
    Row row = selected();
    if (row == null || locked) return;
    Task task = row.task;
    // The deletion drops the stored credentials too: for the tasks keeping a password
    // (the backups, the encrypted copies) that is the part the user must not overlook
    boolean keepsPassword = task.usesVault();
    Dialogs.confirmAndRun(context, "Delete task", b -> b
      .detail(d -> d
        .row("Task", s -> s.bold(task.tag()))
        .row("Summary", s -> s.mono(task.describe())))
      .paragraph(s -> s.text("The task is removed from Bitferry.")
        .text(keepsPassword
          ? " Bitferry also forgets the password it stored for this task: without that password the data it protected cannot be read."
          : ""))
      .paragraph(s -> s.muted("The data the task put at its destination stays where it is: no backup, repository or synced copy is removed."))
      .prompt("Delete this task?"),
      () -> {
        // Re-resolve the task on the current manager: the captured row's task may
        // belong to a manager swapped out by a concurrent reload
        Manager manager = context.manager();
        Task current = manager.task(task.tag());
        if (current == null) throw new BitferryError("Task " + task.tag() + " is no longer registered");
        current.delete();
        manager.commit();
        if (manager.simulate) {
          logs.log("Simulated task " + AnsiFormat.tag(current.tag()) + " deletion");
          context.fireModelChanged();
          return;
        }
        logs.log("Task " + AnsiFormat.tag(current.tag()) + " deleted");
        // Re-probe the manager mirroring the volume deletion flow: the reload's
        // garbage collection retires the tombstone right away when all the referred
        // volumes are visible (the storages are cleaned by the following commits),
        // and the wholesale swap keeps the GUI consistent with the fresh-CLI state.
        context.reload();
      }, logs);
  }

  /// The status color shared with the chain picker's status column: green for
  /// the intact tasks, red for the stale ones. A selected row of a focused table
  /// swaps the colors for the plain extremes instead — white for the positives,
  /// black for the negatives — which keep their contrast whatever paints the
  /// selection bar (see [trackSelectionBar]).
  static Color statusColor(boolean intact, boolean selected) {
    if (Themes.isDark()) {
      return selected ? (intact ? Color.WHITE : Color.web("#ffcdd2"))
        : Color.web(intact ? "#6ccb5f" : "#ff7b72");
    }
    Themes.Preset preset = Themes.currentPreset();
    if (selected && (preset == Themes.Preset.MODENA || preset == Themes.Preset.TRANSIT_LIGHT)) {
      return intact ? Color.WHITE : Color.BLACK;
    }
    return Color.web(intact ? "#2e7d32" : "#c62828");
  }

  /// The selected-row palette (the `selected` colors here and in the endpoint
  /// cell below) belongs to a selected row of a focused table. A cell itself is
  /// never selected under the row selection mode (only its row is), and the bar
  /// of an unfocused table is light grey, where the white is unreadable, so the
  /// plain palette stays there: hence `refresh` re-renders the palette (typically
  /// off [onSelectionBar]) whenever the cell's row changes its selection, its
  /// table changes its focus, or the active theme changes (even between two light themes).
  static void trackSelectionBar(TableCell<?, ?> cell, Runnable refresh) {
    ChangeListener<Object> barChanged = (obs, was, now) -> refresh.run();
    cell.getProperties().put("bitferry.themeBarListener", barChanged);
    Themes.presetProperty().addListener(new WeakChangeListener<>(barChanged));
    cell.tableRowProperty().addListener((obs, wasRow, row) -> {
      if (wasRow != null) wasRow.selectedProperty().removeListener(barChanged);
      if (row != null) row.selectedProperty().addListener(barChanged);
      refresh.run();
    });
    cell.tableViewProperty().addListener((obs, wasTable, table) -> {
      if (wasTable != null) wasTable.focusedProperty().removeListener(barChanged);
      if (table != null) table.focusedProperty().addListener(barChanged);
      refresh.run();
    });
  }

  /// Whether the cell's row sits on the selection bar of a focused table (or any
  /// selected row in Transit themes, which paint the accent bar even unfocused)
  static boolean onSelectionBar(TableCell<?, ?> cell) {
    if (cell.getTableRow() == null || !cell.getTableRow().isSelected()) return false;
    Themes.Preset preset = Themes.currentPreset();
    if (preset == Themes.Preset.TRANSIT_LIGHT || preset == Themes.Preset.TRANSIT_DARK) {
      return true;
    }
    return cell.getTableView() != null && cell.getTableView().isFocused();
  }

  /// The custom table cell for source and destination endpoints rendering full paths
  /// with volume tags colored (cyan for intact, red for stale) and intact volume tags
  /// displayed with a smaller font.
  static final class EndpointTableCell extends TableCell<Row, String> {
    private final Function<Row, Endpoint> endpointExtractor;
    private final HBox box = new HBox();
    private final Label tagLabel = new Label();
    private final Label pathLabel = new Label();
    private final Tooltip tooltip = new Tooltip();
    private boolean isStale;

    // The endpoint look shared with the chain picker's endpoint column (the
    // ChainPickerController.EndpointTableCell): the volume tags are displayed with
    // a smaller font, colored cyan for the intact volumes and red for the stale
    // ones. A selected row of a focused table swaps the colors for the plain
    // extremes (see [statusColor]): white for the existing volumes, black for the
    // missing ones, the path turning white alike
    static final String TAG_STYLE = "-fx-font-size: 0.85em;";

    static Color tagColor(boolean stale, boolean selected) {
      if (Themes.isDark()) {
        return selected ? (stale ? Color.web("#ffcdd2") : Color.web("#80deea"))
          : Color.web(stale ? "#ff7b72" : "#4cc2ff");
      }
      Themes.Preset preset = Themes.currentPreset();
      if (selected && (preset == Themes.Preset.MODENA || preset == Themes.Preset.TRANSIT_LIGHT)) {
        return stale ? Color.BLACK : Color.WHITE;
      }
      return Color.web(stale ? "#c62828" : "#00838f");
    }

    static Color pathColor(boolean selected) {
      if (Themes.isDark()) {
        return selected ? Color.WHITE : Color.web("#e6edf3");
      }
      Themes.Preset preset = Themes.currentPreset();
      if (selected && (preset == Themes.Preset.MODENA || preset == Themes.Preset.TRANSIT_LIGHT)) {
        return Color.WHITE;
      }
      return Color.web("#222222");
    }

    EndpointTableCell(Function<Row, Endpoint> endpointExtractor) {
      this.endpointExtractor = endpointExtractor;
      tagLabel.setStyle(TAG_STYLE);
      tagLabel.setMinWidth(Region.USE_PREF_SIZE);
      pathLabel.setTextOverrun(OverrunStyle.ELLIPSIS);
      HBox.setHgrow(pathLabel, Priority.ALWAYS);
      box.getStyleClass().add("endpoint-box");
      box.setAlignment(Pos.CENTER_LEFT);
      box.setMaxHeight(Region.USE_PREF_SIZE);
      box.getChildren().addAll(tagLabel, pathLabel);

      trackSelectionBar(this, () -> updateColors(onSelectionBar(this)));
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
      Endpoint endpoint = row != null ? endpointExtractor.apply(row) : null;
      render(endpoint, fallback);
      updateColors(onSelectionBar(this));
    }

    private void updateTooltip(String text) {
      if (text == null || text.isEmpty()) {
        setTooltip(null);
      } else {
        tooltip.setText(text);
        if (getTooltip() != tooltip) setTooltip(tooltip);
      }
    }

    private void render(Endpoint endpoint, String fallback) {
      if (endpoint instanceof LocalEndpoint l) {
        isStale = false;
        tagLabel.setText("");
        tagLabel.setVisible(false);
        tagLabel.setManaged(false);
        String path = l.root().toString();
        pathLabel.setText(path);
        updateTooltip(path);
      } else if (endpoint instanceof VolumeEndpoint ve) {
        tagLabel.setText(":" + ve.vtag() + ": ");
        tagLabel.setVisible(true);
        tagLabel.setManaged(true);
        if (ve.isIntact()) {
          isStale = false;
          String fullPath;
          try {
            fullPath = ve.processOpts();
          } catch (Exception e) {
            fullPath = ve.describe();
          }
          pathLabel.setText(fullPath);
          updateTooltip(":" + ve.vtag() + ": " + fullPath);
        } else {
          isStale = true;
          String sub = ve.path().equals(".") ? "" : ve.path();
          pathLabel.setText(sub);
          updateTooltip(ve.describe() + " (volume missing)");
        }
      } else {
        isStale = false;
        tagLabel.setText("");
        tagLabel.setVisible(false);
        tagLabel.setManaged(false);
        pathLabel.setText(fallback != null ? fallback : "");
        updateTooltip(fallback);
      }
    }

    void updateColors(boolean selected) {
      pathLabel.setTextFill(pathColor(selected));
      tagLabel.setTextFill(tagColor(isStale, selected));
    }

    Label tagLabel() {
      return tagLabel;
    }

    Label pathLabel() {
      return pathLabel;
    }

    boolean isStale() {
      return isStale;
    }
  }
}
