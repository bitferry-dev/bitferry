package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import org.bitferry.vault.KeyringVault;
import javafx.application.Platform;
import javafx.fxml.*;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/// The task creation wizard controller (task_wizard.fxml): the guided way to a new
/// task for the users the advanced form does not serve - one page per entity to set
/// (the operation, the source and the destination locations, the repository password
/// with its storage), every page explaining its entity and describing the chosen
/// value. Everything the wizard never asks about comes out at the operation default
/// through [TaskDraft] (the same task the CLI creates with the options omitted), so
/// the task is built and committed by the pipeline the advanced form uses. The dialog
/// shell (the buttons, the step advance, the finish filter) lives in [TaskWizard].
public final class TaskWizardController implements TaskDraft {

  /// The wizard steps in the traversal order; the password one rides the restic
  /// family only.
  enum Step { OPERATION, SOURCE, DESTINATION, PASSWORD, FINISH }

  /// One operation offered on the first page: the operation name, the display title,
  /// the one-line summary beside it and the explanatory details.
  private record Operation(String name, String title, String summary, String details) {}

  /// A snapshot scope choice of the restore repository: the backup task tag carried
  /// through the combo box, shown with the location that task backs up.
  private record ScopeChoice(String tag, String display) {
    @Override
    public String toString() {
      return display;
    }
  }

  /// The title and the lead-in of a location page.
  private record LocationTexts(String title, String intro) {}

  /// The operations in the offered order.
  private static final List<Operation> OPERATIONS = List.of(
    new Operation(Copy.OPERATION, "Copy", "overwrite the destination with the source",
      "Every file is copied from the source to the destination, replacing what is already there. "
      + "Files that exist only at the destination are left untouched."),
    new Operation(Update.OPERATION, "Update", "add new and changed files only",
      "Only files that are new or changed at the source are copied. Files that are newer at the destination "
      + "are skipped, and files that exist only at the destination are left untouched."),
    new Operation(Replicate.OPERATION, "Replicate", "make the destination an exact copy of the source",
      "New and changed files are copied, and files that were deleted from the source are deleted at the "
      + "destination as well."),
    new Operation(Equalize.OPERATION, "Equalize", "bring both sides in line with each other",
      "Files are copied in whichever direction they are missing or newer, so both ends hold the same files. "
      + "Use it when both sides are changed independently."),
    new Operation(Backup.OPERATION, "Backup", "keep point-in-time snapshots",
      "The source is stored in a backup repository: deduplicated, compressed and encrypted, with every "
      + "snapshot restorable on its own. The repository is not browsable like a normal folder; use Restore "
      + "to get files back."),
    new Operation(Restore.OPERATION, "Restore", "bring files back from a backup",
      "Files are taken from a backup repository and written to the destination. By default the newest "
      + "snapshot is restored.")
  );

  @FXML
  private BorderPane root;

  @FXML
  private VBox stepsBox;

  @FXML
  private ScrollPane pages;

  @FXML
  private VBox operationPage;

  @FXML
  private VBox operationChoices;

  @FXML
  private Label operationDetails;

  @FXML
  private VBox locationPage;

  @FXML
  private Label locationTitle;

  @FXML
  private Label locationIntro;

  @FXML
  private Label volumeExplanation;

  // Not named "location": the FXML loader reserves that field name for the document URL
  @FXML
  private TextField locationEntry;

  @FXML
  private Button browseLocation;

  @FXML
  private Label locationNote;

  @FXML
  private VBox volumeOffer;

  @FXML
  private Label volumeWarning;

  @FXML
  private Button makeVolume;

  @FXML
  private Label repositoryNote;

  @FXML
  private VBox scopeBox;

  @FXML
  private ComboBox<ScopeChoice> scope;

  @FXML
  private VBox passwordPage;

  @FXML
  private Label passwordIntro;

  @FXML
  private PasswordField password;

  @FXML
  private PasswordField passwordConfirm;

  @FXML
  private ToggleGroup storage;

  @FXML
  private RadioButton vaultChoice;

  @FXML
  private RadioButton keyringChoice;

  @FXML
  private Label vaultHint;

  @FXML
  private Label keyringHint;

  @FXML
  private VBox finishPage;

  @FXML
  private GridPane summary;

  @FXML
  private VBox defaultsList;

  // Explicit no-arg constructor: the controller is instantiated reflectively by the
  // FXML loader.
  public TaskWizardController() {}

  private AppContext context;
  private LogController logs;

  /// The steps of the current operation and the index of the current one.
  private final List<Step> steps = new ArrayList<>();
  private int stepIndex;

  // The draft state: the plain values (never the controls) are read by the
  // operations thread when the finished task is created
  private Operation operation;
  private String source = "";
  private String destination = "";
  private String enteredPassword = "";
  private String enteredConfirm = "";
  private boolean keyring;
  private String scopeTag = "";

  /// Which of the two locations the shared location page currently shows.
  private Step locationRole;

  /// Whether the location page is the one on screen - its entry drives the state
  /// (and follows the model) only then.
  private boolean locationShowing;

  // The guards against the listener feedback while the controls are populated
  // programmatically
  private boolean updatingLocation;
  private boolean updatingScope;

  /// The shell's follower notified on every page change (the buttons follow the step).
  private Runnable stepListener;

  /// The model change follower: the on-the-spot volume creation registers the new
  /// volume on the operations thread.
  private final Runnable modelListener = this::onModelChanged;

  // The static display wiring (the context rides init())
  @FXML
  private void initialize() {
    ToggleGroup group = new ToggleGroup();
    for (Operation info : OPERATIONS) {
      RadioButton radio = new RadioButton(info.title() + " — " + info.summary());
      radio.setToggleGroup(group);
      radio.setUserData(info);
      radio.setStyle("-fx-text-fill: #222222;");
      radio.setMaxWidth(Double.MAX_VALUE);
      operationChoices.getChildren().add(radio);
    }
    group.selectedToggleProperty().addListener((observable, was, now) -> {
      if (now != null) selectOperation((Operation) now.getUserData());
    });

    Icons.equip(browseLocation, Icons.Symbol.BROWSE);
    locationEntry.textProperty().addListener((observable, was, now) -> locationChanged());
    password.textProperty().addListener((observable, was, now) -> {
      enteredPassword = now;
      stateChanged();
    });
    passwordConfirm.textProperty().addListener((observable, was, now) -> {
      enteredConfirm = now;
      stateChanged();
    });
    // The grayed-out choice (no usable OS keyring on the host) never comes back as a request
    storage.selectedToggleProperty().addListener((observable, was, now) -> keyring = now == keyringChoice && !keyringChoice.isDisable());
    scope.valueProperty().addListener((observable, was, now) -> {
      if (!updatingScope) {
        scopeTag = now == null ? "" : ((ScopeChoice) now).tag();
        stateChanged();
      }
    });

    // The keyring storage is offered (and honored) only when the OS keyring is usable
    // on this host - otherwise it is grayed out and the volume stays the only choice
    // (the tooltips are the security dialog's ones: the precise wording stays there)
    boolean keyringUsable = KeyringVault.INSTANCE.available();
    keyringChoice.setDisable(!keyringUsable);
    Tooltip.install(keyringChoice, new Tooltip(keyringUsable
      ? EncryptionDialogController.KEYRING_HINT : EncryptionDialogController.KEYRING_UNAVAILABLE_HINT));
    Tooltip.install(vaultChoice, new Tooltip(EncryptionDialogController.VAULT_HINT));
  }

  /// Inject the context (called by the factory before the dialog shows).
  void init(AppContext context, LogController logs) {
    this.context = context;
    this.logs = logs;
    context.onModelChanged(modelListener);
    rebuildSteps();
    showPage();
  }

  /// The wizard root for the dialog shell content.
  public BorderPane pane() {
    return root;
  }

  /// Register the shell's page/entry change follower.
  void onStepChanged(Runnable listener) {
    stepListener = listener;
  }

  /// Refresh the shell buttons after a page change or an entry edit.
  private void stateChanged() {
    if (stepListener != null) stepListener.run();
  }

  /// The dialog is gone: the wizard stops following the model and releases the shell.
  void close() {
    context.removeModelChangedListener(modelListener);
    stepListener = null;
  }

  /// The titles of the current operation's steps in order.
  List<String> steps() {
    return steps.stream().map(this::stepTitle).toList();
  }

  /// The index of the current step.
  int stepIndex() {
    return stepIndex;
  }

  /// Select the operation by name - the programmatic form of clicking its radio button.
  void selectOperation(String name) {
    for (Node node : operationChoices.getChildren()) {
      if (node instanceof RadioButton radio && name.equals(((Operation) radio.getUserData()).name())) {
        radio.setSelected(true);
        return;
      }
    }
    throw new BitferryError("Unknown operation " + name);
  }

  /// The readback of what the pages tell the user (the location page's title,
  /// lead-in and notes, the offers it makes, the password page's lead-in).
  String locationTitle() {
    return locationTitle.getText();
  }

  String locationIntro() {
    return locationIntro.getText();
  }

  String locationNote() {
    return locationNote.getText();
  }

  boolean offersVolume() {
    return volumeOffer.isVisible();
  }

  String repositoryNote() {
    return repositoryNote.getText();
  }

  boolean offersScope() {
    return scopeBox.isVisible();
  }

  String passwordIntro() {
    return passwordIntro.getText();
  }

  boolean isFirst() {
    return stepIndex == 0;
  }

  boolean isLast() {
    return stepIndex == steps.size() - 1;
  }

  /// Whether the current page is complete enough for Next. This is the quiet,
  /// non-reporting counterpart of next() used to keep the button state current.
  boolean canAdvance() {
    try {
      validate(steps.get(stepIndex));
      return true;
    } catch (BitferryError e) {
      return false;
    }
  }

  /// Advance to the next step validating the current one first.
  void next() {
    if (isLast()) return;
    validate(steps.get(stepIndex));
    stepIndex++;
    showPage();
  }

  /// Return to the previous step (the typed entries stay).
  void back() {
    if (isFirst()) return;
    stepIndex--;
    showPage();
  }

  /// The pre-commit check of the Finish button: every step's entries, then the
  /// candidate task built and conformed the way the advanced form does it - the
  /// backend probes (a wrong repository password, an unusable location) surface
  /// here, before anything is written. Returns the conformed candidate.
  Task finish() {
    for (Step step : steps) validate(step);
    Task candidate = Dialogs.buildCandidateTask(context, this, null);
    candidate.conform();
    return candidate;
  }

  // ---------------------------------------------------------------- TaskDraft

  /// The operation defaults for everything the wizard never asks: no filters, the
  /// default execution options, no crypt encryption, no repository wipe, the mass-run
  /// participation, the newest snapshot and the default repository service.
  @Override
  public String type() {
    return operation == null ? "" : operation.name();
  }

  @Override
  public String source() {
    return specifier(source);
  }

  @Override
  public String destination() {
    return specifier(destination);
  }

  @Override
  public String include() {
    return "";
  }

  @Override
  public String exclude() {
    return "";
  }

  @Override
  public String execute() {
    // Null selects the operation's default profile - what the CLI passes with --execute omitted
    return null;
  }

  @Override
  public String encryption() {
    return null;
  }

  @Override
  public String profile() {
    return "";
  }

  @Override
  public String password() {
    return enteredPassword;
  }

  @Override
  public String salt() {
    return "";
  }

  @Override
  public boolean keyring() {
    return keyring;
  }

  @Override
  public Boolean format() {
    // Never set: the wizard must not be able to wipe an existing repository
    return null;
  }

  @Override
  public boolean manual() {
    return false;
  }

  @Override
  public String snapshotId() {
    return Restore.DEFAULT_SNAPSHOT;
  }

  @Override
  public String snapshotScope() {
    return scopeTag;
  }

  @Override
  public ServiceSettings serviceSettings() {
    return ServiceSettings.DEFAULTS;
  }

  // ---------------------------------------------------------------- the pages

  /// Whether the current operation is the specified one.
  private boolean is(String name) {
    return operation != null && operation.name().equals(name);
  }

  /// Whether the current operation runs on the restic backend (the password step rides it).
  private boolean restic() {
    return is(Backup.OPERATION) || is(Restore.OPERATION);
  }

  /// The step list entry: the repository ends of the restic operations are titled so.
  private String stepTitle(Step step) {
    return switch (step) {
      case OPERATION -> "Operation";
      case SOURCE -> is(Restore.OPERATION) ? "Repository" : "Source";
      case DESTINATION -> is(Backup.OPERATION) ? "Repository" : "Destination";
      case PASSWORD -> "Password";
      case FINISH -> "Finish";
    };
  }

  /// The title and the lead-in of a location page for the current operation.
  private LocationTexts locationTexts(Step role) {
    boolean sourceEnd = role == Step.SOURCE;
    if (is(Backup.OPERATION)) {
      return sourceEnd
        ? new LocationTexts("Where are the files now?",
          "Pick the folder to back up. It must be a Bitferry volume: the task and its password are stored in it.")
        : new LocationTexts("Where should the backups be stored?",
          "A backup repository is a folder that stores the backups in deduplicated, compressed and encrypted form. "
          + "It can be on another disk, a network share or cloud storage. An empty folder becomes a new "
          + "repository when the task is created; a folder that already holds a repository is shared with the "
          + "tasks that use it.");
    }
    if (is(Restore.OPERATION)) {
      return sourceEnd
        ? new LocationTexts("Which repository holds the backup?",
          "Pick the folder that holds the backup repository. It can be on any disk, a network share or cloud storage.")
        : new LocationTexts("Where should the files be put back?",
          "Pick the folder that receives the files. It must be a Bitferry volume: the task and the repository "
          + "password are stored in it.");
    }
    return sourceEnd
      ? new LocationTexts("Where are the files now?",
        "Pick the folder that holds the files to copy. At least one of the two locations must be a Bitferry "
        + "volume, because the task is stored in it.")
      : new LocationTexts("Where should the files go?",
        "Pick the folder that receives the files. At least one of the two locations must be a Bitferry volume, "
        + "because the task is stored in it.");
  }

  /// The operations come with a different number of steps: the list is rebuilt from
  /// the current one (the operation is only ever changed on the first page).
  private void rebuildSteps() {
    steps.clear();
    steps.add(Step.OPERATION);
    steps.add(Step.SOURCE);
    steps.add(Step.DESTINATION);
    if (restic()) steps.add(Step.PASSWORD);
    steps.add(Step.FINISH);
  }

  /// The step list on the left: the current step bold and accented, the rest dark.
  private void renderSteps() {
    stepsBox.getChildren().remove(1, stepsBox.getChildren().size());
    for (int i = 0; i < steps.size(); i++) {
      Label label = new Label((i + 1) + "  " + stepTitle(steps.get(i)));
      label.setMaxWidth(Double.MAX_VALUE);
      label.setStyle((i == stepIndex ? "-fx-font-weight: bold; -fx-text-fill: #00838f;" : "-fx-text-fill: #222222;")
        + " -fx-padding: 2 0 2 0;");
      stepsBox.getChildren().add(label);
    }
  }

  private void showPage() {
    locationShowing = false;
    switch (steps.get(stepIndex)) {
      case OPERATION -> pages.setContent(operationPage);
      case SOURCE -> showLocationPage(Step.SOURCE);
      case DESTINATION -> showLocationPage(Step.DESTINATION);
      case PASSWORD -> showPasswordPage();
      case FINISH -> showFinishPage();
    }
    renderSteps();
    if (stepListener != null) stepListener.run();
  }

  private void selectOperation(Operation choice) {
    if (operation == choice) return;
    // The repository password belongs to the operation it was typed for: the other
    // restic operation likely targets another repository, the rclone ones carry none
    boolean keepsPassword = !restic() && !isRestic(choice);
    operation = choice;
    operationDetails.setText(choice.details());
    if (!keepsPassword) {
      password.setText("");
      passwordConfirm.setText("");
    }
    rebuildSteps();
    renderSteps();
    stateChanged();
  }

  private static boolean isRestic(Operation choice) {
    return Backup.OPERATION.equals(choice.name()) || Restore.OPERATION.equals(choice.name());
  }

  // ---------------------------------------------------------------- location page

  /// Show the location page for the specified role loaded with the location typed
  /// for it earlier (the page is shared by the two roles).
  private void showLocationPage(Step role) {
    locationRole = role;
    locationShowing = true;
    updatingLocation = true;
    try {
      locationEntry.setText(role == Step.SOURCE ? source : destination);
    } finally {
      updatingLocation = false;
    }
    LocationTexts texts = locationTexts(role);
    locationTitle.setText(texts.title());
    locationIntro.setText(texts.intro());
    refreshLocationPage();
    pages.setContent(locationPage);
  }

  private void locationChanged() {
    if (updatingLocation || !locationShowing) return;
    if (locationRole == Step.SOURCE) source = locationEntry.getText();
    else destination = locationEntry.getText();
    refreshLocationPage();
    stateChanged();
  }

  /// Describe the typed location under the entry and show what applies to it: the
  /// offer to make a plain folder a Bitferry volume when the task needs one there,
  /// the note on an existing backup repository, and the snapshot scope choice when
  /// several backup tasks serve the restore repository.
  private void refreshLocationPage() {
    boolean sourceEnd = locationRole == Step.SOURCE;
    Endpoint endpoint = resolve(locationEntry.getText());
    boolean volume = endpoint instanceof VolumeEndpoint;
    String typed = locationEntry.getText().trim();
    boolean recognized = endpoint != null;
    locationNote.setText(!recognized
      ? (typed.isEmpty() ? "" : "This location is not recognized - pick a folder with Browse.")
      : describe(endpoint));
    locationNote.setStyle(recognized ? "-fx-text-fill: #222222;" : "-fx-text-fill: #c62828;");

    // The volume is mandatory at the unencrypted end of the restic tasks (the task
    // and its password live there); the rclone tasks need one at either end
    boolean mandatory = (sourceEnd && is(Backup.OPERATION)) || (!sourceEnd && is(Restore.OPERATION));
    boolean eitherEnd = !sourceEnd && !restic() && !volume && !(resolve(source) instanceof VolumeEndpoint);
    boolean offer = endpoint instanceof LocalEndpoint && (mandatory || eitherEnd);
    show(volumeOffer, offer);
    if (offer) {
      volumeWarning.setText(sourceEnd
        ? "This folder is not a Bitferry volume yet. A backup keeps its task and its password in the source volume."
        : is(Restore.OPERATION)
          ? "This folder is not a Bitferry volume yet. A restore keeps its task and the repository password in the destination volume."
          : "Neither location is a Bitferry volume yet. The task is stored in one of them, so at least one must be a volume.");
    }
    show(volumeExplanation, sourceEnd || offer);

    // The repository notes of the restic operations
    boolean existingRepository = !sourceEnd && is(Backup.OPERATION) && endpoint != null && Restic.isRepository(endpoint);
    repositoryNote.setText(existingRepository
      ? "This folder already holds a backup repository. The new task will add its snapshots to it."
      : "");
    show(repositoryNote, existingRepository);
    refreshScope(endpoint);
  }

  /// The snapshot scope choice of the restore repository: offered when several live
  /// backup tasks serve it (the single-task case derives itself, the empty repository
  /// falls back to the newest snapshot found).
  private void refreshScope(Endpoint endpoint) {
    List<String> candidates = locationRole == Step.SOURCE && is(Restore.OPERATION) && endpoint != null
      ? Restore.scopeCandidates(context.manager(), endpoint)
      : List.of();
    if (candidates.size() > 1) {
      show(scopeBox, true);
      List<ScopeChoice> choices = candidates.stream().map(this::scopeChoice).toList();
      if (!choices.equals(scope.getItems())) {
        // Another repository: the earlier choice does not apply to its backup tasks
        updatingScope = true;
        try {
          scope.getItems().setAll(choices);
          scope.getSelectionModel().clearSelection();
        } finally {
          updatingScope = false;
        }
      }
      // The state follows the combo box (the listener skips the programmatic changes above)
      ScopeChoice selected = scope.getSelectionModel().getSelectedItem();
      scopeTag = selected == null ? "" : selected.tag();
      return;
    }
    show(scopeBox, false);
    scopeTag = "";
    if (candidates.size() == 1) {
      repositoryNote.setText("Snapshots of backup task " + candidates.getFirst() + " will be restored.");
      show(repositoryNote, true);
    }
  }

  private ScopeChoice scopeChoice(String tag) {
    String backedUp;
    try {
      backedUp = context.manager().tasks().get(tag).source().processOpts();
    } catch (RuntimeException e) {
      backedUp = context.manager().tasks().get(tag).source().describe();
    }
    return new ScopeChoice(tag, tag + "  —  " + backedUp);
  }

  @FXML
  private void onBrowseLocation() {
    // The smart pick of the task form: the engine picks the specifier (the volume-relative form inside the volumes)
    File chosen = TaskFormController.pickDirectory(locationEntry, new File(System.getProperty("user.home")), "Select the folder");
    if (chosen != null) locationEntry.setText(TaskFormController.endpointSpecifier(context.manager(), chosen.toPath()));
  }

  @FXML
  private void onMakeVolume() {
    // The offer shows for a plain folder only, so the typed location names one; the
    // creation itself (with its own confirmations) is the Volumes tab routine
    if (resolve(locationEntry.getText()) instanceof LocalEndpoint local) {
      Dialogs.createVolume(context, logs, local.root());
    }
  }

  /// The on-the-spot volume creation registers the new volume and fires the model
  /// change on the operations thread: the typed location may have become a volume
  /// (its explicit local: form is then re-attached to the volume) - refresh the page.
  private void onModelChanged() {
    Platform.runLater(() -> {
      if (!locationShowing) return;
      String typed = locationEntry.getText().trim();
      if (typed.startsWith("local:")) {
        try {
          Path folder = Path.of(typed.substring("local:".length()));
          // Raises while the folder is still outside every volume
          context.manager().endpoint(folder);
          updatingLocation = true;
          try {
            locationEntry.setText(TaskFormController.endpointSpecifier(context.manager(), folder));
          } finally {
            updatingLocation = false;
          }
        } catch (RuntimeException ignored) {
          // Not a volume (yet): the page keeps its offer
        }
      }
      if (locationRole == Step.SOURCE) source = locationEntry.getText();
      else destination = locationEntry.getText();
      refreshLocationPage();
      stateChanged();
    });
  }

  /// The endpoint the typed location names, or null when it names none: the engine's
  /// specifier forms first, then a typed absolute path taken as the explicit local
  /// folder (the form the engine accepts outside the volumes). Malformed paths are
  /// ordinary incomplete input, not exceptional UI events.
  private Endpoint resolve(String raw) {
    String text = raw == null ? "" : raw.trim();
    if (text.isEmpty() || context == null) return null;
    try {
      return Endpoints.parse(context.manager(), text);
    } catch (BitferryError | InvalidPathException e) {
      if (!isAbsolutePath(text)) return null;
      try {
        return new LocalEndpoint(Path.of(text));
      } catch (InvalidPathException ignored) {
        return null;
      }
    }
  }

  private static boolean isAbsolutePath(String text) {
    return text.startsWith("/") || text.startsWith("\\\\") || text.matches("^[a-zA-Z]:[/\\\\].*");
  }

  /// The stored location in the form the engine accepts: the typed text as is, except
  /// a typed absolute path outside the volumes (the engine takes that folder in the
  /// explicit local: form only).
  private String specifier(String raw) {
    String text = raw == null ? "" : raw.trim();
    if (text.isEmpty()) return text;
    try {
      Endpoints.parse(context.manager(), text);
    } catch (BitferryError | InvalidPathException e) {
      if (!isAbsolutePath(text)) return text;
      try {
        return "local:" + Bitferry.canonicalize(Path.of(text));
      } catch (InvalidPathException ignored) {
        return text;
      }
    }
    return text;
  }

  /// The plain-language description of a location ("Inside volume 71410d3d (D:\data),
  /// folder: backup" / "A plain folder, not a Bitferry volume").
  private String describe(Endpoint endpoint) {
    if (endpoint == null) return "not picked yet";
    if (endpoint instanceof VolumeEndpoint ve) {
      Volume volume = context.manager().volumes().get(ve.vtag());
      String root = volume == null ? "" : " (" + volume.root() + ")";
      String folder = ve.path() == null || ve.path().isEmpty() || ".".equals(ve.path()) ? "" : ", folder: " + ve.path();
      return "Inside volume " + ve.vtag() + root + folder;
    }
    if (endpoint instanceof LocalEndpoint local) {
      return "A plain folder, not a Bitferry volume: " + local.root();
    }
    return endpoint.describe();
  }

  private static void show(Node node, boolean visible) {
    node.setVisible(visible);
    node.setManaged(visible);
  }

  // ---------------------------------------------------------------- password page

  private void showPasswordPage() {
    boolean existing = is(Backup.OPERATION) && Restic.isRepository(resolve(destination));
    passwordIntro.setText(is(Restore.OPERATION)
      ? "Enter the password of the repository. It is needed every time files are restored from it."
      : existing
        ? "Enter the password of the existing repository. The new task will add its snapshots to it."
        : "Choose the repository password. It encrypts everything in the repository. It cannot be recovered: "
          + "if it is lost, the backups are lost with it.");
    // The password vault rides the volume of the unencrypted end: the source of a backup, the destination of a restore
    String end = is(Backup.OPERATION) ? "source" : "destination";
    vaultHint.setText("Stored inside the " + end + " volume, disguised but not encrypted, so it travels with the disk: "
      + "the task works on any computer the disk is plugged into.");
    keyringHint.setText(KeyringVault.INSTANCE.available()
      ? "Stored in this computer's password manager (Windows Credential Manager, macOS Keychain, GNOME Keyring). "
        + "It stays on this computer and does not travel with the disk."
      : "No password manager is usable on this computer, so the volume is used instead.");
    pages.setContent(passwordPage);
  }

  // ---------------------------------------------------------------- finish page

  /// The summary of the task about to be created and the standard settings it comes out with.
  private void showFinishPage() {
    summary.getChildren().clear();
    addSummary("Operation:", operation.title() + " — " + operation.summary());
    String from = describe(resolve(source));
    String to = describe(resolve(destination));
    if (is(Backup.OPERATION)) {
      addSummary("Backups made from:", from);
      addSummary("Backups kept in:", to);
    } else if (is(Restore.OPERATION)) {
      addSummary("Files restored from:", from);
      addSummary("Files put back to:", to);
      addSummary("Snapshots of:", scopeTag.isEmpty() ? "the newest snapshot found in the repository" : "backup task " + scopeTag);
    } else {
      addSummary("From:", from);
      addSummary("To:", to);
    }
    if (restic()) addSummary("Password kept:", keyring ? "on this computer" : "on the Bitferry volume");

    defaultsList.getChildren().clear();
    addDefault("The task takes part in the Execute run of all tasks.");
    if (is(Backup.OPERATION)) {
      addDefault("The repository is checked, old snapshots removed and the repository compacted after 7 days or "
        + "after 5 backups, whichever comes first.");
      addDefault("Snapshots are kept: one per hour for the last day, one per day for the last week, one per week for "
        + "the last month, one per month for the last year, and one per year beyond that.");
    } else if (is(Restore.OPERATION)) {
      addDefault("The newest snapshot is restored.");
    } else {
      addDefault("Files are copied without encryption, using the standard options.");
    }
    pages.setContent(finishPage);
  }

  private void addSummary(String label, String value) {
    Label name = new Label(label);
    name.setStyle("-fx-text-fill: #222222; -fx-font-weight: bold;");
    Label text = new Label(value);
    text.setWrapText(true);
    text.setMaxWidth(Double.MAX_VALUE);
    text.setStyle("-fx-text-fill: #222222;");
    summary.add(name, 0, summary.getRowCount());
    summary.add(text, 1, summary.getRowCount() - 1);
  }

  private void addDefault(String text) {
    Label label = new Label("•  " + text);
    label.setWrapText(true);
    label.setMaxWidth(Double.MAX_VALUE);
    label.setStyle("-fx-text-fill: #222222;");
    defaultsList.getChildren().add(label);
  }

  // ---------------------------------------------------------------- validation

  /// Validate the entries of the specified step: the plain-state checks (the backend
  /// conformance runs at the finish); raises [BitferryError] naming what is missing.
  private void validate(Step step) {
    switch (step) {
      case OPERATION -> {
        if (operation == null) throw new BitferryError("Choose what the task should do");
      }
      case SOURCE -> validateLocation(Step.SOURCE);
      case DESTINATION -> validateLocation(Step.DESTINATION);
      case PASSWORD -> {
        if (enteredPassword.isEmpty()) throw new BitferryError("Enter the repository password");
        if (!enteredPassword.equals(enteredConfirm)) throw new BitferryError("The passwords do not match");
      }
      case FINISH -> {
        // The summary page holds no entry of its own
      }
    }
  }

  private void validateLocation(Step role) {
    boolean sourceEnd = role == Step.SOURCE;
    String typed = sourceEnd ? source : destination;
    Endpoint endpoint = resolve(typed);
    if (endpoint == null) {
      throw new BitferryError(typed.isBlank()
        ? "Pick the " + (sourceEnd ? (is(Restore.OPERATION) ? "repository" : "source") : "destination") + " folder first"
        : "This location is not recognized - pick a folder with Browse.");
    }
    boolean volume = endpoint instanceof VolumeEndpoint;
    // The core keeps the task (and the restic password) in the volume of the unencrypted end
    if (sourceEnd && is(Backup.OPERATION) && !volume) {
      throw new BitferryError("A backup keeps its task and its password in the source volume - pick a folder inside a "
        + "Bitferry volume, or make this folder one");
    }
    if (!sourceEnd && is(Restore.OPERATION) && !volume) {
      throw new BitferryError("A restore keeps its task and the repository password in the destination volume - pick a "
        + "folder inside a Bitferry volume, or make this folder one");
    }
    // A task is stored in the volumes it refers to: the rclone tasks need one at either end
    if (!sourceEnd && !restic() && !volume && !(resolve(source) instanceof VolumeEndpoint)) {
      throw new BitferryError("The task is stored in a Bitferry volume - at least one of the two locations must be one");
    }
    // The restore scope of an ambiguously served repository is the user's choice (the core refuses to guess)
    if (sourceEnd && is(Restore.OPERATION) && scopeTag.isEmpty() && Restore.scopeCandidates(context.manager(), endpoint).size() > 1) {
      throw new BitferryError("Choose which backup's snapshots should be restored");
    }
  }

  /// Load the FXML-backed wizard injecting the context (called by the facade before
  /// the dialog shows).
  static TaskWizardController load(AppContext context, LogController logs) {
    try {
      FXMLLoader loader = new FXMLLoader(TaskWizardController.class.getResource("/org/bitferry/gui/task_wizard.fxml"));
      loader.load();
      TaskWizardController controller = loader.getController();
      controller.init(context, logs);
      return controller;
    } catch (IOException e) {
      throw new BitferryError("Task wizard form loading failure", e);
    }
  }
}
