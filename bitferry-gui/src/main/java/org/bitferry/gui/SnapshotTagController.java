package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.*;
import javafx.beans.property.*;
import javafx.collections.*;
import javafx.collections.transformation.*;
import javafx.fxml.*;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.text.*;

import java.io.*;
import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/// Controller for `snapshot_tag.fxml`: displays local backup task scope candidates
/// immediately and extracts snapshot details from the target Restic repository
/// asynchronously in a sortable, filterable table.
public final class SnapshotTagController {

  private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  static final class Row {
    final String tag;
    final SimpleStringProperty task;
    final SimpleStringProperty source;
    final SimpleStringProperty host;
    final SimpleStringProperty user;
    final SimpleStringProperty snapshot;
    final SimpleStringProperty date;

    Row(String tag, String task, String source, String host, String user, String snapshot, String date) {
      this.tag = tag;
      this.task = new SimpleStringProperty(task);
      this.source = new SimpleStringProperty(source);
      this.host = new SimpleStringProperty(host);
      this.user = new SimpleStringProperty(user);
      this.snapshot = new SimpleStringProperty(snapshot);
      this.date = new SimpleStringProperty(date);
    }
  }

  @FXML
  private VBox root;

  @FXML
  private ProgressIndicator progress;

  @FXML
  private Label statusLabel;

  @FXML
  private Button scanBtn;

  @FXML
  private TextField filter;

  @FXML
  private TableView<Row> table;

  @FXML
  private TableColumn<Row, String> taskColumn;

  @FXML
  private TableColumn<Row, String> sourceColumn;

  @FXML
  private TableColumn<Row, String> hostColumn;

  @FXML
  private TableColumn<Row, String> userColumn;

  @FXML
  private TableColumn<Row, String> snapshotColumn;

  @FXML
  private TableColumn<Row, String> dateColumn;

  private AppContext context;
  private Endpoint repository;
  private String password;
  private String initialTag;
  private Runnable onConfirm = () -> {};

  private final ObservableList<Row> masterRows = FXCollections.observableArrayList();
  private FilteredList<Row> filteredRows;
  private final Set<String> discoveredTags = new LinkedHashSet<>();
  private final AtomicLong scanSeq = new AtomicLong();
  private volatile CompletableFuture<Void> activeScan = CompletableFuture.completedFuture(null);

  public SnapshotTagController() {}

  @FXML
  private void initialize() {
    scanBtn.setMinWidth(Region.USE_PREF_SIZE);
    Icons.equip(scanBtn, Icons.Symbol.REFRESH);

    taskColumn.setCellValueFactory(d -> d.getValue().task);
    sourceColumn.setCellValueFactory(d -> d.getValue().source);
    hostColumn.setCellValueFactory(d -> d.getValue().host);
    userColumn.setCellValueFactory(d -> d.getValue().user);
    snapshotColumn.setCellValueFactory(d -> d.getValue().snapshot);
    dateColumn.setCellValueFactory(d -> d.getValue().date);

    taskColumn.setCellFactory(col -> tooltipCell());
    sourceColumn.setCellFactory(col -> tooltipCell());
    hostColumn.setCellFactory(col -> tooltipCell());

    filteredRows = new FilteredList<>(masterRows, r -> true);
    SortedList<Row> sorted = new SortedList<>(filteredRows);
    sorted.comparatorProperty().bind(table.comparatorProperty());
    table.setItems(sorted);

    filter.textProperty().addListener((obs, was, now) -> applyFilter(now));
    table.widthProperty().addListener((obs, was, now) -> {
      if (now.doubleValue() > 0) fitColumnsToContent();
    });
    table.setRowFactory(tv -> {
      TableRow<Row> row = new TableRow<>();
      row.setOnMouseClicked(event -> {
        if (event.getClickCount() == 2 && !row.isEmpty()) {
          onConfirm.run();
        }
      });
      return row;
    });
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

  private void applyFilter(String query) {
    String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    if (q.isEmpty()) {
      filteredRows.setPredicate(r -> true);
    } else {
      filteredRows.setPredicate(r ->
        r.task.get().toLowerCase(Locale.ROOT).contains(q)
          || r.source.get().toLowerCase(Locale.ROOT).contains(q)
          || r.host.get().toLowerCase(Locale.ROOT).contains(q)
          || r.user.get().toLowerCase(Locale.ROOT).contains(q)
          || r.snapshot.get().toLowerCase(Locale.ROOT).contains(q)
          || r.date.get().toLowerCase(Locale.ROOT).contains(q));
    }
  }

  void setOnConfirm(Runnable onConfirm) {
    this.onConfirm = onConfirm != null ? onConfirm : () -> {};
  }

  ReadOnlyObjectProperty<Row> selectedRowProperty() {
    return table.getSelectionModel().selectedItemProperty();
  }

  void init(AppContext context, Endpoint repository, String password, String initialTag) {
    this.context = context;
    this.repository = repository;
    this.password = password;
    this.initialTag = initialTag != null ? initialTag.trim() : "";

    populateLocalCandidates(null);
    startScan();
  }

  private void populateLocalCandidates(List<Snapshot> snapshots) {
    List<Row> rows = new ArrayList<>();

    Map<String, Snapshot> tagToSnapshot = new LinkedHashMap<>();
    if (snapshots != null) {
      for (Snapshot s : snapshots) {
        String btTag = bitferryTaskTag(s);
        if (!btTag.isEmpty()) {
          tagToSnapshot.putIfAbsent(btTag, s);
        }
      }
    }

    Set<String> addedTags = new LinkedHashSet<>();
    if (context != null && repository != null) {
      for (String cTag : Restore.scopeCandidates(context.manager(), repository)) {
        Task t = context.manager().tasks().get(cTag);
        Snapshot latest = tagToSnapshot.get(cTag);
        String sourceDesc = latest != null && !latest.paths().isEmpty()
          ? String.join(", ", latest.paths())
          : (t instanceof Backup b ? b.source().describe() : "Local backup task");
        String hostDesc = latest != null && latest.hostname() != null ? latest.hostname() : "";
        String userDesc = latest != null && latest.username() != null ? latest.username() : "";
        String shortDesc = latest != null && latest.shortId() != null ? latest.shortId() : "";
        String dateDesc = latest != null ? formatSnapshotTime(latest.time()) : "";
        rows.add(new Row(cTag, cTag, sourceDesc, hostDesc, userDesc, shortDesc, dateDesc));
        addedTags.add(cTag);
      }
    }

    if (snapshots != null) {
      for (Snapshot s : snapshots) {
        String btTag = bitferryTaskTag(s);
        if (!btTag.isEmpty() && !addedTags.add(btTag)) {
          continue;
        }
        String selectionTag = !btTag.isEmpty()
          ? btTag
          : s.tags().stream().filter(t -> !Tags.MARKER.equals(t)).findFirst().orElse(s.shortId() != null ? s.shortId() : "");
        String pathDesc = s.paths().isEmpty() ? "" : String.join(", ", s.paths());
        String hostDesc = s.hostname() != null ? s.hostname() : "";
        String userDesc = s.username() != null ? s.username() : "";
        String shortDesc = s.shortId() != null ? s.shortId() : "";
        String dateDesc = formatSnapshotTime(s.time());
        rows.add(new Row(selectionTag, btTag, pathDesc, hostDesc, userDesc, shortDesc, dateDesc));
        if (!btTag.isEmpty()) discoveredTags.add(btTag);
      }
    }

    Row prevSelected = table.getSelectionModel().getSelectedItem();
    String preferredTag = prevSelected != null ? prevSelected.tag : initialTag;
    masterRows.setAll(rows);
    fitColumnsToContent();

    if (!rows.isEmpty()) {
      Row toSelect = rows.stream()
        .filter(r -> r.tag.equals(preferredTag))
        .findFirst()
        .orElse(rows.getFirst());
      table.getSelectionModel().select(toSelect);
    }
  }

  private void fitColumnsToContent() {
    double fixed = fitColumn(taskColumn, r -> r.task.get(), 20)
      + fitColumn(hostColumn, r -> r.host.get(), 20)
      + fitColumn(userColumn, r -> r.user.get(), 20)
      + fitColumn(snapshotColumn, r -> r.snapshot.get(), 20)
      + fitColumn(dateColumn, r -> r.date.get(), 20);
    double tableWidth = table.getWidth();
    if (tableWidth > 0) {
      // Reserve scrollbar/border slack so the rightmost Date column never overflows the viewport
      double available = Math.max(sourceColumn.getMinWidth(), tableWidth - fixed - 18);
      sourceColumn.setPrefWidth(available);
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
    column.setMaxWidth(width);
    return width;
  }

  private static double measureText(String text) {
    if (text == null || text.isEmpty()) return 0;
    Text helper = new Text(text);
    helper.setFont(Font.getDefault());
    return helper.getLayoutBounds().getWidth();
  }

  /// Return the tag immediately following [Tags#MARKER] in the snapshot's tag list,
  /// or an empty string if the snapshot was not made by Bitferry.
  static String bitferryTaskTag(Snapshot snapshot) {
    if (snapshot == null || snapshot.tags().isEmpty()) return "";
    List<String> tags = snapshot.tags();
    int markerIdx = tags.indexOf(Tags.MARKER);
    if (markerIdx >= 0 && markerIdx + 1 < tags.size()) {
      return tags.get(markerIdx + 1);
    }
    return "";
  }

  private void startScan() {
    if (repository == null) {
      setScanning(false, "The repository is not specified: the entries of the local backup tasks are shown.");
      scanBtn.setDisable(true);
      activeScan = CompletableFuture.completedFuture(null);
      return;
    }
    // The repository folder may be absent (its Bitferry volume is not attached): say
    // so instead of running restic into a failure
    if (!Restic.isRepository(repository)) {
      String location;
      try {
        location = repository.processOpts();
      } catch (BitferryError e) {
        location = null;
      }
      setScanning(false, location == null
        ? "The repository is not available now (its Bitferry volume is not attached): the entries of the local backup tasks are shown."
        : "No Restic repository was found at " + location + " (the Bitferry volume holding it may not be attached): the entries of the local backup tasks are shown.");
      scanBtn.setDisable(true);
      activeScan = CompletableFuture.completedFuture(null);
      return;
    }
    if (password == null || password.isEmpty()) {
      setScanning(false, "The repository password is not set: enter it under Security to read the snapshots of the repository.");
      scanBtn.setDisable(true);
      activeScan = CompletableFuture.completedFuture(null);
      return;
    }
    if (context == null) {
      setScanning(false, "The repository cannot be read here: the entries of the local backup tasks are shown.");
      scanBtn.setDisable(true);
      activeScan = CompletableFuture.completedFuture(null);
      return;
    }

    long seq = scanSeq.incrementAndGet();
    setScanning(true, "Reading the snapshots of the repository...");

    Manager mgr = context.manager();
    activeScan = CompletableFuture.runAsync(() -> {
      try {
        List<Snapshot> snapshots = Restore.repositorySnapshots(mgr, repository, password);
        Platform.runLater(() -> {
          if (scanSeq.get() != seq) return;
          populateLocalCandidates(snapshots);
          long tagCount = snapshots.stream()
            .flatMap(s -> s.tags().stream())
            .filter(t -> !Tags.MARKER.equals(t))
            .distinct()
            .count();
          setScanning(false, "Found " + snapshots.size() + (snapshots.size() == 1 ? " snapshot, " : " snapshots, ")
            + tagCount + (tagCount == 1 ? " tag." : " tags."));
        });
      } catch (RuntimeException e) {
        Platform.runLater(() -> {
          if (scanSeq.get() != seq) return;
          setScanning(false, "The repository could not be read: " + Dialogs.describe(e));
        });
      }
    }, context.operations());
  }

  private void setScanning(boolean scanning, String status) {
    progress.setVisible(scanning);
    progress.setManaged(scanning);
    scanBtn.setDisable(scanning);
    statusLabel.setText(status);
  }

  @FXML
  private void onScan() {
    startScan();
  }

  VBox pane() {
    return root;
  }

  String selectedTag() {
    Row selected = table.getSelectionModel().getSelectedItem();
    return selected != null ? selected.tag : initialTag;
  }

  Set<String> discoveredTags() {
    return Collections.unmodifiableSet(new LinkedHashSet<>(discoveredTags));
  }

  CompletableFuture<Void> activeScan() {
    return activeScan;
  }

  private static String formatSnapshotTime(String iso) {
    if (iso == null || iso.isEmpty()) return "";
    try {
      return OffsetDateTime.parse(iso).format(TIME_FMT);
    } catch (Exception e) {
      return iso.length() >= 16 ? iso.substring(0, 16).replace('T', ' ') : iso;
    }
  }

  static SnapshotTagController load(AppContext context, Endpoint repository, String password, String initialTag) {
    try {
      FXMLLoader loader = new FXMLLoader(SnapshotTagController.class.getResource("/org/bitferry/gui/snapshot_tag.fxml"));
      loader.load();
      SnapshotTagController controller = loader.getController();
      controller.init(context, repository, password, initialTag);
      return controller;
    } catch (IOException e) {
      throw new BitferryError("Snapshot tag dialog loading failure", e);
    }
  }
}
