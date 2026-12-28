package org.bitferry.gui;

import javafx.application.*;
import javafx.beans.*;
import javafx.scene.*;
import javafx.stage.*;

import java.lang.System.Logger.*;
import java.util.*;
import java.util.prefs.*;

/// The persisted window status: the placement, the size, the maximized flag plus
/// the log split divider position and the backend verbosity switch. Backed by the
/// platform per-user preferences store; the missing or out-of-range entries fall
/// back to the defaults.
///
/// <p>The persisted geometry is the <em>normal</em> (restored) window bounds, not
/// the transient expanded ones: the [attach] tracker keeps recording the bounds
/// while the window is not maximized, so the capture stores the pre-maximize
/// geometry along with the maximized flag — unmaximizing on the next launch lands
/// back on the proper normal size instead of a screen-sized window. The restored
/// placement is validated against the currently available screens: the geometry
/// saved for a since-detached monitor falls back to the platform default
/// placement.
final class WindowSettings {

  private static final double DEFAULT_WIDTH = 1080;
  private static final double DEFAULT_HEIGHT = 720;
  private static final double DEFAULT_DIVIDER = 0.62;

  // The minimal sensible window size; the persisted entries below it are treated
  // as corrupt and clamped
  private static final double MIN_WIDTH = 320;
  private static final double MIN_HEIGHT = 240;

  private static final System.Logger LOG = System.getLogger(WindowSettings.class.getName());

  private final Preferences prefs = Preferences.userNodeForPackage(WindowSettings.class);

  // The normal (non-maximized) bounds; the placement is NaN when never persisted:
  // the platform default placement applies
  private double x = Double.NaN;
  private double y = Double.NaN;
  private double width = DEFAULT_WIDTH;
  private double height = DEFAULT_HEIGHT;
  private boolean maximized;
  private double divider = DEFAULT_DIVIDER;
  private boolean verbose;
  private boolean simulate;
  private boolean showStale;
  private String volumesSort = "";
  private String tasksSort = "";
  private String theme = Themes.DEFAULT_ID;

  /// Read the persisted state (the missing entries fall back to the defaults).
  static WindowSettings load() {
    WindowSettings settings = new WindowSettings();
    Preferences prefs = settings.prefs;
    settings.x = prefs.getDouble("x", Double.NaN);
    settings.y = prefs.getDouble("y", Double.NaN);
    settings.width = prefs.getDouble("width", DEFAULT_WIDTH);
    settings.height = prefs.getDouble("height", DEFAULT_HEIGHT);
    settings.maximized = prefs.getBoolean("maximized", false);
    settings.divider = clamp(prefs.getDouble("divider", DEFAULT_DIVIDER), 0.1, 0.9);
    settings.verbose = prefs.getBoolean("verbose", false);
    settings.simulate = prefs.getBoolean("simulate", false);
    settings.showStale = prefs.getBoolean("showStale", false);
    settings.volumesSort = prefs.get("volumesSort", "");
    settings.tasksSort = prefs.get("tasksSort", "");
    settings.theme = Themes.normalizeId(prefs.get("theme", Themes.DEFAULT_ID));
    return settings;
  }

  /// Apply the persisted state to the stage: the normal bounds always; the
  /// placement only when it lands on the currently available screens. Call before
  /// the stage shows (the maximized flag overrides the size upon the restore).
  void apply(Stage stage) {
    width = Math.max(MIN_WIDTH, width);
    height = Math.max(MIN_HEIGHT, height);
    double restoredX = x;
    double restoredY = y;
    double restoredWidth = width;
    double restoredHeight = height;
    // The placement must keep the draggable title-bar strip on a real screen: the
    // union-bounds 1-px-overlap test accepted windows whose only visible pixel sat
    // in a dead zone between the screens (the bottom-right corner on a phantom edge)
    // WINDOWS: verify on multi-monitor + DPI-scaled screens there (the strip check
    // must reject the dead-zone placements without rejecting the valid ones)
    boolean restorePlacement = !Double.isNaN(x) && !Double.isNaN(y)
      && Double.isFinite(x) && Double.isFinite(y)
      && !Screen.getScreensForRectangle(x, y, width, Math.min(height, 60)).isEmpty();
    boolean deferMaximize = maximized && System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
    if (restorePlacement) {
      stage.setX(x);
      stage.setY(y);
    }
    stage.setWidth(width);
    stage.setHeight(height);
    if (!deferMaximize) {
      stage.setMaximized(maximized);
    }
    // macOS may replace the pre-show bounds while creating the native window.
    // Reassert the requested normal bounds once, without affecting later hide/show cycles.
    // On Linux (GTK/XWayland), setting maximized before the window has mapped and settled
    // its frame extents causes unmaximizing to leave a titlebar-height black strip at the
    // top and clip the bottom; defer maximizing until after the first pulse once mapped.
    javafx.event.EventHandler<WindowEvent> restore = new javafx.event.EventHandler<>() {
      @Override
      public void handle(WindowEvent event) {
        stage.removeEventHandler(WindowEvent.WINDOW_SHOWN, this);
        if (deferMaximize) {
          deferMaximizeOnLinux(stage);
          return;
        }
        if (stage.isMaximized() || stage.isFullScreen()) return;
        if (restorePlacement) {
          stage.setX(restoredX);
          stage.setY(restoredY);
        }
        stage.setWidth(restoredWidth);
        stage.setHeight(restoredHeight);
      }
    };
    stage.addEventHandler(WindowEvent.WINDOW_SHOWN, restore);
  }

  // Wait for GTK/WM to map the normal window and settle its frame extents (scene Y > 0)
  // before maximizing, with a short fallback for decorationless/tiling WMs.
  private static void deferMaximizeOnLinux(Stage stage) {
    Scene scene = stage.getScene();
    Runnable maximize = () -> {
      if (stage.isShowing() && !stage.isMaximized()) {
        Platform.runLater(() -> {
          if (stage.isShowing()) stage.setMaximized(true);
        });
      }
    };
    if (scene == null || scene.getY() > 0) {
      maximize.run();
      return;
    }
    javafx.animation.PauseTransition fallback = new javafx.animation.PauseTransition(javafx.util.Duration.millis(100));
    javafx.beans.value.ChangeListener<Number> listener = new javafx.beans.value.ChangeListener<>() {
      @Override
      public void changed(javafx.beans.value.ObservableValue<? extends Number> obs, Number was, Number now) {
        if (now.doubleValue() > 0) {
          scene.yProperty().removeListener(this);
          fallback.stop();
          maximize.run();
        }
      }
    };
    scene.yProperty().addListener(listener);
    fallback.setOnFinished(e -> {
      scene.yProperty().removeListener(listener);
      maximize.run();
    });
    fallback.play();
  }

  /// Track the normal bounds of the stage: the geometry is recorded continuously
  /// while the window is not maximized/fullscreen, so the later capture persists
  /// the pre-maximize geometry regardless of the state the window exits in. Call
  /// once after [apply] (before the show) so the applied size seeds the tracker.
  void attach(Stage stage) {
    InvalidationListener tracker = observable -> track(stage);
    stage.xProperty().addListener(tracker);
    stage.yProperty().addListener(tracker);
    stage.widthProperty().addListener(tracker);
    stage.heightProperty().addListener(tracker);
    // The restored geometry settles asynchronously on some platforms (the X11
    // window managers deliver the configure events late): re-track on the next
    // pulse instead of trusting the in-flight bounds
    stage.maximizedProperty().addListener((observable, was, now) -> {
      if (!now) Platform.runLater(() -> track(stage));
    });
    stage.fullScreenProperty().addListener((observable, was, now) -> {
      if (!now) Platform.runLater(() -> track(stage));
    });
    track(stage);
  }

  // Snapshot the stage geometry into the normal bounds; skipped in the maximized /
  // fullscreen state (the expanded bounds are transient) and when not yet measurable
  private void track(Stage stage) {
    if (stage.isMaximized() || stage.isFullScreen()) return;
    double atX = stage.getX();
    double atY = stage.getY();
    double atWidth = stage.getWidth();
    double atHeight = stage.getHeight();
    if (Double.isNaN(atX) || Double.isNaN(atY) || atWidth <= 0 || atHeight <= 0) return;
    x = atX;
    y = atY;
    width = Math.max(MIN_WIDTH, atWidth);
    height = Math.max(MIN_HEIGHT, atHeight);
  }

  /// Capture the live state and persist it (call upon the window hiding, while the
  /// platform still reports the geometry). The maximized flag travels from the
  /// stage; the geometry comes from the normal bounds tracker. The divider position
  /// (the log pane share), the verbosity switch, the simulation mode, and stale
  /// task visibility travel from the caller.
  void capture(Stage stage, double divider, boolean verbose, boolean simulate, boolean showStale) {
    track(stage);
    maximized = stage.isMaximized();
    this.divider = clamp(divider, 0.1, 0.9);
    this.verbose = verbose;
    this.simulate = simulate;
    this.showStale = showStale;
    save();
  }

  void capture(Stage stage, double divider, boolean verbose, boolean simulate) {
    capture(stage, divider, verbose, simulate, false);
  }

  void capture(Stage stage, double divider, boolean verbose) {
    capture(stage, divider, verbose, false);
  }

  double divider() {
    return divider;
  }

  boolean verbose() {
    return verbose;
  }

  void setVerbose(boolean verbose) {
    this.verbose = verbose;
    save();
  }

  boolean simulate() {
    return simulate;
  }

  void setSimulate(boolean simulate) {
    this.simulate = simulate;
    save();
  }

  boolean showStale() {
    return showStale;
  }

  void setShowStale(boolean showStale) {
    this.showStale = showStale;
    save();
  }

  String theme() {
    return theme;
  }

  void theme(String theme) {
    this.theme = Themes.normalizeId(theme);
    save();
  }

  /// Restore any persisted sort order for `table` under `key` (`"volumesSort"` or
  /// `"tasksSort"`) and persist subsequent column-header clicks immediately.
  void bindSortOrder(javafx.scene.control.TableView<?> table, String key) {
    if (table == null || key == null) return;
    String saved = "volumesSort".equals(key) ? volumesSort : "tasksSort".equals(key) ? tasksSort : "";
    boolean[] restoring = {true};
    try {
      applySortOrder(table, saved);
    } finally {
      restoring[0] = false;
    }
    Runnable persist = () -> {
      if (restoring[0]) return;
      String encoded = encodeSortOrder(table);
      if ("volumesSort".equals(key)) volumesSort = encoded;
      else if ("tasksSort".equals(key)) tasksSort = encoded;
      save();
    };
    table.getSortOrder().addListener((javafx.collections.ListChangeListener<javafx.scene.control.TableColumn<?, ?>>) c -> persist.run());
    for (javafx.scene.control.TableColumn<?, ?> col : table.getColumns()) {
      col.sortTypeProperty().addListener((obs, was, now) -> persist.run());
    }
  }

  private static String encodeSortOrder(javafx.scene.control.TableView<?> table) {
    List<String> parts = new ArrayList<>();
    for (javafx.scene.control.TableColumn<?, ?> col : table.getSortOrder()) {
      if (col.getId() != null && !col.getId().isEmpty() && col.getSortType() != null) {
        parts.add(col.getId() + ":" + col.getSortType().name());
      }
    }
    return String.join(",", parts);
  }

  private static <S> void applySortOrder(javafx.scene.control.TableView<S> table, String encoded) {
    if (encoded == null || encoded.isBlank()) return;
    List<javafx.scene.control.TableColumn<S, ?>> order = new ArrayList<>();
    for (String entry : encoded.split(",")) {
      String[] pair = entry.trim().split(":", 2);
      if (pair.length != 2) continue;
      for (javafx.scene.control.TableColumn<S, ?> col : table.getColumns()) {
        if (pair[0].equals(col.getId())) {
          try {
            col.setSortType(javafx.scene.control.TableColumn.SortType.valueOf(pair[1]));
            order.add(col);
          } catch (IllegalArgumentException ignored) {}
          break;
        }
      }
    }
    if (!order.isEmpty()) {
      table.getSortOrder().setAll(order);
    }
  }

  // Write the state into the preferences store; the storage failures are swallowed
  // (the missing persistence degrades to the defaults, never to a startup failure)
  private void save() {
    prefs.putDouble("x", x);
    prefs.putDouble("y", y);
    prefs.putDouble("width", width);
    prefs.putDouble("height", height);
    prefs.putBoolean("maximized", maximized);
    prefs.putDouble("divider", divider);
    prefs.putBoolean("verbose", verbose);
    prefs.putBoolean("simulate", simulate);
    prefs.putBoolean("showStale", showStale);
    prefs.put("volumesSort", volumesSort);
    prefs.put("tasksSort", tasksSort);
    prefs.put("theme", theme);
    try {
      prefs.flush();
    } catch (BackingStoreException e) {
      LOG.log(Level.WARNING, () -> "The window status persistence failed: " + e);
    }
  }

  private static double clamp(double value, double min, double max) {
    if (!Double.isFinite(value)) return min;
    return Math.max(min, Math.min(max, value));
  }
}
