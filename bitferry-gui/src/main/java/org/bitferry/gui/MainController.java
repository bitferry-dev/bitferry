package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.task.Task;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.input.*;
import javafx.scene.layout.BorderPane;
import javafx.stage.WindowEvent;

import java.util.List;

/// The main window controller: the global toolbar actions, the status bar with the
/// run progress and the coordination of the embedded volumes/tasks/log controllers.
public final class MainController {

  private static final KeyCombination KEY_EXECUTE_ALL_F = new KeyCodeCombination(KeyCode.F9);
  private static final KeyCombination KEY_EXECUTE_ALL_ENTER =
    new KeyCodeCombination(KeyCode.ENTER, KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN);
  private static final KeyCombination KEY_ABORT_F = new KeyCodeCombination(KeyCode.F9, KeyCombination.SHIFT_DOWN);
  private static final KeyCombination KEY_ABORT_ESC =
    new KeyCodeCombination(KeyCode.ESCAPE, KeyCombination.SHORTCUT_DOWN);
  private static final KeyCombination KEY_RELOAD_F = new KeyCodeCombination(KeyCode.F5);
  private static final KeyCombination KEY_RELOAD_R = new KeyCodeCombination(KeyCode.R, KeyCombination.SHORTCUT_DOWN);
  private static final KeyCombination KEY_EXIT = new KeyCodeCombination(KeyCode.Q, KeyCombination.SHORTCUT_DOWN);
  private static final KeyCombination KEY_TAB_TASKS = new KeyCodeCombination(KeyCode.T, KeyCombination.SHORTCUT_DOWN);
  private static final KeyCombination KEY_TAB_VOLUMES = new KeyCodeCombination(KeyCode.V, KeyCombination.SHORTCUT_DOWN);
  private static final KeyCombination KEY_VERBOSE =
    new KeyCodeCombination(KeyCode.V, KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN);
  private static final KeyCombination KEY_SIMULATE =
    new KeyCodeCombination(KeyCode.S, KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN);

  @FXML
  private BorderPane root;

  @FXML
  private Button executeAll;

  @FXML
  private Button abort;

  @FXML
  private Button reload;

  @FXML
  private MenuButton moreMenu;

  @FXML
  private MenuItem searchRootsItem;

  @FXML
  private Menu themeMenu;

  /// The info line: the product identity and the project home site link.
  @FXML
  private Label infoLabel;

  @FXML
  private Hyperlink homeSite;

  /// The host services opening the home site in the system browser (injected by
  /// the Application; null in the headless tests - the click degrades to the log).
  private javafx.application.HostServices hostServices;

  @FXML
  private CheckBox verbose;

  @FXML
  private CheckBox simulate;

  @FXML
  private CheckBox showStale;

  @FXML
  private Button exit;

  @FXML
  private SplitPane split;

  @FXML
  private TabPane contentTabs;

  @FXML
  private ProgressBar progress;

  @FXML
  private Label status;

  // The included pane controllers (injected by the fx:include fx:id naming convention)
  @FXML
  private VolumesController volumesPaneController;

  @FXML
  private TasksController tasksPaneController;

  @FXML
  private LogController logPaneController;

  private AppContext context;
  private WindowSettings settings;
  private Runner runner;

  public MainController() {}

  @FXML
  private void initialize() {
    Icons.equip(executeAll, Icons.Symbol.PLAY);
    Icons.equip(abort, Icons.Symbol.STOP);
    Icons.equip(reload, Icons.Symbol.REFRESH);
    Icons.equip(exit, Icons.Symbol.EXIT);
    // The info line carries the build version and the user-facing project page
    infoLabel.setText("bitferry " + Bitferry.VERSION);
    homeSite.setText(Bitferry.PROJECT_HOME);
    populateThemeMenu(Themes.currentPreset());

    root.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
      if (KEY_EXECUTE_ALL_F.match(event) || KEY_EXECUTE_ALL_ENTER.match(event)) {
        event.consume();
        onExecuteAll();
      } else if (KEY_ABORT_F.match(event) || KEY_ABORT_ESC.match(event)) {
        event.consume();
        if (!abort.isDisable()) onAbort();
      } else if (KEY_RELOAD_F.match(event) || KEY_RELOAD_R.match(event)) {
        event.consume();
        onReload();
      } else if (KEY_EXIT.match(event)) {
        event.consume();
        onExit();
      } else if (KEY_TAB_TASKS.match(event)) {
        event.consume();
        selectTab("Tasks", tasksPaneController::focusTable);
      } else if (KEY_TAB_VOLUMES.match(event)) {
        event.consume();
        selectTab("Volumes", volumesPaneController::focusTable);
      } else if (KEY_VERBOSE.match(event)) {
        event.consume();
        verbose.setSelected(!verbose.isSelected());
        onVerbose();
      } else if (KEY_SIMULATE.match(event)) {
        event.consume();
        if (!simulate.isDisable()) {
          simulate.setSelected(!simulate.isSelected());
          onSimulate();
        }
      }
    });
  }

  private void selectTab(String title, Runnable focusAction) {
    contentTabs.getTabs().stream()
      .filter(tab -> title.equals(tab.getText()))
      .findFirst()
      .ifPresent(tab -> contentTabs.getSelectionModel().select(tab));
    focusAction.run();
  }

  /// Inject the shared context once the whole window is loaded (called by the
  /// Application before the window shows). The persisted window status applies
  /// its share (the log split position and the verbosity switch).
  public void init(AppContext context, WindowSettings settings) {
    // The headless/test entry: no browser opening capability
    init(context, settings, null);
  }

  public void init(AppContext context, WindowSettings settings, javafx.application.HostServices hostServices) {
    this.hostServices = hostServices;
    this.context = context;
    this.settings = settings;
    this.runner = new Runner(context, logPaneController);
    populateThemeMenu(settings != null ? Themes.Preset.fromId(settings.theme()) : Themes.currentPreset());
    context.logger = logPaneController::log;
    // The media watcher defers the re-probe while the runner carries the run
    context.busy = runner::isBusy;
    volumesPaneController.init(context, logPaneController, settings);
    tasksPaneController.init(context, logPaneController, this::startRun, settings);
    context.onModelChanged(() -> Platform.runLater(this::refreshPanes));
    // The headless runs pass no settings: the defaults apply then
    if (settings != null) {
      split.setDividerPositions(settings.divider());
      verbose.setSelected(settings.verbose());
      context.verbose(settings.verbose());
      simulate.setSelected(settings.simulate());
      context.simulate(settings.simulate());
      showStale.setSelected(settings.showStale());
      context.showStale(settings.showStale());
      // The persisted simulation mode applies to the whole session: surface it right
      // upon the launch - the silently restored dry-run would mask the task creations
      // (nothing written, no backend initialization) as the plain ones
      if (settings.simulate()) {
        logPaneController.log("Simulation mode: enabled; restored from the previous session");
      }
    }
    // The tasks pane is the working surface: open on it rather than the volumes tab
    contentTabs.getTabs().stream()
      .filter(tab -> "Tasks".equals(tab.getText()))
      .findFirst()
      .ifPresent(tab -> contentTabs.getSelectionModel().select(tab));
    // The Execute All carries the default button role: park the focus on it so the
    // immediate execution goes through the Enter/Space keystroke right upon the launch
    Platform.runLater(() -> executeAll.requestFocus());
  }

  /// The log pane share of the content split (for the status capture upon hiding).
  public double dividerPosition() {
    double[] positions = split.getDividerPositions();
    return positions.length > 0 ? positions[0] : 0.62;
  }

  /// The verbosity switch state (for the status capture upon hiding).
  public boolean verboseSelected() {
    return verbose.isSelected();
  }

  /// The simulation mode switch state (for the status capture upon hiding).
  public boolean simulateSelected() {
    return simulate.isSelected();
  }

  /// The show stale tasks switch state (for the status capture upon hiding).
  public boolean showStaleSelected() {
    return showStale.isSelected();
  }

  @FXML
  private void onExecuteAll() {
    startRun(List.of(), false);
  }

  @FXML
  private void onAbort() {
    runner.abort();
  }

  @FXML
  private void onVerbose() {
    context.verbose(verbose.isSelected());
    if (settings != null) settings.setVerbose(verbose.isSelected());
    logPaneController.log("Backend verbosity: " + (verbose.isSelected() ? "verbose" : "normal"));
  }

  @FXML
  private void onSimulate() {
    boolean enabled = simulate.isSelected();
    context.simulate(enabled);
    if (settings != null) settings.setSimulate(enabled);
    logPaneController.log("Simulation mode: " + (enabled ? "enabled" : "disabled"));
    if (!enabled && context.manager().tasks().values().stream().anyMatch(Task::isSimulatedPending)) {
      logPaneController.log("Reloading volumes to discard pending simulated task state");
      context.reload();
    }
  }

  @FXML
  private void onShowStale() {
    context.showStale(showStale.isSelected());
    if (settings != null) settings.setShowStale(showStale.isSelected());
    logPaneController.log("Stale tasks: " + (showStale.isSelected() ? "shown" : "hidden"));
    tasksPaneController.refresh(context.manager());
  }

  @FXML
  private void onExit() {
    exitRequest();
  }

  /// The window-manager close handler (wired from the Application): while a run is
  /// in progress the close request is consumed - the exit is confirmed there and
  /// performed programmatically once the run winds down.
  void handleCloseRequest(WindowEvent event) {
    if (runner.isBusy()) {
      event.consume();
      confirmExit();
    }
  }

  // The Exit action and the window-manager close share the busy guard: while a run
  // is in progress the exit is confirmed, the run aborted, and the exit waits for
  // the wind-down (the backend termination and the post-run commit) before leaving
  // - exiting unguarded would orphan the running backend child (the daemon run
  // threads die with the JVM while the OS process survives)
  private void exitRequest() {
    if (!runner.isBusy()) {
      Main.exit();
      return;
    }
    confirmExit();
  }

  private void confirmExit() {
    // WINDOWS: this flow was exercised on Linux only - smoke it there (the title-bar
    // close and the Exit button mid-run under the jpackage launcher), including the
    // bounded wait teardown and the BackendProcesses reaper behavior (see its note)
    Alert alert = new Alert(Alert.AlertType.CONFIRMATION, "A run is in progress. Abort the run and exit?", ButtonType.OK, ButtonType.CANCEL);
    alert.setTitle("Confirm exit");
    alert.setHeaderText("Run in progress");
    // The abort is the destructive answer: the confirmation rides the prompter seam
    // and Enter/Escape land on keeping the run
    javafx.scene.control.Button abortAndExit = (javafx.scene.control.Button) alert.getDialogPane().lookupButton(ButtonType.OK);
    abortAndExit.setText("Abort and exit");
    abortAndExit.setDefaultButton(false);
    ((javafx.scene.control.Button) alert.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
    if (context.ownerWindow != null) alert.initOwner(context.ownerWindow);
    Dialogs.centerOnScreen(alert, context.ownerWindow);
    Dialogs.dialogPrompter.apply(alert).filter(ButtonType.OK::equals).ifPresent(x -> {
      runner.abort();
      // The exit waits for the run wind-down so the post-run bookkeeping commit
      // lands before the JVM leaves; the bounded wait caps a wedged run (the
      // BackendProcesses shutdown hook still reaps the children at the exit)
      Thread waiter = new Thread(() -> {
        long deadline = System.currentTimeMillis() + 60_000;
        while (runner.isBusy() && System.currentTimeMillis() < deadline) {
          try {
            Thread.sleep(200);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            break;
          }
        }
        Platform.runLater(Main::exit);
      }, "bitferry-exit-wait");
      waiter.setDaemon(true);
      waiter.start();
    });
  }

  @FXML
  private void onReload() {
    if (runner.isBusy()) {
      logPaneController.log("Reload rejected: a run is in progress");
      return;
    }
    logPaneController.log("Reloading the Bitferry volumes and tasks");
    context.reload();
  }

  @FXML
  private void onSearchRoots() {
    if (runner.isBusy()) {
      logPaneController.log("The volume search paths cannot be edited while a run is in progress");
      return;
    }
    Dialogs.manageSearchPaths(context, logPaneController);
  }

  /// Open the project home site in the system browser through the injected host
  /// services; without them (the headless runs) the link degrades to the log line.
  @FXML
  private void onHomeSite() {
    if (hostServices != null) {
      hostServices.showDocument(Bitferry.PROJECT_HOME);
    } else {
      logPaneController.log("Project home site: " + Bitferry.PROJECT_HOME);
    }
  }

  /// The run starter seam for the tasks panel: route into the runner choosing the
  /// execute or the service mode (the runner rejects while busy).
  private void startRun(List<String> tags, boolean serve) {
    if (runner.isBusy()) return;
    String verb = serve ? "service" : "run";
    if (serve) runner.submitServe(tags, buildRunListener(verb));
    else runner.submit(tags, buildRunListener(verb));
  }

  /// Rebuild both panes from the current manager snapshot (application thread).
  private void refreshPanes() {
    Manager manager = context.manager();
    volumesPaneController.refresh(manager);
    tasksPaneController.refresh(manager);
  }

  /// The run listener driving the status bar, the busy gating and the post-run refresh.
  private Runner.Listener buildRunListener(String verb) {
    boolean sim = context.simulate();
    String action = verb.equals("service") ? "service" : "execute";
    String baseDoing = (sim ? "simulating " : "") + (verb.equals("service") ? "servicing" : "executing");
    String doing = Character.toUpperCase(baseDoing.charAt(0)) + baseDoing.substring(1);
    // Whether the post-run bookkeeping commit failed (see commitFailed): the task
    // outcomes stand, but the final status must not read as a clean success then
    boolean[] unsaved = {false};
    return new Runner.Listener() {
      @Override
      public void runStarted(int total) {
        setActionsDisabled(true);
        status.setText(doing + " 0/" + total + "...");
        progress.setProgress(-1); // indeterminate until the first task completes
        progress.setVisible(true);
      }

      @Override
      public void taskStarted(int index, int total, String tag) {
        status.setText(doing + " task " + index + "/" + total + " (" + tag + ")...");
        progress.setProgress(-1);
      }

      @Override
      public void taskFinished(int index, int total, int ok, int partial, int failed) {
        progress.setProgress((double) index / total);
        status.setText(doing + " " + index + "/" + total + " — " + ok + " ok"
          + (partial > 0 ? ", " + partial + " with warnings" : "")
          + ", " + failed + " failed");
        refreshPanes();
      }

      @Override
      public void commitFailed(String message) {
        unsaved[0] = true;
        logPaneController.log(AnsiFormat.error("The results of the run could not be saved: " + message));
      }

      @Override
      public void runFinished(boolean outcome, int ok, int partial, int failed) {
        setActionsDisabled(false);
        int totalFinished = ok + partial + failed;
        progress.setProgress(totalFinished == 0 ? 0 : (double) (ok + partial) / totalFinished);
        String what = (sim ? "Simulated " : "") + (verb.equals("service") ? "service pass" : "run");
        String counts = ok + " ok" + (partial > 0 ? ", " + partial + " with warnings" : "") + ", " + failed + " failed";
        String statusText;
        if (outcome && totalFinished == 0) {
          statusText = "No intact tasks to " + action;
        } else if (outcome) {
          statusText = "All " + ok + (ok == 1 ? " task " : " tasks ") + (verb.equals("service") ? "serviced" : "executed") + (sim ? " (simulated)" : "") + " successfully";
        } else if (failed == 0 && partial > 0) {
          statusText = what + " finished with warnings: " + counts;
        } else {
          statusText = what + " finished: " + counts;
        }
        if (unsaved[0]) {
          statusText += " (the results could not be saved)";
        }
        status.setText(statusText);
        refreshPanes();
      }

      @Override
      public void runAborted(int ok, int partial, int failed) {
        setActionsDisabled(false);
        int totalFinished = ok + partial + failed;
        progress.setProgress(totalFinished == 0 ? 0 : (double) (ok + partial) / totalFinished);
        String statusText = (sim ? "Simulated run" : "Run") + " aborted — " + ok + " ok"
          + (partial > 0 ? ", " + partial + " with warnings" : "")
          + ", " + failed + " failed, the rest skipped";
        if (unsaved[0]) {
          statusText += " (the results could not be saved)";
        }
        status.setText(statusText);
        refreshPanes();
      }
    };
  }

  private void setActionsDisabled(boolean disabled) {
    executeAll.setDisable(disabled);
    reload.setDisable(disabled);
    if (moreMenu != null) moreMenu.setDisable(disabled);
    simulate.setDisable(disabled);
    // The abort is only meaningful while a run is in progress: the inverse gating
    abort.setDisable(!disabled);
    volumesPaneController.setActionsDisabled(disabled);
    tasksPaneController.setActionsDisabled(disabled);
  }

  private void populateThemeMenu(Themes.Preset active) {
    if (themeMenu == null) return;
    themeMenu.getItems().clear();
    ToggleGroup group = new ToggleGroup();
    for (Themes.Preset preset : Themes.Preset.values()) {
      RadioMenuItem item = new RadioMenuItem(preset.label());
      item.setUserData(preset);
      item.setToggleGroup(group);
      item.setSelected(preset == active);
      item.setOnAction(event -> {
        Themes.apply(preset);
        if (this.settings != null) {
          this.settings.theme(preset.id());
        }
      });
      themeMenu.getItems().add(item);
      if (preset == Themes.Preset.MODENA || preset == Themes.Preset.DRACULA || preset == Themes.Preset.TRANSIT_DARK) {
        themeMenu.getItems().add(new SeparatorMenuItem());
      }
    }
  }
}
