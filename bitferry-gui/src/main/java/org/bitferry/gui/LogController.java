package org.bitferry.gui;

import javafx.application.Platform;
import javafx.beans.value.*;
import javafx.collections.*;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.input.*;
import javafx.scene.text.*;

import java.time.*;
import java.time.format.*;
import java.util.*;
import java.util.function.Consumer;

/// The tabbed log window controller: the general application log tab (defined by
/// the FXML resource) plus the per-run tabs appended dynamically by the processing
/// runner.
///
/// <p>Each tab renders its lines inside a virtualized {@link ListView} so large
/// logs stay fast to scroll and light on memory (only visible rows create
/// {@link TextFlow}/{@link Text} nodes). Output lines are buffered per tab and
/// flushed on the application thread in budgeted batches; the oldest lines are
/// dropped once a tab exceeds {@link #LINE_CAP}.
public final class LogController {

  /// The per-tab line buffer cap; the overflow drops the oldest lines. The cap
  /// applies at the append time (the pending buffer) and at the display time
  /// (the list items), so flood output never accumulates beyond it.
  private static final int LINE_CAP = 5000;

  /// The per-flush line budget: a flush processes at most this many buffered lines
  /// per application-thread pulse and reschedules itself for the remainder. The
  /// budget keeps the pulses short so the input, layout and rendering events
  /// interleave with the log drain.
  private static final int FLUSH_BUDGET = 500;

  /// The run-tab retention cap: the oldest run tabs beyond this count are evicted
  /// upon the fresh attachments, keeping the long-lived sessions bounded. The
  /// general tab is never evicted (and never counted).
  private static final int MAX_RUN_TABS = 12;

  /// Virtualized log row cell rendering a single ANSI-formatted line in a reusable TextFlow.
  private static final class LogCell extends ListCell<String> {
    private final TextFlow flow = new TextFlow();

    LogCell(ListView<String> list) {
      setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
      setFocusTraversable(false);
      setMinHeight(0);
      setPrefHeight(USE_COMPUTED_SIZE);
      flow.maxWidthProperty().bind(list.widthProperty().subtract(28));
      flow.prefWidthProperty().bind(list.widthProperty().subtract(28));
    }

    @Override
    protected void updateItem(String item, boolean empty) {
      super.updateItem(item, empty);
      if (empty || item == null) {
        flow.getChildren().clear();
        setGraphic(null);
        return;
      }
      flow.getChildren().setAll(AnsiParser.parseLine(item, Themes.isDark(), false));
      setGraphic(flow);
    }
  }

  /// A single log stream: the buffered lines plus the tab they belong to.
  private static final class Stream {
    /// The normalized scroll position tolerance for the tail test: the vertical scrollbar
    /// ranges in [0.0, max], with max resting at the tail.
    private static final double TAIL_TOLERANCE = 0.02;

    private final TabPane tabs;
    /// The deferred-attachment title: the scene-graph objects (the list view, the tab)
    /// are constructed on the application thread, never on the emitting one.
    private final String title;

    // FX-thread confined; null until attached (the per-run streams) when the
    // deferred-attachment constructor was used
    private Tab tab;
    private ListView<String> list;
    private ScrollBar vbar;
    private final ObservableList<String> items = FXCollections.observableArrayList();

    private final List<String> buffer = new ArrayList<>();
    private boolean flushPending;
    private boolean tailScrollPending;
    private boolean disposed;

    /// The tail-tracking switch: on while the view rests at the tail (the default),
    /// off while the user is reading the history mid-run.
    private boolean follow = true;

    /// Guard against the stream's own programmatic scrolls tripping the tail-tracking listener.
    private int updating;

    // The FXML-backed general stream: the tab and the list view already exist
    private Stream(TabPane tabs, Tab tab, ListView<String> list) {
      this.tabs = tabs;
      this.title = null;
      this.tab = tab;
      this.list = list;
      initView(list);
    }

    // The per-run stream: the scene-graph objects are created upon the attachment
    // on the application thread (the tab appears through the scheduled attach or
    // the first flush, whichever lands first)
    private Stream(TabPane tabs, String title) {
      this.tabs = tabs;
      this.title = title;
    }

    /// Construct the scene-graph objects and present the tab; application thread only.
    private void attach() {
      if (list != null || disposed) return;
      ListView<String> createdList = new ListView<>();
      createdList.getStyleClass().add("log-list");

      initView(createdList);

      this.list = createdList;
      this.tab = new Tab(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + " — " + title, createdList);
      this.tab.getProperties().put(Stream.class, this);
      this.tab.setOnClosed(e -> dispose());
      tabs.getTabs().add(this.tab);
      evictOldestRunTabs();
      tabs.getSelectionModel().select(this.tab);
    }

    private void dispose() {
      synchronized (this) {
        disposed = true;
        buffer.clear();
      }
      items.clear();
      if (list != null) {
        list.setItems(FXCollections.emptyObservableList());
      }
      if (tab != null) {
        tab.getProperties().remove(Stream.class);
      }
      vbar = null;
      tab = null;
      list = null;
    }

    /// Drop the oldest run tabs beyond the retention cap (the just-attached tab is
    /// the newest and survives). The general tab rides `closable == false` in the
    /// FXML and is skipped by the eviction.
    private void evictOldestRunTabs() {
      var all = tabs.getTabs();
      while (all.size() > MAX_RUN_TABS + 1) {
        Tab oldest = all.stream().filter(Tab::isClosable).findFirst().orElse(null);
        if (oldest == null) return;
        disposeTab(oldest);
        all.remove(oldest);
      }
    }

    private static void disposeTab(Tab target) {
      if (target.getProperties().remove(Stream.class) instanceof Stream stream) {
        stream.dispose();
      } else if (target.getContent() instanceof ListView<?> lv) {
        lv.getItems().clear();
      }
    }

    private void initView(ListView<String> lv) {
      lv.setItems(items);
      lv.setFocusTraversable(true);
      lv.setCellFactory(LogCell::new);

      ContextMenu menu = new ContextMenu();
      MenuItem copyAll = new MenuItem("Copy All");
      copyAll.setOnAction(e -> copyAllToClipboard());
      MenuItem clear = new MenuItem("Clear");
      clear.setOnAction(e -> clear());
      MenuItem closeOthers = new MenuItem("Close Other Tabs");
      closeOthers.setOnAction(e -> {
        // The run tabs only: the general tab is non-closable and stays
        List<Tab> toRemove = tabs.getTabs().stream()
          .filter(t -> t.isClosable() && t != tab)
          .toList();
        toRemove.forEach(Stream::disposeTab);
        tabs.getTabs().removeAll(toRemove);
      });
      menu.getItems().addAll(copyAll, clear, closeOthers);

      lv.setContextMenu(menu);
      lv.setOnMouseClicked(e -> lv.requestFocus());
      lv.setOnKeyPressed(e -> {
        if (new KeyCodeCombination(KeyCode.C, KeyCombination.SHORTCUT_DOWN).match(e)) {
          copyAllToClipboard();
          e.consume();
        }
      });

      lv.skinProperty().addListener((obs, oldSkin, newSkin) -> attachScrollBarListener());
      lv.layoutBoundsProperty().addListener((obs, oldBounds, newBounds) -> attachScrollBarListener());
    }

    private void attachScrollBarListener() {
      if (vbar != null || list == null) return;
      if (list.lookup(".scroll-bar:vertical") instanceof ScrollBar bar) {
        vbar = bar;
        bar.valueProperty().addListener((obs, was, now) -> {
          if (updating == 0) {
            follow = atTail();
          }
        });
      }
    }

    private void copyAllToClipboard() {
      if (list == null) return;
      StringBuilder sb = new StringBuilder();
      for (String line : items) {
        sb.append(AnsiParser.stripAnsi(line)).append('\n');
      }
      ClipboardContent content = new ClipboardContent();
      content.putString(sb.toString());
      Clipboard.getSystemClipboard().setContent(content);
    }

    private void clear() {
      if (list == null) return;
      items.clear();
      follow = true;
    }

    // Append on the emitting thread; the flush marshals the buffer to the UI. The
    // pending buffer is capped right here: flood-shaped producers must not
    // accumulate an oversized batch (nor grow memory) ahead of draining.
    private synchronized void append(String line) {
      if (disposed) return;
      buffer.add(line);
      if (buffer.size() > LINE_CAP) {
        buffer.subList(0, buffer.size() - LINE_CAP).clear();
      }
      if (!flushPending) {
        flushPending = true;
        Platform.runLater(this::flush);
      }
    }

    // Flush the pending buffer into the virtualized list on the application thread in
    // budgeted batches (also caps the displayed lines).
    private void flush() {
      List<String> lines;
      boolean drained;
      synchronized (this) {
        if (disposed || buffer.isEmpty()) {
          flushPending = false;
          return;
        }
        int count = Math.min(buffer.size(), FLUSH_BUDGET);
        lines = new ArrayList<>(buffer.subList(0, count));
        buffer.subList(0, count).clear();
        if (buffer.isEmpty()) {
          flushPending = false;
          drained = true;
        } else {
          // The backlog remains: the re-scheduled run doubles as the continuation drain
          Platform.runLater(this::flush);
          drained = false;
        }
      }
      if (list == null) attach();
      if (list == null || lines.isEmpty()) return;

      updating++;
      try {
        items.addAll(lines);
        if (items.size() > LINE_CAP) {
          items.subList(0, items.size() - LINE_CAP).clear();
        }
        attachScrollBarListener();
        if (follow && !items.isEmpty()) {
          list.scrollTo(items.size() - 1);
        }
        // Coalesce deferred tail-pinning to once per pulse on drained batches so
        // VirtualFlow finishes laying out newly appended cells before final scroll.
        if (follow && drained && !tailScrollPending) {
          tailScrollPending = true;
          updating++;
          Platform.runLater(() -> {
            tailScrollPending = false;
            try {
              if (list != null && follow && !items.isEmpty()) {
                tabs.applyCss();
                tabs.layout();
                attachScrollBarListener();
                list.scrollTo(items.size() - 1);
                list.layout();
                if (vbar != null && vbar.isVisible()) {
                  vbar.setValue(vbar.getMax());
                }
              }
            } finally {
              updating--;
            }
          });
        }
      } finally {
        updating--;
      }
    }

    /// Whether the view rests at the tail of the list; a non-scrollable list
    /// counts as at the tail.
    private boolean atTail() {
      if (vbar == null || !vbar.isVisible()) return true;
      return vbar.getValue() >= vbar.getMax() - TAIL_TOLERANCE;
    }
  }

  @FXML
  private TabPane tabs;

  @FXML
  private Tab generalTab;

  @FXML
  private ListView<String> generalList;

  private Stream general;
  private final ChangeListener<Boolean> themeListener = (obs, wasDark, isDark) -> recolorAll(isDark);

  public LogController() {}

  // The general stream binding happens after the FXML member injection
  @FXML
  private void initialize() {
    general = new Stream(tabs, generalTab, generalList);
    Themes.darkModeProperty().addListener(new WeakChangeListener<>(themeListener));
  }

  private void recolorAll(boolean dark) {
    if (tabs == null) return;
    for (Tab tab : tabs.getTabs()) {
      if (tab.getContent() instanceof ListView<?> lv) {
        lv.refresh();
      }
    }
  }

  /// Append a message to the general application log tab (thread-safe).
  public void log(String message) {
    if (general != null) {
      general.append("\u001B[90m[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "]\u001B[0m " + message);
    }
  }

  /// Open a new run tab returning the per-line sink (thread-safe).
  public Consumer<String> openRun(String title) {
    if (tabs == null) return s -> {};
    Stream stream = new Stream(tabs, title);
    Platform.runLater(stream::attach);
    return stream::append;
  }

  /// The root pane (used by the main controller to set the layout growth).
  public TabPane root() {
    return tabs;
  }
}
