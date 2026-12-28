package org.bitferry.gui;

import org.bitferry.*;
import javafx.animation.*;
import javafx.application.*;
import javafx.fxml.*;
import javafx.scene.*;
import javafx.stage.*;
import javafx.util.*;

import java.io.*;
import java.util.*;
import java.util.logging.*;
import javafx.scene.control.Alert;
import org.bitferry.endpoint.EndpointChain;

/// JavaFX frontend entry point.
///
/// <p>The main window layout travels through the FXML resources; the controllers
/// carry the behavior. {@code --train} shows the window and exits on the first
/// frame pulse — the mode the build uses to record the AOT cache.
public final class Main extends Application {

  private static final Logger log = Logger.getLogger(Main.class.getName());
  private static volatile SingleInstance activeInstance;
  private AppContext context;

  // The platform exit request behind {@link #exit()}; the seam of the exit tests (the real
  // call would shut the toolkit of the shared test JVM down)
  static Runnable platformExit = Platform::exit;

  /// The exit route of every programmatic shutdown (the Exit action, the Ctrl+Q key, the
  /// wind-down after a confirmed exit, the train mode).
  ///
  /// <p>{@link Platform#exit()} alone is unsafe on JavaFX 27/GTK while a popup is showing
  /// (a tooltip under the resting mouse, an open menu): the toolkit then tears the windows
  /// down by itself and in a broken order - the main window's view closes first, the popup
  /// then fails hiding on it ("The view has already been closed"), and the sweep that
  /// follows operates on the popup's freed native window (a SIGSEGV in glass's
  /// destroy_and_delete_ctx with a tooltip). Hiding the windows the regular way first
  /// leaves the teardown nothing to do.
  static void exit() {
    try {
      // A copy: hiding a window also hides its popups, which leaves the list mid-way
      for (Window window : List.copyOf(Window.getWindows())) window.hide();
    } finally {
      platformExit.run();
    }
  }

  @Override
  public void start(Stage stage) throws Exception {
    boolean train = getParameters().getRaw().contains("--train");
    log.info(() -> "Starting bitferry-gui " + Bitferry.VERSION + " (train mode: " + train + ")");

    context = new AppContext();
    WindowSettings settings = WindowSettings.load();
    Themes.apply(settings.theme());
    FXMLLoader loader = new FXMLLoader(Main.class.getResource("main.fxml"));
    Parent root = loader.load();
    MainController controller = loader.getController();
    // The host services drive the info line's home-site link (the system browser)
    controller.init(context, settings, getHostServices());

    Scene scene = new Scene(root);
    Themes.attachStylesheet(scene);
    stage.setScene(scene);
    stage.setTitle("Bitferry " + Bitferry.VERSION);
    Icons.applyAppIcon(stage);
    settings.apply(stage);
    // The normal bounds tracking seeds from the applied size and keeps the
    // pre-maximize geometry current for the capture upon hiding
    settings.attach(stage);
    // The dialogs and alerts parent to the main window (set before the first use)
    context.ownerWindow = stage;
    stage.show();

    SingleInstance instance = activeInstance;
    if (instance != null) {
      instance.onActivate(() -> Platform.runLater(() -> bringToFront(stage)));
    }

    // The window status (the placement, the size, the maximized flag, the log split
    // position, the verbosity, the simulation mode) travels back into the preferences store upon hiding
    // (both the Exit action and the window manager close go through the same hook)
    if (!train) {
      stage.setOnHiding(event ->
        settings.capture(stage, controller.dividerPosition(), controller.verboseSelected(), controller.simulateSelected(), controller.showStaleSelected()));
    }

    // The window manager close shares the Exit action's busy guard: while a run is
    // in progress the close request is consumed (the exit is confirmed there and
    // performed once the run winds down - the unguarded exit would orphan the
    // running backend child)
    stage.setOnCloseRequest(controller::handleCloseRequest);

    // The initial manager restoration travels through the operations thread;
    // the panes fill in upon the model change notification
    context.reload();
    if (!train) context.startMediaWatcher();

    if (train) {
      // Warm up the dialog forms so the AOT cache covers the dialog controllers and FXML resources
      try {
        TaskFormController.load(context, null);
        TaskWizardController wizard = TaskWizardController.load(context, new LogController());
        wizard.close();
        EncryptionDialogController.load(false, true, EncryptionSettings.NONE);
        ItemListController.load(List.of(), Map.of());
        for (Themes.Preset preset : Themes.Preset.values()) Themes.apply(preset);
        Themes.apply(settings.theme());
        VolumePickerController.load(List.of());
        ChainPickerController.load(List.of(), EndpointChain.Side.SOURCE);
        ServiceDialogController.load(ServiceSettings.DEFAULTS);
        FXMLLoader.load(Main.class.getResource("snapshot_tag.fxml"));
        MessageDialog.create(Alert.AlertType.INFORMATION, "Bitferry").paragraph("Ready").build();
      } catch (Throwable t) {
        log.log(Level.WARNING, "Dialog forms training warmup failure", t);
      }
      // Exit after the first frame pulse: enough to exercise the toolkit startup
      // the AOT cache covers.
      PauseTransition pulse = new PauseTransition(Duration.millis(200));
      pulse.setOnFinished(event -> {
        log.info("Train frame shown, exiting");
        exit();
      });
      pulse.play();
    }
    log.info("UI ready");
  }

  @Override
  public void stop() {
    closeActiveInstance();
    if (context != null) context.close();
  }

  /// Bring the primary window back into focus when a secondary launch activates it.
  static void bringToFront(Stage stage) {
    if (stage == null) return;
    if (stage.isIconified()) stage.setIconified(false);
    if (!stage.isShowing()) stage.show();
    stage.toFront();
    stage.requestFocus();
  }

  private static void closeActiveInstance() {
    SingleInstance instance = activeInstance;
    activeInstance = null;
    if (instance != null) instance.close();
  }

  public static void main(String[] args) {
    // The compact single-line console logging in place of the verbose JUL blocks
    ConsoleLog.compact();
    // The GUI must not die on an uncaught background exception: surface it in the log
    Thread.setDefaultUncaughtExceptionHandler((thread, throwable) ->
      log.log(Level.SEVERE, "uncaught exception on " + thread.getName(), throwable));

    boolean train = Arrays.asList(args).contains("--train");
    if (!train) {
      try {
        SingleInstance instance = SingleInstance.acquire();
        if (instance == null) {
          log.info("Another bitferry-gui instance is already running; activating it and exiting");
          return;
        }
        activeInstance = instance;
      } catch (IOException e) {
        log.log(Level.WARNING, "Single-instance guard unavailable; continuing anyway", e);
      }
    }

    try {
      launch(args);
    } finally {
      closeActiveInstance();
    }
  }
}
