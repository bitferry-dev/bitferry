package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.Paths;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import org.bitferry.vault.*;
import javafx.application.*;
import javafx.geometry.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.*;
import javafx.event.ActionEvent;

/// The creation and modification dialogs: the new volume and the unified task forms,
/// and the entry of the guided task creation wizard. The heavy lifting (endpoint
/// parsing, task construction, mutation, commit) travels through the context's
/// operations thread mirroring the CLI command flows; failures are surfaced both in
/// the error alerts and the general log.
final class Dialogs {

  private Dialogs() {}

  /// Hook for tests to intercept dialogs instead of blocking on user interaction.
  static Function<Alert, Optional<ButtonType>> dialogPrompter = Dialog::showAndWait;

  /// Hook for tests to intercept the shared task form dialog (the new and the
  /// modify one) instead of blocking on user interaction.
  static Function<Dialog<ButtonType>, Optional<ButtonType>> taskDialogPrompter = Dialog::showAndWait;

  /// One selectable endpoint of an existing task (for endpoint chaining).
  record ChainedEndpointChoice(Task donor, EndpointChain.Side donorSide, String label) {
    @Override
    public String toString() {
      return label;
    }
  }

  /// Raised when neither endpoint of a candidate task belongs to a registered
  /// Bitferry volume, leaving no volume storage file where the task can be saved.
  static final class UnstorableTaskError extends BitferryError {
    final String operation;
    final Endpoint source;
    final Endpoint destination;

    UnstorableTaskError(Endpoint source, Endpoint destination) {
      this(null, source, destination);
    }

    UnstorableTaskError(String operation, Endpoint source, Endpoint destination) {
      super("Task cannot be saved because neither endpoint belongs to a registered Bitferry volume.");
      this.operation = operation;
      this.source = source;
      this.destination = destination;
    }
  }

  /// Show a validation error from the task form or wizard, rendering structured
  /// [MessageDialog] guidance for [UnstorableTaskError] and backend probe failures.
  static void showValidationError(AppContext context, RuntimeException e) {
    if (e instanceof UnstorableTaskError ute) {
      String sourceLabel = Restore.OPERATION.equals(ute.operation) ? "Repository" : "Source";
      String destLabel = Backup.OPERATION.equals(ute.operation) ? "Repository" : "Destination";
      alert(context, Alert.AlertType.ERROR, "Cannot store task", b -> b
        .paragraph("Tasks are stored inside a Bitferry volume.")
        .detail(d -> d
          .row(sourceLabel, s -> s.mono(EndpointChain.specifier(ute.source)))
          .row(destLabel, s -> s.mono(EndpointChain.specifier(ute.destination))))
        .paragraph(s -> s.muted("At least one endpoint ("
            + sourceLabel.toLowerCase(Locale.ROOT) + " or " + destLabel.toLowerCase(Locale.ROOT)
            + ") must be inside a registered Bitferry volume. Use ")
          .button("Smart", Icons.Symbol.WAND)
          .muted(" or ")
          .button("Volume", Icons.Symbol.DRIVE)
          .muted(" to select a volume folder, or create a volume in one of these directories first.")));
      return;
    }
    showStructuredError(context, "Validation failed", e);
  }

  /// Show an exception as a structured [MessageDialog] error alert.
  static void showError(AppContext context, String title, Throwable e) {
    if (e instanceof BitferryError error && error.isStructured()) {
      showStructuredBitferryError(context, title, error);
      return;
    }
    showStructuredError(context, title, describe(e));
  }

  private static void showStructuredBitferryError(AppContext context, String title, BitferryError error) {
    String rawSummary = error.summary() != null && !error.summary().isBlank()
      ? error.summary().trim() : "Operation failed";
    String headline = capitalize(rawSummary);
    if (!headline.endsWith(".") && !headline.endsWith("!") && !headline.endsWith("?")) {
      headline += ".";
    }
    List<String> causeLines = collectCauseLines(error.getCause());
    boolean inlineCause = causeLines.size() == 1 && causeLines.getFirst().length() <= 140;
    String paragraph = headline;
    alert(context, Alert.AlertType.ERROR, title, b -> {
      b.paragraph(paragraph);
      if (!error.details().isEmpty() || inlineCause) {
        b.detail(d -> {
          for (BitferryError.Detail detail : error.details()) {
            switch (detail.kind()) {
              case TEXT -> d.row(detail.label(), s -> s.text(detail.value()));
              case PATH -> d.row(detail.label(), s -> s.path(detail.value()));
              case VOLUME_TAG -> d.row(detail.label(), s -> s.volumeTag(detail.value()));
              case TASK_TAG -> d.row(detail.label(), s -> s.bold(detail.value()));
              case MONO -> d.row(detail.label(), s -> s.mono(detail.value()));
              case DANGER -> d.row(detail.label(), s -> s.danger(detail.value()));
            }
          }
          if (inlineCause) {
            d.row("Cause", s -> s.danger(causeLines.getFirst()));
          }
        });
      }
      if (causeLines.size() > 1 || (causeLines.size() == 1 && !inlineCause)) {
        b.preview("Details", causeLines, "(no details)");
      }
    });
  }

  private static List<String> collectCauseLines(Throwable cause) {
    List<String> lines = new ArrayList<>();
    String prev = null;
    for (Throwable t = cause; t != null; t = t.getCause()) {
      String msg = t.getMessage();
      String text = msg != null && !msg.isBlank() ? msg.trim() : t.getClass().getSimpleName();
      if (text.equals(prev)) continue;
      prev = text;
      for (String line : text.split("\\R")) {
        String trimmed = line.trim();
        if (!trimmed.isEmpty()) lines.add(trimmed);
      }
    }
    return lines;
  }

  /// The user-facing text of a failure: its message, or the exception type when it
  /// carries none (a bare NullPointerException must not surface as "null").
  static String describe(Throwable e) {
    if (e == null) return "Unknown error";
    String message = e.getMessage();
    return message != null && !message.isBlank() ? message.trim() : e.getClass().getSimpleName();
  }

  private static void showStructuredError(AppContext context, String title, RuntimeException e) {
    showError(context, title, e);
  }

  private static void showStructuredError(AppContext context, String title, String rawMessage) {
    String raw = rawMessage != null && !rawMessage.isBlank() ? rawMessage.trim() : "Unknown error";
    int probeIdx = raw.indexOf(" [probe exit code ");
    if (probeIdx > 0 && raw.endsWith("]")) {
      // "<statement> (<cause>) [probe exit code N, rclone reported: ...]": the
      // statement names the location and the parenthetical carries the cause the
      // backend output established (see RcloneExecutor.conform) - each gets its
      // own row, and the paragraph keeps the statement only
      String summary = raw.substring(0, probeIdx).trim();
      String probeBody = raw.substring(probeIdx + 2, raw.length() - 1);
      String reportedMarker = ", rclone reported: ";
      int reportedIdx = probeBody.indexOf(reportedMarker);
      String exitPart = reportedIdx >= 0 ? probeBody.substring(0, reportedIdx) : probeBody;
      String exitCode = exitPart.replace("probe exit code ", "").trim();
      List<String> lines = new ArrayList<>();
      if (reportedIdx >= 0) {
        for (String part : probeBody.substring(reportedIdx + reportedMarker.length()).split(" \\| ")) {
          String trimmed = part.trim();
          if (!trimmed.isEmpty() && !"[".equals(trimmed) && !"]".equals(trimmed)) {
            lines.add(trimmed);
          }
        }
      }
      String location = extractQuotedPath(summary);
      String cause = extractTrailingParenthetical(summary);
      String statement = summary;
      if (cause != null) statement = statement.substring(0, statement.length() - cause.length() - 2);
      if (location != null) statement = statement.replace(" in '" + location + "'", "");
      String paragraph = capitalize(statement.trim()) + ".";
      String causeText = cause == null ? null : capitalize(cause);
      alert(context, Alert.AlertType.ERROR, title, b -> {
        b.paragraph(paragraph);
        b.detail(d -> {
          if (location != null) d.row("Location", s -> s.path(location));
          if (causeText != null) d.row("Cause", s -> s.danger(causeText));
          d.row("Probe exit", s -> s.mono(exitCode));
        });
        if (!lines.isEmpty()) {
          b.preview("Rclone output", lines, "(no output)");
        }
      });
      return;
    }
    String resticPrefix = "Restic repository at ";
    String resticMarker = " does not accept the provided password";
    if (raw.startsWith(resticPrefix) && raw.contains(resticMarker)) {
      int markerIdx = raw.indexOf(resticMarker);
      String repo = raw.substring(resticPrefix.length(), markerIdx).trim();
      String suffix = raw.substring(markerIdx + resticMarker.length()).trim();
      alert(context, Alert.AlertType.ERROR, title, b -> {
        b.paragraph("The Restic repository does not accept the provided password.");
        b.detail(d -> {
          d.row("Repository", s -> s.path(repo));
          d.row("Cause", s -> s.danger("Incorrect repository password"));
        });
        if (!suffix.isEmpty()) {
          String note = suffix.startsWith("(") && suffix.endsWith(")")
            ? suffix.substring(1, suffix.length() - 1) : suffix;
          b.paragraph(s -> s.muted(capitalize(note) + "."));
        }
      });
      return;
    }
    List<String> lines = Arrays.stream(raw.split("\\R"))
      .map(String::trim)
      .filter(s -> !s.isEmpty())
      .toList();
    alert(context, Alert.AlertType.ERROR, title, b -> {
      b.paragraph(capitalize(lines.isEmpty() ? raw : lines.getFirst()));
      if (lines.size() > 1) {
        b.preview("Details", lines.subList(1, lines.size()), "(no details)");
      }
    });
  }

  private static String capitalize(String text) {
    if (text == null || text.isEmpty()) return text;
    return Character.toUpperCase(text.charAt(0)) + text.substring(1);
  }

  private static String extractQuotedPath(String text) {
    int start = text.indexOf('\'');
    int end = start >= 0 ? text.indexOf('\'', start + 1) : -1;
    return end > start ? text.substring(start + 1, end) : null;
  }

  /// The content of the parenthetical the text ends with ("... (wrong password)"
  /// yields "wrong password"), or null when the text does not end with one.
  private static String extractTrailingParenthetical(String text) {
    if (!text.endsWith(")")) return null;
    int open = text.lastIndexOf('(');
    return open >= 0 ? text.substring(open + 1, text.length() - 1) : null;
  }


  /// Hook for tests to intercept the endpoint chaining picker instead of showing ChoiceDialog.
  static Function<List<ChainedEndpointChoice>, Optional<ChainedEndpointChoice>> chainPrompter;

  /// Hook for tests to intercept the volume picker dialog instead of showing it.
  static Function<List<Volume>, Optional<Volume>> volumePrompter;

  /// Hook for tests to intercept the volume discovery tri-choice (the location
  /// outside the scanning policy) instead of blocking on user interaction.
  static Function<Alert, Optional<ButtonType>> discoveryPrompter = Dialog::showAndWait;

  /// Hook for tests to intercept the volume directory chooser instead of blocking on user interaction.
  static BiFunction<DirectoryChooser, Window, File> directoryPrompter = DirectoryChooser::showDialog;

  /// Hook for tests to intercept the non-blocking alerts (the validation and the
  /// failure reports) instead of showing them.
  static Consumer<Alert> alertSink = Alert::show;

  /// Center the dialog on the screen hosting the specified owner window (the primary
  /// screen when ownerless): the dialog size is only known after the showing layout
  /// pass, hence the shown-hook sizing and positioning. The owner-based screen
  /// resolution keeps the multi-monitor setups sane - the dialogs appear on the
  /// screen the application lives on rather than at the platform's default placement.
  static void centerOnScreen(Dialog<?> dialog, Window owner) {
    Icons.applyAppIcon(dialog);
    Themes.attachStylesheet(dialog.getDialogPane());
    dialog.setOnShown(x -> {
      Screen screen = Screen.getPrimary();
      if (owner != null) {
        for (Screen candidate : Screen.getScreens()) {
          if (candidate.getVisualBounds().contains(owner.getX() + owner.getWidth() / 2, owner.getY() + owner.getHeight() / 2)) {
            screen = candidate;
            break;
          }
        }
      }
      Rectangle2D bounds = screen.getVisualBounds();
      Window window = dialog.getDialogPane().getScene().getWindow();
      Runnable fitAndCenter = () -> {
        dialog.getDialogPane().applyCss();
        dialog.getDialogPane().layout();
        window.sizeToScene();
        window.setX(bounds.getMinX() + (bounds.getWidth() - window.getWidth()) / 2);
        window.setY(bounds.getMinY() + (bounds.getHeight() - window.getHeight()) / 2);
      };
      fitAndCenter.run();
      Platform.runLater(fitAndCenter);
    });
  }

  /// Show the new volume dialog; the creation is asynchronous.
  static void newVolume(AppContext context, LogController logs) {
    DirectoryChooser chooser = new DirectoryChooser();
    chooser.setTitle("Select Bitferry volume root directory");
    File initial = new File(System.getProperty("user.home"));
    if (initial.isDirectory()) chooser.setInitialDirectory(initial);
    File root = directoryPrompter.apply(chooser, context.ownerWindow);
    if (root == null) return;
    createVolume(context, logs, root.toPath());
  }

  /// Create a volume at the specified path with confirmation or overwrite warning dialog.
  static void createVolume(AppContext context, LogController logs, Path path) {
    Path canonical = Bitferry.canonicalize(path);
    Path storage = canonical.resolve(Bitferry.STORAGE);
    Manager currentManager = context.manager();
    Volume occupied = currentManager.liveVolumes().values().stream()
      .filter(v -> v.root().equals(canonical))
      .findFirst().orElse(null);
    boolean exists = Files.exists(storage) || Files.exists(path.resolve(Bitferry.STORAGE)) || occupied != null;

    if (exists) {
      Optional<ButtonType> result = MessageDialog.create(Alert.AlertType.WARNING, "Overwrite Bitferry volume")
        .owner(context)
        .paragraph("This folder already holds a Bitferry volume. Overwriting it replaces its storage file: the tasks stored in it are lost together with the passwords kept in its vault.")
        .paragraph(s -> s.muted("The other contents of the folder are kept."))
        .detail(d -> d.row("Location", s -> s.path(path)))
        .prompt("Overwrite existing Bitferry volume?")
        .buttons(ButtonType.YES, ButtonType.NO)
        .defaultButton(ButtonType.NO)
        .showAndWait(dialogPrompter);
      if (result.isEmpty() || result.get() != ButtonType.YES) return;
    }

    // The discovery tri-choice: the location outside the volume scanning policy
    // (the per-site scanned locations, the BITFERRY_PATH entries, the home
    // directory, the mount roots - the probing is exact-root, no recursion) hosts
    // the volume the next start will not discover - offer adding it to the
    // per-site scanned locations list
    boolean addToSearchRoots = false;
    if (!Paths.covers(canonical)) {
      ButtonType createAndAdd = new ButtonType("Create and add", ButtonBar.ButtonData.OK_DONE);
      ButtonType createWithout = new ButtonType("Create without adding", ButtonBar.ButtonData.NO);
      Optional<ButtonType> choice = MessageDialog.create(Alert.AlertType.CONFIRMATION, "Bitferry volume discovery")
        .owner(context)
        .paragraph("Bitferry does not scan this location automatically, so it will not discover the new volume on its next start.")
        .detail(d -> d.row("Location", s -> s.path(path)))
        .prompt("Add this location to the volume search paths?")
        .buttons(createAndAdd, createWithout, ButtonType.CANCEL)
        .showAndWait(discoveryPrompter);
      if (choice.isEmpty() || choice.get() == ButtonType.CANCEL) return;
      addToSearchRoots = createAndAdd.equals(choice.get());
    }
    final boolean addOnCreate = addToSearchRoots;

    runAsync(context, "Create Bitferry volume", () -> {
      Manager manager = context.manager();
      if (!manager.simulate) {
        String problem = Volume.storabilityProblem(path);
        if (problem != null) {
          throw new BitferryError(problem);
        }
      }
      Volume occ = manager.liveVolumes().values().stream()
        .filter(v -> v.root().equals(canonical))
        .findFirst().orElse(null);
      if (occ != null) {
        occ.delete();
        for (Task t : occ.tasks().values()) {
          if (t.referredVolumes().stream().allMatch(vtag -> vtag.equals(occ.tag()))) {
            manager.deregisterTask(t);
          }
        }
        manager.deregisterVolume(occ);
      }
      boolean oldForce = manager.force;
      manager.force = exists;
      try {
        // The creation registers the volume only upon its successful pristine
        // commit (a failed creation leaves nothing behind); the follow-up commit
        // persists the rest of the volume set as before
        Volume volume = Volume.create(manager, path);
        manager.commit();
        if (manager.simulate) {
          logs.log("Simulated Bitferry volume " + AnsiFormat.tag(volume.tag()) + " creation (nothing was written) at " + AnsiFormat.path(volume.root()));
        } else {
          logs.log("Bitferry volume " + AnsiFormat.tag(volume.tag()) + " created at " + AnsiFormat.path(volume.root()));
        }
        // The discovery tri-choice follow-up: the created-and-added location rides
        // the per-site scanned locations list (the next start discovers the volume)
        if (addOnCreate && !manager.simulate) {
          List<String> roots = new ArrayList<>(Paths.load());
          if (!roots.contains(canonical.toString())) {
            roots.add(canonical.toString());
            try {
              Paths.save(roots);
              logs.log("The location " + AnsiFormat.path(canonical) + " was added to the volume search paths");
            } catch (BitferryError e) {
              // The volume is created already: the location that stayed unpersisted
              // is a warning, not a creation failure
              logs.log(AnsiFormat.warning("The location " + AnsiFormat.path(canonical) + " was not added to the volume search paths: " + e.getMessage()));
            }
          }
        }
        context.fireModelChanged();
      } catch (RuntimeException e) {
        context.fireModelChanged();
        throw e;
      } finally {
        manager.force = oldForce;
      }
    }, logs);
  }

  /// Show the new task dialog returning once the form is dismissed; the creation
  /// itself is asynchronous.
  static void newTask(AppContext context, LogController logs, BooleanSupplier busy) {
    if (busy.getAsBoolean()) {
      alert(context, Alert.AlertType.WARNING, "Busy", "A run is in progress; wait for it to finish.");
      return;
    }
    showTaskDialog(context, logs, "New task", "Create a new task", "Create",
      TaskFormController.load(context, null), null);
  }

  /// Show the guided task creation wizard returning once it is dismissed; the creation
  /// itself is asynchronous. The wizard asks for the operation, the two locations and
  /// the repository password only - the task comes out with the operation defaults for
  /// everything else (the advanced form above stays for the rest).
  static void newTaskWizard(AppContext context, LogController logs, BooleanSupplier busy) {
    if (busy.getAsBoolean()) {
      alert(context, Alert.AlertType.WARNING, "Busy", "A run is in progress; wait for it to finish.");
      return;
    }
    TaskWizard.show(context, TaskWizardController.load(context, logs))
      .ifPresent(wizard -> createTask(context, logs, wizard));
  }

  /// Show the modify task dialog returning once the form is dismissed; the modification
  /// itself is executed asynchronously on the operations thread.
  static void modifyTask(AppContext context, LogController logs, Task task, BooleanSupplier busy) {
    if (busy.getAsBoolean()) {
      alert(context, Alert.AlertType.WARNING, "Busy", "A run is in progress; wait for it to finish.");
      return;
    }
    showTaskDialog(context, logs, "Modify task " + task.tag(), "Modify the settings of task " + task.tag(), "Save",
      TaskFormController.load(context, task), task);
  }

  /// The shared FXML-backed task form dialog shell: the title, the header, the
  /// OK-Cancel buttons, the validation filter, and the dismissal action. No fixed
  /// pane width: the form sizes the scroller to its content (scaled with the font
  /// size) and the dialog tracks it through the relayout's sizeToScene; the dialog
  /// stays resizable for the manual widening.
  private static void showTaskDialog(AppContext context, LogController logs, String title, String header, String okLabel,
                                     TaskFormController form, Task task) {
    Dialog<ButtonType> dialog = new Dialog<>();
    if (context.ownerWindow != null) dialog.initOwner(context.ownerWindow);
    dialog.setTitle(title);
    dialog.setHeaderText(header);
    dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
    ((Button) dialog.getDialogPane().lookupButton(ButtonType.OK)).setText(okLabel);
    dialog.getDialogPane().setContent(form.pane());
    dialog.setResizable(true);
    dialog.getDialogPane().applyCss();
    dialog.getDialogPane().layout();
    centerOnScreen(dialog, context.ownerWindow);
    // The validation rides on the OK button's action filter: a failing form keeps
    // the dialog open with the typed input intact (the post-close validation would
    // discard everything the user typed). The pre-flight check validates the candidate
    // task and runs backend conformance (probes password / salt against existing repositories
    // or encrypted remotes) off the FX thread before the dialog can dismiss.
    Button ok = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
    ok.addEventFilter(ActionEvent.ACTION, event -> {
      try {
        form.validate();
        TaskDraft draft = form.snapshot();
        if (task instanceof Restore restore) {
          boolean editSource = form.isSourceEditable();
          probeBeforeDismiss(context, dialog, ButtonType.OK, () -> {
            Endpoint repo = editSource ? Endpoints.parse(context.manager(), draft.source()) : restore.source();
            modifiedScope(restore, repo, draft);
          }, event);
        } else if (task == null && Restore.OPERATION.equals(draft.type())) {
          // A hand-entered snapshot scope may require a Restic query.
          probeBeforeDismiss(context, dialog, ButtonType.OK,
            () -> buildCandidateTask(context, draft, null).conform(), event);
        } else if (task == null) {
          Task candidate = buildCandidateTask(context, draft, null);
          // The wipe of an existing repository is confirmed before the backends are
          // probed and the dialog closes: a refusal keeps everything that was typed
          if (!confirmRepositoryWipe(context, candidate)) {
            event.consume();
            return;
          }
          conformBeforeDismiss(context, dialog, ButtonType.OK, candidate, event);
        }
      } catch (RuntimeException e) {
        showValidationError(context, e);
        event.consume();
      }
    });
    taskDialogPrompter.apply(dialog).filter(ButtonType.OK::equals).ifPresent(x -> {
      if (task == null) createTask(context, logs, form);
      else applyTaskModification(context, logs, task, form);
    });
  }

  private static final Object PROBING_KEY = new Object();

  /// Run [Task#conform] before allowing a task-creation dialog to dismiss. When the
  /// dialog is actually showing, the blocking backend probe runs on the operations
  /// thread with the dialog disabled and the wait cursor shown so the FX thread stays
  /// responsive; a passing probe closes the dialog with [okType], while a failure
  /// shows the validation alert and keeps the dialog open. Non-showing dialogs (the
  /// synchronous test prompter) probe inline.
  static void conformBeforeDismiss(AppContext context, Dialog<ButtonType> dialog, ButtonType okType,
                                   Task candidate, ActionEvent event) {
    probeBeforeDismiss(context, dialog, okType, candidate::conform, event);
  }

  private static void probeBeforeDismiss(AppContext context, Dialog<ButtonType> dialog, ButtonType okType,
                                         Runnable probe, ActionEvent event) {
    if (!dialog.isShowing()) {
      probe.run();
      return;
    }
    event.consume();
    DialogPane pane = dialog.getDialogPane();
    if (Boolean.TRUE.equals(pane.getProperties().get(PROBING_KEY))) return;
    pane.getProperties().put(PROBING_KEY, Boolean.TRUE);
    boolean wasDisabled = pane.isDisable();
    pane.setDisable(true);
    Scene scene = pane.getScene();
    Cursor prevCursor = scene != null ? scene.getCursor() : null;
    if (scene != null) scene.setCursor(Cursor.WAIT);
    Runnable restore = () -> {
      pane.getProperties().remove(PROBING_KEY);
      pane.setDisable(wasDisabled);
      if (scene != null) scene.setCursor(prevCursor);
    };
    try {
      context.operations().execute(() -> {
        Throwable failure = null;
        try {
          probe.run();
        } catch (RuntimeException | Error t) {
          failure = t;
        }
        Throwable error = failure;
        Platform.runLater(() -> {
          restore.run();
          if (!dialog.isShowing()) return;
          if (error != null) {
            showValidationError(context, error instanceof RuntimeException re
              ? re : new BitferryError("Validation failed", error));
            return;
          }
          dialog.setResult(okType);
          dialog.close();
        });
      });
    } catch (RuntimeException e) {
      restore.run();
      throw e;
    }
  }

  /// Hook for tests to intercept the existing-repository wipe confirmation instead of
  /// blocking on user interaction.
  static Function<Alert, Optional<ButtonType>> wipePrompter = Dialog::showAndWait;

  /// Whether the creation may go on. A new backup task carrying the Format flag erases
  /// the repository found at its destination with all its snapshots - the one
  /// destructive step of a task creation (the wizard carries no Format flag), so it is
  /// confirmed on its own. False when the user declined or dismissed the confirmation.
  static boolean confirmRepositoryWipe(AppContext context, Task candidate) {
    if (!(candidate instanceof Backup backup) || !Boolean.TRUE.equals(backup.formatMode())) return true;
    Endpoint repository = backup.repoEndpoint();
    if (!Restic.isRepository(repository)) return true;
    ButtonType erase = new ButtonType("Erase and create", ButtonBar.ButtonData.OK_DONE);
    Optional<ButtonType> result = MessageDialog.create(Alert.AlertType.WARNING, "Erase existing repository")
      .owner(context)
      .paragraph("The destination folder already holds a Restic repository.")
      .detail(d -> d.row("Repository", s -> s.path(repository.processOpts())))
      .paragraph(s -> s.warning("Creating the task erases this repository with all its snapshots before a new one is made in its place."))
      .prompt("Erase it and create a new repository?")
      .buttons(erase, ButtonType.CANCEL)
      .defaultButton(ButtonType.CANCEL)
      .showAndWait(wipePrompter);
    return result.isPresent() && result.get() == erase;
  }

  // Build a candidate task instance from the draft entries (pre-commit validation and
  // creation); the advanced form and the wizard supply the same view
  static Task buildCandidateTask(AppContext context, TaskDraft form, LogController logs) {
    Manager manager = context.manager();
    Endpoint source = Endpoints.parse(manager, form.source());
    Endpoint destination = Endpoints.parse(manager, form.destination());
    Task existing = manager.findTask(source, destination);
    if (existing != null) throw new BitferryError("Task " + existing.tag() + " already covers " + existing.describe());
    List<String> include = patterns(form.include());
    List<String> exclude = patterns(form.exclude());
    String execute = form.execute();
    boolean keyring = form.keyring();
    Task task = switch (form.type()) {
      case "copy" -> new Copy(manager, source, destination, execute, include, exclude);
      case "update" -> new Update(manager, source, destination, execute, include, exclude);
      case "replicate" -> new Replicate(manager, source, destination, execute, include, exclude);
      case "equalize" -> new Equalize(manager, source, destination, execute, include, exclude);
      // The backup carries no include filters (the capability is structurally
      // absent - restic backup filters by exclusion only)
      case "backup" -> {
        ServiceSettings svc = form.serviceSettings();
        Backup b = new Backup(manager, source, destination, form.password(), form.format(),
          execute, null, null, null, null, exclude, keyring);
        b.setCadence(svc.cadence());
        b.setCheck(svc.check());
        b.setForget(svc.forget());
        b.setPrune(svc.prune());
        yield b;
      }
      // The restore resolves its snapshot scope when targeting 'latest': the explicit
      // (or uniquely derived) source backup task whose snapshots it selects from - on a
      // shared (co-repository) repository the repo-wide fallback would restore whichever
      // sibling task's data is the newest
      case "restore" -> {
        String snapId = form.snapshotId();
        boolean isLatest = Restore.isLatestSnapshot(snapId);
        String requested = form.snapshotScope();
        String scope = (isLatest || (!requested.isEmpty() && !"-".equals(requested)))
          ? Restore.resolveSnapshotTag(manager, source, "-".equals(requested) ? null : requested, form.password())
          : null;
        if (logs != null) {
          if (!isLatest) {
            logs.log("Restore snapshot ID " + snapId);
          } else {
            logs.log(scope == null
              ? "No backup task bound to the repository found; the restore will select the newest bitferry-tagged snapshot repo-wide"
              : "Restore snapshot scope: backup task " + scope);
          }
        }
        Restore r = new Restore(manager, source, destination, form.password(), execute, include, exclude, keyring, scope, snapId);
        r.setCheck(form.serviceSettings().check());
        yield r;
      }
      default -> throw new BitferryError("Unknown task type " + form.type());
    };
    if (form.encryption() != null && task.supportsEncryption()) {
      task.setEncryption(form.encryption(), form.password(), form.salt(), Rclone.Encryption.options(form.profile()), keyring);
    }
    task.setManual(form.manual());
    if (manager.volumes().values().stream().noneMatch(v -> task.refersVolume(v.tag()))) {
      throw new UnstorableTaskError(task.operation(), source, destination);
    }
    return task;
  }

  // Run the task creation on the operations thread; the task registers itself
  // upon its successful one-time initialization only (a failed creation leaves
  // nothing behind - no frontend-side rollback is needed)
  private static void createTask(AppContext context, LogController logs, TaskDraft controls) {
    TaskDraft form = controls.snapshot();
    context.operations().execute(() -> {
      Task task = null;
      Manager manager = context.manager();
      try {
        task = buildCandidateTask(context, form, logs);
        Task candidate = task;
        // The forced re-initialization destroys an existing repository: record it
        // before it happens (the wipe itself is a backend-side action visible nowhere
        // else in the GUI). The simulation previews the wipe it does not perform
        if (candidate instanceof Backup backup && Boolean.TRUE.equals(backup.formatMode()) && Restic.isRepository(backup.repoEndpoint())) {
          String repository = AnsiFormat.endpoint(backup.repoEndpoint());
          logs.log(AnsiFormat.warning(manager.simulate
            ? "The existing Restic repository " + repository + " would be wiped with all its snapshots (simulated - nothing was written)"
            : "Wiping the existing Restic repository " + repository + " - all its snapshots are destroyed"));
        }
        manager.commit(task);
        logs.log(manager.simulate
          ? "Simulated task " + AnsiFormat.tag(candidate.tag()) + " creation (nothing was written"
            + (candidate instanceof Backup ? ", repository not initialized" : "")
            + "); recreate the task outside simulation mode to save it: " + AnsiFormat.task(candidate)
          : "Task " + AnsiFormat.tag(candidate.tag()) + " created: " + AnsiFormat.task(candidate));
        if (!manager.simulate && form.keyring() && candidate.usesVault()) {
          if (!KeyringVault.INSTANCE.available()) {
            logs.log("Password kept in the Bitferry volume (this computer has no usable keyring)");
          } else {
            try {
              if (!candidate.vaultVolume().isFixed()) {
                logs.log("Password stored in the keyring (the task's volume resides on removable media, so the password will not travel with it)");
              }
            } catch (BitferryError ignored) {
              // No volume-resident end: the persistence check reports it separately
            }
          }
        }
        context.fireModelChanged();
      } catch (RuntimeException e) {
        logs.log(AnsiFormat.error("Task creation failed: " + describe(e)));
        Platform.runLater(() -> errorAlert(context, "Task creation failed", e));
      }
    });
  }

  private static String modifiedScope(Restore restore, Endpoint repo, TaskDraft form) {
    String requested = form.snapshotScope();
    if ("-".equals(requested)) return null;
    if (requested.isEmpty()) requested = null;
    if (Objects.equals(requested, restore.snapshotTag()) && repo.equals(restore.source())) return requested;
    String password = form.password();
    if (requested != null && (password == null || password.isEmpty())) password = restore.password();
    return Restore.resolveSnapshotTag(restore.manager(), repo, requested, password);
  }

  // Apply modifications to an existing task on the operations thread
  static void applyTaskModification(AppContext context, LogController logs, Task task, TaskFormController controls) {
    TaskDraft form = controls.snapshot();
    boolean editSource = controls.isSourceEditable();
    boolean editDestination = controls.isDestinationEditable();
    boolean resticMode = controls.resticMode();
    context.operations().execute(() -> {
      Manager manager = context.manager();
      try {
        Task current = manager.task(task.tag());
        if (current == null) throw new BitferryError("Task " + task.tag() + " is no longer registered");

        Endpoint nextSource = editSource ? Endpoints.parse(manager, form.source()) : current.source();
        Endpoint nextDestination = editDestination ? Endpoints.parse(manager, form.destination()) : current.destination();
        current.validateEndpoints(nextSource, nextDestination);
        String scope = null;
        if (current instanceof Restore restore) {
          Restore.validateFilters(patterns(form.include()), patterns(form.exclude()));
          scope = modifiedScope(restore, nextSource, form);
        }

        // The value validation of everything applied below runs BEFORE any mutation:
        // the password rotation is the only step with an effect outside the storages
        // (the repository key changes for good), so it rides last among the
        // mutations, and nothing that can still be rejected may follow it. The
        // execution options are value-checked against the effective (the post-morph)
        // profile route: the morph is destructive (an equalize task loses its
        // bisync baseline on disk), so a failing set after it would leave the
        // half-applied morph behind
        Task.checkProcessOptions(form.execute(), Task.processRouteFor(form.type()));

        // The morph carries the prior state over (the process options, the filters,
        // the flags), so the mutations below ride the morphed task and resolve
        // against the target operation's profile route
        if (!current.operation().equals(form.type())) {
          current = current.morph(form.type());
        }

        // Apply endpoint relocation after morph and pre-flight validation (handles
        // equalize baseline cleanup, VolumeVault relocation, and detached-volume commit flags).
        current.setEndpoints(nextSource, nextDestination);

        // Backend execution options (the resolution rides the task's profile route)
        current.setProcessOptions(form.execute());

        // Backup retention, check, prune, and cadence options
        if (current instanceof Backup backup) {
          ServiceSettings svc = form.serviceSettings();
          backup.setForget(svc.forget());
          backup.setCheck(svc.check());
          backup.setPrune(svc.prune());
          backup.setCadence(svc.cadence());
        }

        // Restore snapshot ID, scope, and check re-selection: '-' clears the explicit
        // scope (the default derived selection applies at run time); unchanged scopes skip re-probing.
        if (current instanceof Restore restore) {
          restore.setCheck(form.serviceSettings().check());
          restore.setSnapshotId(form.snapshotId());
          if (!Objects.equals(scope, restore.snapshotTag())) restore.setSnapshotTag(scope);
        }

        // The manual flag (the mass-run participation): the dialog checkbox is the
        // editor (the grid checkbox mirrors it)
        current.setManual(form.manual());

        // Include filters: the capability is structural ([IncludeFilters] on the rclone
        // family and the restore tasks), so the type test replaces the runtime
        // predicate — the backup tasks carry neither the state nor the accessors,
        // and the form field is disabled for them
        if (current instanceof IncludeFilters includable) {
          List<String> include = patterns(form.include());
          if (include.isEmpty()) {
            includable.clearInclude();
          } else {
            includable.setInclude(include);
          }
        }

        // Exclude filters
        List<String> exclude = patterns(form.exclude());
        if (exclude.isEmpty()) {
          current.clearExclude();
        } else {
          current.setExclude(exclude);
        }

        // The password-storage migration: the radio selection (mirroring the task's
        // current provider) differing from the actual one moves the token between the
        // volume vault and the OS keyring. It precedes the rotation: it can still
        // fail (the keyring write), and the rotation that follows stores the new
        // password with the provider holding the token anyway - the migrated-to one
        if (current.usesVault()) {
          boolean wantKeyring = form.keyring();
          boolean heldKeyring = current.vaultProvider().orElse(Vault.volume()) == Vault.keyring();
          // The gray-out artifact: a keyring-held token on a keyring-less host reads
          // as the vault (the radio is disabled and cannot be selected) - the apparent
          // difference is not a user decision, so the migration is skipped instead of
          // attempting the doomed retrieval
          if (heldKeyring && !KeyringVault.INSTANCE.available() && !wantKeyring) {
            logs.log("The password storage was not changed (this computer has no usable keyring, so the password cannot be moved out of it)");
          } else if (wantKeyring != heldKeyring) {
            current.migrateVault(wantKeyring);
            logs.log((manager.simulate ? "Simulated password storage move to " : "Password storage moved to ") + (wantKeyring ? "the keyring" : "the Bitferry volume") + " for task " + AnsiFormat.tag(current.tag()));
          }
        }

        // The rotation rides last among the mutations (restic only): nothing that can
        // still be rejected may leave the repository re-keyed with the new password
        // unpersisted. The invisible co-repository tasks (their volumes are absent)
        // keep the stale token: their runs fail the authentication until re-synced
        // (by the auto-heal upon the next run, or by re-entering the password)
        if (resticMode && !form.password().isEmpty()) {
          List<String> stale = manager.passwd((Restic) current, form.password());
          logs.log((manager.simulate ? "Simulated password update for task " : "Password updated for task ") + AnsiFormat.tag(current.tag()));
          if (!stale.isEmpty()) {
            logs.log(AnsiFormat.warning("The co-repository " + AnsiFormat.count(stale.size(), "task") + " " + String.join(", ", stale)
              + " could not be reached, so their stored passwords were not updated (the volumes holding them are not attached at the moment)."
              + " Their next runs re-sync the stored password from a sibling task automatically, or the password can be re-entered"));
          }
        }

        manager.commit();
        logs.log((manager.simulate ? "Simulated changes to task " : "Modified task ") + AnsiFormat.tag(current.tag()) + ": " + AnsiFormat.task(current));
        context.fireModelChanged();
      } catch (RuntimeException e) {
        logs.log(AnsiFormat.error("Task modification failed: " + describe(e)));
        Platform.runLater(() -> errorAlert(context, "Task modification failed", e));
      }
    });
  }

  // The comma-separated specifier list into the pattern list
  static List<String> patterns(String spec) {
    List<String> patterns = new ArrayList<>();
    if (spec != null && !spec.isBlank()) {
      for (String part : spec.split(",")) {
        part = part.trim();
        if (!part.isEmpty()) patterns.add(part);
      }
    }
    return patterns;
  }

  /// Run an action on the context's operations thread surfacing failures into the log and the error alert.
  static void runAsync(AppContext context, String title, Runnable action, LogController logs) {
    context.operations().execute(() -> {
      try {
        action.run();
      } catch (RuntimeException e) {
        // The whole unchecked family surfaces (the BitferryError along with the
        // invalid-path/security-style failures): neither the log nor the alert
        // may be silently skipped
        logs.log(AnsiFormat.error(title + " failed: " + describe(e)));
        Platform.runLater(() -> errorAlert(context, title + " failed", e));
      }
    });
  }

  /// Confirm the action and run it on the context's operations thread surfacing
  /// the failures into the log and the error alert. Shared by the dialogs and the
  /// per-tab management actions.
  static void confirmAndRun(AppContext context, String title, String text, Runnable action, LogController logs) {
    Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, text, ButtonType.OK, ButtonType.CANCEL);
    confirm.setTitle(title);
    confirm.setHeaderText(null);
    ((Button) confirm.getDialogPane().lookupButton(ButtonType.OK)).setDefaultButton(false);
    ((Button) confirm.getDialogPane().lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
    if (context.ownerWindow != null) confirm.initOwner(context.ownerWindow);
    centerOnScreen(confirm, context.ownerWindow);
    dialogPrompter.apply(confirm).filter(ButtonType.OK::equals).ifPresent(x ->
      runAsync(context, title, action, logs));
  }

  /// Confirm a richly formatted [MessageDialog] and run the action on the operations thread.
  static void confirmAndRun(AppContext context, String title, Consumer<MessageDialog.Builder> configure, Runnable action, LogController logs) {
    MessageDialog.Builder builder = MessageDialog.create(Alert.AlertType.CONFIRMATION, title)
      .owner(context)
      .buttons(ButtonType.OK, ButtonType.CANCEL)
      .defaultButton(ButtonType.CANCEL);
    configure.accept(builder);
    builder.showAndWait(dialogPrompter).filter(ButtonType.OK::equals).ifPresent(x ->
      runAsync(context, title, action, logs));
  }

  /// The error alert dialog (the failures also travel into the general log).
  static void errorAlert(AppContext context, String title, Throwable e) {
    showError(context, title, e);
  }

  static void alert(AppContext context, Alert.AlertType type, String title, String text) {
    Alert alert = new Alert(type, text, ButtonType.OK);
    alert.setTitle(title);
    alert.setHeaderText(null);
    if (context.ownerWindow != null) alert.initOwner(context.ownerWindow);
    centerOnScreen(alert, context.ownerWindow);
    alertSink.accept(alert);
  }

  static void alert(AppContext context, Alert.AlertType type, String title, Consumer<MessageDialog.Builder> configure) {
    MessageDialog.Builder builder = MessageDialog.create(type, title).owner(context);
    configure.accept(builder);
    builder.show(alertSink);
  }

  /// Show the volume search roots dialog (ItemListDialog) and persist changes if accepted.
  static void manageSearchPaths(AppContext context, LogController logs) {
    List<String> current = Paths.load();
    Optional<List<String>> result = ItemListDialog.show(context.ownerWindow, "Bitferry volume search paths", null, current, null, "Select Bitferry volume search path");
    if (result.isEmpty()) return;
    List<String> updated = result.get();
    if (updated.equals(current)) {
      logs.log("Bitferry volume search paths unchanged");
      return;
    }
    try {
      Paths.save(updated);
    } catch (BitferryError e) {
      // A separator-bearing entry cannot be persisted unambiguously (it would split
      // into two on the following load), and a failed flush keeps the new list in
      // the memory only: report the refusal instead of a change
      alert(context, Alert.AlertType.ERROR, "Search paths not saved", e.getMessage());
      return;
    }
    logs.log("Bitferry volume search paths updated: " + AnsiFormat.count(updated.size(), "directory"));
    context.reload();
  }

  /// Automated repair flow: runs a read-only health check first, offers one-click
  /// automatic fixes for safe issues, only prompts for passwords when stored and
  /// sibling passwords cannot open the backend, and tucks manual/destructive choices
  /// behind an optional Advanced button.
  static void repairTask(AppContext context, LogController logs, Task task) {
    runAsync(context, "Health check", () -> {
      Repair.HealthReport report = context.manager().checkHealth(task, null);
      Platform.runLater(() -> presentHealthReport(context, logs, task, report));
    }, logs);
  }

  private static void presentHealthReport(AppContext context, LogController logs, Task task, Repair.HealthReport report) {
    boolean sim = context.manager().simulate;
    List<Repair.Operation> allOps = Repair.operationsFor(task);
    ButtonType advanced = new ButtonType("Advanced…", ButtonBar.ButtonData.OTHER);

    List<String> lines = report.checks().stream()
      .map(c -> (c.healthy() ? "✓ " : "! ") + c.area() + ": " + c.summary())
      .toList();

    if (report.isHealthy()) {
      MessageDialog.Builder builder = MessageDialog.create(Alert.AlertType.INFORMATION, "Health check")
        .header("No issues found for task " + task.tag())
        .owner(context)
        .preview("Checks", lines, "(no checks)");
      if (!allOps.isEmpty()) {
        builder.buttons(ButtonType.CLOSE, advanced).defaultButton(ButtonType.CLOSE);
      } else {
        builder.buttons(ButtonType.CLOSE).defaultButton(ButtonType.CLOSE);
      }
      builder.showAndWait(dialogPrompter).ifPresent(choice -> {
        if (advanced.equals(choice)) {
          openAdvancedRepairPicker(context, logs, task);
        }
      });
      return;
    }

    if (report.promptFix() != null) {
      Repair.Operation promptOp = report.promptFix();
      Optional<Repair.Input> maybeInput = promptCredentialRepairInput(context, task, promptOp);
      if (maybeInput.isPresent()) {
        previewAutoRepair(context, logs, task, maybeInput.get(), report);
      }
      return;
    }

    if (!report.autoFixes().isEmpty()) {
      String planText = report.autoFixes().stream()
        .map(Repair.Operation::label)
        .collect(java.util.stream.Collectors.joining(", "));
      ButtonType fixAuto = new ButtonType(sim ? "Simulate repair" : "Repair automatically", ButtonBar.ButtonData.OK_DONE);
      MessageDialog.Builder builder = MessageDialog.create(Alert.AlertType.CONFIRMATION, "Repair task " + task.tag())
        .header("Issues detected for task " + task.tag())
        .owner(context)
        .preview("Health check", lines, "(no checks)")
        .paragraph(s -> s.text(sim ? "Simulated automated repair would run: " : "Bitferry can fix these automatically: ").bold(planText).text("."));
      if (!allOps.isEmpty()) {
        builder.buttons(fixAuto, advanced, ButtonType.CANCEL).defaultButton(fixAuto);
      } else {
        builder.buttons(fixAuto, ButtonType.CANCEL).defaultButton(fixAuto);
      }
      builder.showAndWait(dialogPrompter).ifPresent(choice -> {
        if (fixAuto.equals(choice)) {
          executeAutoRepair(context, logs, task, Repair.Input.EMPTY, planText);
        } else if (advanced.equals(choice)) {
          openAdvancedRepairPicker(context, logs, task);
        }
      });
      return;
    }

    MessageDialog.Builder builder = MessageDialog.create(Alert.AlertType.WARNING, "Health check")
      .header("Issues found for task " + task.tag())
      .owner(context)
      .preview("Health check", lines, "(no checks)");
    if (!allOps.isEmpty()) {
      builder.buttons(ButtonType.CLOSE, advanced).defaultButton(ButtonType.CLOSE);
    } else {
      builder.buttons(ButtonType.CLOSE).defaultButton(ButtonType.CLOSE);
    }
    builder.showAndWait(dialogPrompter).ifPresent(choice -> {
      if (advanced.equals(choice)) {
        openAdvancedRepairPicker(context, logs, task);
      }
    });
  }

  private static void previewAutoRepair(AppContext context, LogController logs, Task task, Repair.Input input, Repair.HealthReport report) {
    boolean sim = context.manager().simulate;
    runAsync(context, "Verifying repair", () -> {
      List<String> preview = new ArrayList<>();
      boolean ok = context.manager().autoRepair(task, input, true, preview::add);
      Platform.runLater(() -> {
        if (!ok) {
          alert(context, Alert.AlertType.ERROR, "Repair verification failed", b -> {
            b.paragraph(s -> s.text("Verification did not succeed for task ").bold(task.tag()).text("."));
            if (!preview.isEmpty()) b.preview("Output", preview, "(no output)");
          });
          return;
        }
        String label = report.promptFix() != null ? report.promptFix().label() : "automated repair";
        ButtonType proceed = new ButtonType(sim ? "Simulate" : "Apply repair", ButtonBar.ButtonData.OK_DONE);
        MessageDialog.create(Alert.AlertType.CONFIRMATION, "Confirm repair")
          .header((sim ? "Simulate repair for task " : "Apply repair for task ") + task.tag())
          .owner(context)
          .preview("Verification (dry run)", preview, "(no output)")
          .buttons(proceed, ButtonType.CANCEL)
          .defaultButton(proceed)
          .showAndWait(dialogPrompter)
          .filter(proceed::equals)
          .ifPresent(x -> executeAutoRepair(context, logs, task, input, label));
      });
    }, logs);
  }

  private static void executeAutoRepair(AppContext context, LogController logs, Task task, Repair.Input input, String summary) {
    boolean sim = context.manager().simulate;
    runAsync(context, "Repair", () -> {
      Consumer<String> sink = logs.openRun((sim ? "simulated repair " : "repair ") + task.tag());
      boolean ok = context.manager().autoRepair(task, input, false, sink);
      sink.accept(ok
        ? "\u001B[32m" + (sim ? "Simulated repair completed." : "Repair completed successfully.") + "\u001B[0m"
        : "\u001B[31mRepair failed.\u001B[0m");
      logs.log((sim ? "Simulated repair " : "Repair ") + (ok ? "completed" : "failed") + " for task " + AnsiFormat.tag(task.tag()) + ": " + summary);
      if (ok && !sim) {
        context.fireModelChanged();
      }
    }, logs);
  }

  private static void openAdvancedRepairPicker(AppContext context, LogController logs, Task task) {
    List<Repair.Operation> operations = Repair.operationsFor(task);
    if (operations.isEmpty()) {
      alert(context, Alert.AlertType.INFORMATION, "Repair",
        "No advanced repair operations are available for " + task.backend() + " tasks.");
      return;
    }
    ChoiceDialog<Repair.Operation> operationPicker = new ChoiceDialog<>(operations.getFirst(), operations);
    if (context.ownerWindow != null) operationPicker.initOwner(context.ownerWindow);
    operationPicker.setTitle("Advanced repair — " + task.tag());
    operationPicker.setHeaderText("Select an explicit repair operation");
    operationPicker.setContentText("Operation:");
    centerOnScreen(operationPicker, context.ownerWindow);
    operationPicker.showAndWait().ifPresent(operation -> collectRepairInputAndPreview(context, logs, task, operation));
  }

  /// Prompt for missing credentials recovery after a run fails due to missing
  /// keyring/vault passwords. Uses the test-interceptable [dialogPrompter].
  static void offerCredentialRecovery(AppContext context, LogController logs, List<Task> tasks) {
    if (tasks == null || tasks.isEmpty()) return;
    Task target = tasks.getFirst();
    Repair.Operation op = Repair.operationsFor(target).stream()
      .filter(o -> "restore-credentials".equals(o.id()))
      .findFirst()
      .orElse(null);
    if (op == null) return;
    ButtonType restoreNow = new ButtonType("Restore password", ButtonBar.ButtonData.OK_DONE);
    MessageDialog.create(Alert.AlertType.WARNING, "Missing password")
      .header("Password missing for task " + target.tag())
      .owner(context)
      .paragraph(s -> s.text("Task ").bold(target.tag())
        .text(" failed because its stored password is missing (for example, deleted from the OS keyring)."
          + (tasks.size() > 1 ? " (" + tasks.size() + " tasks affected.)" : "")))
      .paragraph(s -> s.muted("You can restore and verify the password now without recreating the task."))
      .buttons(restoreNow, ButtonType.CANCEL)
      .defaultButton(restoreNow)
      .showAndWait(dialogPrompter)
      .filter(restoreNow::equals)
      .ifPresent(x -> collectRepairInputAndPreview(context, logs, target, op));
  }

  private static void collectRepairInputAndPreview(AppContext context, LogController logs, Task task, Repair.Operation operation) {
    Optional<Repair.Input> maybeInput = switch (operation.prompt()) {
      case NONE -> Optional.of(Repair.Input.EMPTY);
      case RESTIC_PASSWORD, RCLONE_CRYPT_PAIR -> promptCredentialRepairInput(context, task, operation);
      case RESYNC_MODE -> promptResyncModeInput(context, task);
    };
    maybeInput.ifPresent(input -> previewRepair(context, logs, task, operation, input));
  }

  private static Optional<Repair.Input> promptCredentialRepairInput(AppContext context, Task task, Repair.Operation operation) {
    boolean withSalt = operation.prompt() == Repair.PromptKind.RCLONE_CRYPT_PAIR;
    Dialog<Repair.Input> dialog = new Dialog<>();
    if (context.ownerWindow != null) dialog.initOwner(context.ownerWindow);
    dialog.setTitle("Restore password — " + task.tag());
    dialog.setHeaderText("Enter the " + (withSalt ? "encryption credentials" : "repository password") + " for task " + task.tag());
    dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

    PasswordField password = new PasswordField();
    password.setPromptText("Password");
    PasswordField salt = new PasswordField();
    salt.setPromptText("Salt / filename password (optional)");

    ToggleGroup vaultGroup = new ToggleGroup();
    RadioButton volumeVault = new RadioButton("Bitferry volume vault");
    RadioButton keyringVault = new RadioButton("OS keyring");
    volumeVault.setToggleGroup(vaultGroup);
    keyringVault.setToggleGroup(vaultGroup);
    boolean keyringAvailable = KeyringVault.INSTANCE.available();
    keyringVault.setDisable(!keyringAvailable);
    boolean preferKeyring = keyringAvailable && task.vaultProvider().orElse(Vault.volume()) == Vault.keyring();
    vaultGroup.selectToggle(preferKeyring ? keyringVault : volumeVault);

    GridPane grid = new GridPane();
    grid.setHgap(10);
    grid.setVgap(8);
    grid.addRow(0, new Label("Password:"), password);
    int row = 1;
    if (withSalt) {
      grid.addRow(row++, new Label("Salt:"), salt);
    }
    HBox vaultBox = new HBox(12, volumeVault, keyringVault);
    grid.addRow(row, new Label("Store in:"), vaultBox);
    dialog.getDialogPane().setContent(grid);
    Themes.attachStylesheet(dialog.getDialogPane());
    centerOnScreen(dialog, context.ownerWindow);

    dialog.setResultConverter(btn -> btn == ButtonType.OK
      ? new Repair.Input(password.getText(), withSalt ? salt.getText() : null, keyringVault.isSelected(), null)
      : null);
    return dialog.showAndWait();
  }

  private static Optional<Repair.Input> promptResyncModeInput(AppContext context, Task task) {
    List<String> modes = List.of("default (path1)", "newer", "path1", "path2", "older", "larger", "smaller");
    ChoiceDialog<String> modePicker = new ChoiceDialog<>(modes.getFirst(), modes);
    if (context.ownerWindow != null) modePicker.initOwner(context.ownerWindow);
    modePicker.setTitle("Bisync --resync mode — " + task.tag());
    modePicker.setHeaderText("Choose which side wins conflicts during --resync");
    modePicker.setContentText("Conflict mode:");
    centerOnScreen(modePicker, context.ownerWindow);
    return modePicker.showAndWait().map(choice -> {
      String mode = choice.startsWith("default") ? null : choice;
      return new Repair.Input(null, null, null, mode);
    });
  }

  // The dry-run preview continuation: the captured report informs the confirmation
  // below (the destructive operations show what they are about to remove).
  private static void previewRepair(AppContext context, LogController logs, Task task, Repair.Operation operation, Repair.Input input) {
    runAsync(context, "Repair preview", () -> {
      List<String> preview = new ArrayList<>();
      boolean ok = context.manager().repair(task, operation, input, true, preview::add);
      Platform.runLater(() -> {
        if (!ok) {
          alert(context, Alert.AlertType.ERROR, "Repair preview failed", b -> {
            b.paragraph(s -> s.text("The dry run of the repair did not succeed for task ").bold(task.tag()).text(" (").text(operation.label()).text(")."));
            if (!preview.isEmpty()) b.preview("Output", preview, "(no output)");
          });
          return;
        }
        offerRepairExecution(context, logs, task, operation, input, preview);
      });
    }, logs);
  }

  // The confirmation + execution continuation of the repair flow. The confirm alert
  // rides the prompter seam (the tests intercept it); the real run streams into a
  // dedicated run tab mirroring the runner UX.
  private static void offerRepairExecution(AppContext context, LogController logs, Task task,
                                           Repair.Operation operation, Repair.Input input, List<String> preview) {
    boolean sim = context.manager().simulate;
    ButtonType proceed = new ButtonType(sim ? "Simulate" : "Proceed", ButtonBar.ButtonData.OK_DONE);
    MessageDialog.Builder builder = MessageDialog.create(Alert.AlertType.CONFIRMATION, "Confirm repair")
      .header((sim ? "Simulate repair for task " : "Repair task ") + task.tag() + ": " + operation.label())
      .owner(context)
      .detail(d -> d
        .row("Task", s -> s.bold(task.tag()))
        .row("Operation", s -> {
          if (operation.destructive()) s.danger(operation.label());
          else s.text(operation.label());
        }));
    if (operation.destructive()) {
      builder.paragraph(s -> s.warning(operation.description()));
    }
    builder
      .preview("Preview (simulated)", preview, operation.destructive() ? "(no output; nothing to remove)" : "(no output)")
      .buttons(proceed, ButtonType.CANCEL)
      .defaultButton(ButtonType.CANCEL)
      .showAndWait(dialogPrompter)
      .filter(proceed::equals).ifPresent(x ->
        runAsync(context, "Repair", () -> {
        Consumer<String> sink = logs.openRun((sim ? "simulated repair " : "repair ") + task.tag());
        boolean ok = context.manager().repair(task, operation, input, false, sink);
        sink.accept(ok
          ? "\u001B[32m" + (sim ? "Simulated repair completed." : "Repair completed successfully.") + "\u001B[0m"
          : "\u001B[31mRepair failed.\u001B[0m");
        logs.log((sim ? "Simulated repair " : "Repair ") + (ok ? "completed" : "failed") + " for task " + AnsiFormat.tag(task.tag()) + ": " + operation.label());
        if (ok && !sim) {
          context.fireModelChanged();
        }
      }, logs));
  }

  /// Build the list of selectable endpoints from all live tasks (both intact and stale),
  /// excluding `exclude` (e.g. the task currently being modified).
  static List<ChainedEndpointChoice> chainedEndpointChoices(Manager manager, Task exclude) {
    return chainedEndpointChoices(manager, exclude, false);
  }

  /// Build the list of selectable endpoints from live tasks, optionally restricting
  /// to intact endpoints only (e.g. for the guided wizard).
  static List<ChainedEndpointChoice> chainedEndpointChoices(Manager manager, Task exclude, boolean intactOnly) {
    if (manager == null) return List.of();
    List<ChainedEndpointChoice> choices = new ArrayList<>();
    for (Task task : manager.liveTasks().values()) {
      if (task == exclude) continue;
      String status = task.isIntact() ? "" : ", stale";
      String prefix = task.tag() + " (" + task.operation() + status + ")";
      if (!intactOnly || task.source().isIntact()) {
        choices.add(new ChainedEndpointChoice(task, EndpointChain.Side.SOURCE,
          prefix + " — " + (task instanceof Restore ? "Repository" : "Source") + ": " + task.source().describe()
            + endpointTag(task, EndpointChain.Side.SOURCE)));
      }
      if (!intactOnly || task.destination().isIntact()) {
        choices.add(new ChainedEndpointChoice(task, EndpointChain.Side.DESTINATION,
          prefix + " — " + (task instanceof Backup ? "Repository" : "Destination") + ": " + task.destination().describe()
            + endpointTag(task, EndpointChain.Side.DESTINATION)));
      }
    }
    return choices;
  }

  private static String endpointTag(Task task, EndpointChain.Side side) {
    EndpointChain.BorrowedSettings b = EndpointChain.borrow(task, side, side);
    if (b == null) return "";
    return "restic".equals(b.backend()) ? " [repository]" : " [encrypted]";
  }

  /// Prompt the user to pick an endpoint from an existing task and resolve it (along
  /// with any borrowable encryption/repository/scope settings) for `targetSide`.
  static Optional<EndpointChain.Resolved> pickChainedEndpoint(AppContext context, Node owner, Task exclude, EndpointChain.Side targetSide) {
    return pickChainedEndpoint(context, owner, exclude, targetSide, false);
  }

  /// Prompt the user to pick an endpoint from an existing task, optionally
  /// restricting the list to intact endpoints only.
  static Optional<EndpointChain.Resolved> pickChainedEndpoint(AppContext context, Node owner, Task exclude, EndpointChain.Side targetSide, boolean intactOnly) {
    if (context == null) return Optional.empty();
    List<ChainedEndpointChoice> choices = chainedEndpointChoices(context.manager(), exclude, intactOnly);
    if (choices.isEmpty()) {
      alert(context, Alert.AlertType.INFORMATION, "Chained endpoint",
        intactOnly ? "No intact task endpoints are available to chain from." : "No existing tasks are available to chain from.");
      return Optional.empty();
    }
    Optional<ChainedEndpointChoice> picked;
    if (chainPrompter != null) {
      picked = chainPrompter.apply(choices);
    } else {
      ChainPickerController picker = ChainPickerController.load(choices, targetSide);
      Dialog<ButtonType> dialog = new Dialog<>();
      Window window = owner != null && owner.getScene() != null ? owner.getScene().getWindow() : context.ownerWindow;
      if (window != null) dialog.initOwner(window);
      dialog.setTitle("Select chained endpoint");
      dialog.setHeaderText(intactOnly ? "Select an intact endpoint of an existing task" : "Select an endpoint of an existing task");
      dialog.setResizable(true);
      dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
      Button selectBtn = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
      selectBtn.setText("Select");
      Icons.equip(selectBtn, Icons.Symbol.APPLY);
      selectBtn.disableProperty().bind(picker.selectedRowProperty().isNull());
      picker.setOnConfirm(() -> {
        if (!selectBtn.isDisable()) selectBtn.fire();
      });
      dialog.getDialogPane().setContent(picker.pane());
      centerOnScreen(dialog, window);
      picked = dialog.showAndWait().filter(ButtonType.OK::equals).flatMap(x -> picker.selectedChoice());
    }
    return picked.map(choice -> EndpointChain.resolve(
      context.manager(),
      "@" + choice.donor().tag() + ":" + (choice.donorSide() == EndpointChain.Side.SOURCE ? "src" : "dst"),
      targetSide));
  }

  /// Show the table-based volume selection dialog and return the chosen volume.
  static Optional<Volume> pickVolume(AppContext context, Node owner, List<Volume> volumes) {
    if (volumes == null || volumes.isEmpty()) return Optional.empty();
    if (volumePrompter != null) {
      return volumePrompter.apply(volumes);
    }
    VolumePickerController picker = VolumePickerController.load(volumes);
    Dialog<ButtonType> dialog = new Dialog<>();
    Window window = owner != null && owner.getScene() != null
      ? owner.getScene().getWindow()
      : (context != null ? context.ownerWindow : null);
    if (window != null) dialog.initOwner(window);
    dialog.setTitle("Select Bitferry volume");
    dialog.setHeaderText("Browse registered Bitferry volumes");
    dialog.setResizable(true);
    dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
    Button selectBtn = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
    selectBtn.setText("Select");
    Icons.equip(selectBtn, Icons.Symbol.APPLY);
    selectBtn.disableProperty().bind(picker.selectedRowProperty().isNull());
    picker.setOnConfirm(() -> {
      if (!selectBtn.isDisable()) selectBtn.fire();
    });
    dialog.getDialogPane().setContent(picker.pane());
    centerOnScreen(dialog, window);
    return dialog.showAndWait().filter(ButtonType.OK::equals).flatMap(x -> picker.selectedVolume());
  }
}
