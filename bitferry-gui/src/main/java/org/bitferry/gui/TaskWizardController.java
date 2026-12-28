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
import javafx.animation.Animation;
import javafx.animation.PauseTransition;
import javafx.util.Duration;

/// The task creation wizard controller (task_wizard.fxml): the guided way to a new
/// task for the users the advanced form does not serve - one page per entity to set
/// (the goal, the two locations, the password with its storage), every page
/// explaining its entity and describing the chosen value. The first page offers what
/// the user wants done (a backup, a one-way or a two-way sync, a restore), each goal
/// standing for one task operation; the other operations stay in the advanced form.
/// The sync goals optionally encrypt the files they write: the checkbox of the first
/// page adds the password step. Everything the wizard never asks about comes out at
/// the operation default through [TaskDraft] (the same task the CLI creates with the
/// options omitted), so the task is built and committed by the pipeline the advanced
/// form uses. The dialog shell (the buttons, the step advance, the finish filter)
/// lives in [TaskWizard].
public final class TaskWizardController implements TaskDraft {

  /// The wizard steps in the traversal order; the encryption one rides the rclone
  /// sync goals, and the password one rides the restic family and the encrypted syncs.
  enum Step { OPERATION, ENCRYPTION, SOURCE, DESTINATION, PASSWORD, MASS_RUN, FINISH }

  /// One goal offered on the first page: the operation creating it (the name the
  /// engine, the task list and the advanced form use), the display title, the one-line
  /// summary beside it and the explanatory details.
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

  /// The goals in the offered order, one operation each: the one-way sync replicates
  /// (an exact copy, the deletions included), the two-way one equalizes. The copy and
  /// update operations stay in the advanced form and the CLI - a task made here can be
  /// switched to them with Modify.
  private static final List<Operation> OPERATIONS = List.of(
    new Operation(Backup.OPERATION, "Backup", "keep point-in-time snapshots",
      "The source is stored in a backup repository: deduplicated, compressed and encrypted, with every "
      + "snapshot restorable on its own. The repository is not browsable like a normal folder; use Restore "
      + "to get files back."),
    new Operation(Restore.OPERATION, "Restore", "bring files back from a backup",
      "Files are taken from a backup repository and written to the destination. By default the newest "
      + "snapshot is restored."),
    new Operation(Replicate.OPERATION, "One-way sync", "make the destination an exact copy of the source",
      "New and changed files are copied from the source to the destination, and files that are not in the "
      + "source are deleted from the destination. Use it to keep an up-to-date copy of a folder on another disk."),
    new Operation(Equalize.OPERATION, "Two-way sync", "carry changes both ways between two folders",
      "New and changed files are copied across so both directories hold the same files, whichever of them "
      + "was changed. From the second run on, a file deleted on one side is deleted on the other as well. "
      + "A file changed on both sides between two runs is kept in both versions, with .conflict1 and "
      + ".conflict2 added to their names.")
  );

  /// The engine's explicit local: specifier prefix (see [Endpoints]).
  private static final String LOCAL = "local:";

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
  private VBox encryptionPage;

  @FXML
  private ToggleGroup encryptionMode;

  @FXML
  private RadioButton cryptNoneChoice;

  @FXML
  private RadioButton cryptEncryptChoice;

  @FXML
  private RadioButton cryptDecryptChoice;

  @FXML
  private Label encryptHint;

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
  private Button chainLocation;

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
  private Label deletionNote;

  @FXML
  private Label emptySourceNote;

  @FXML
  private VBox scopeBox;

  @FXML
  private ComboBox<ScopeChoice> scope;

  @FXML
  private VBox passwordPage;

  @FXML
  private Label passwordTitle;

  @FXML
  private Label passwordIntro;

  @FXML
  private PasswordField password;

  @FXML
  private PasswordField passwordConfirm;

  @FXML
  private Label saltLabel;

  @FXML
  private PasswordField salt;

  @FXML
  private Label saltConfirmLabel;

  @FXML
  private PasswordField saltConfirm;

  @FXML
  private Label saltHint;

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
  private VBox massRunPage;

  @FXML
  private ToggleGroup massRunMode;

  @FXML
  private RadioButton massRunIncludeChoice;

  @FXML
  private RadioButton massRunManualChoice;

  @FXML
  private Label massRunHint;

  @FXML
  private VBox finishPage;

  @FXML
  private GridPane summary;

  @FXML
  private VBox defaultsList;

  @FXML
  private Label modifyHint;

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
  private String enteredSalt = "";
  private String enteredSaltConfirm = "";
  private boolean keyring;
  private boolean manual;
  private String scopeTag = "";

  /// The sync encryption mode selected on the first page (null for none, "encrypt", or "decrypt").
  private String cryptMode;

  /// Which of the two locations the shared location page currently shows.
  private Step locationRole;

  /// Whether the location page is the one on screen - its entry drives the state
  /// (and follows the model) only then.
  private boolean locationShowing;

  // The guards against the listener feedback while the controls are populated
  // programmatically
  private boolean updatingLocation;
  private final PauseTransition locationDelay =
    new PauseTransition(Duration.millis(300));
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
      radio.setMaxWidth(Double.MAX_VALUE);
      operationChoices.getChildren().add(radio);
    }
    group.selectedToggleProperty().addListener((observable, was, now) -> {
      if (now != null) selectOperation((Operation) now.getUserData());
    });

    Icons.equip(browseLocation, Icons.Symbol.BROWSE);
    Icons.equip(chainLocation, Icons.Symbol.LINK);
    locationDelay.setOnFinished(event -> {
      refreshLocationPage();
      stateChanged();
    });
    locationEntry.textProperty().addListener((observable, was, now) -> locationChanged());
    password.textProperty().addListener((observable, was, now) -> {
      enteredPassword = now;
      stateChanged();
    });
    passwordConfirm.textProperty().addListener((observable, was, now) -> {
      enteredConfirm = now;
      stateChanged();
    });
    salt.textProperty().addListener((observable, was, now) -> {
      enteredSalt = now;
      stateChanged();
    });
    saltConfirm.textProperty().addListener((observable, was, now) -> {
      enteredSaltConfirm = now;
      stateChanged();
    });
    // The grayed-out choice (no usable OS keyring on the host) never comes back as a request
    storage.selectedToggleProperty().addListener((observable, was, now) -> keyring = now == keyringChoice && !keyringChoice.isDisable());
    massRunMode.selectedToggleProperty().addListener((observable, was, now) -> {
      manual = now == massRunManualChoice;
      massRunHint.setText(massRunHint(manual));
      stateChanged();
    });
    massRunHint.setText(massRunHint(false));
    scope.valueProperty().addListener((observable, was, now) -> {
      if (!updatingScope) {
        scopeTag = now == null ? "" : ((ScopeChoice) now).tag();
        stateChanged();
      }
    });
    // The encryption rides a dedicated page for the sync goals: encrypt or decrypt
    // adds the password step to the flow.
    encryptionMode.selectedToggleProperty().addListener((observable, was, now) -> {
      cryptMode = now == cryptEncryptChoice ? "encrypt" : now == cryptDecryptChoice ? "decrypt" : null;
      if (operation != null && !isRestic(operation)) {
        encryptHint.setText(encryptionHint(operation, cryptMode));
      }
      rebuildSteps();
      renderSteps();
      stateChanged();
    });

    // The keyring storage is offered (and honored) only when the OS keyring is usable
    // on this host - otherwise it is grayed out and the volume stays the only choice
    // (the tooltips are the security dialog's ones: the precise wording stays there)
    boolean keyringUsable = KeyringVault.INSTANCE.available();
    keyringChoice.setDisable(!keyringUsable);
    Tooltip.install(keyringChoice, new Tooltip(keyringUsable
      ? EncryptionDialogController.KEYRING_HINT : EncryptionDialogController.KEYRING_UNAVAILABLE_HINT));
    Tooltip.install(vaultChoice, new Tooltip(EncryptionDialogController.VAULT_HINT));
    pages.sceneProperty().addListener((obs, was, now) -> {
      if (now != null) fitPageHeight();
    });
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
    locationDelay.stop();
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

  /// Whether the location page warns that the one-way sync will delete files at the
  /// location shown.
  boolean warnsAboutDeletion() {
    return deletionNote.isVisible();
  }

  boolean offersScope() {
    return scopeBox.isVisible();
  }

  String passwordIntro() {
    return passwordIntro.getText();
  }

  /// The finish page's note on what can be changed later (it follows the operation).
  String modifyHint() {
    return modifyHint.getText();
  }

  /// Whether the current operation offers the encryption step (the sync goals only).
  boolean offersEncryption() {
    return steps.contains(Step.ENCRYPTION);
  }

  /// The readback of the hint beside the encryption checkbox.
  String encryptionHint() {
    return encryptHint.getText();
  }

  /// The readback of the password page title.
  String passwordTitle() {
    return passwordTitle.getText();
  }

  boolean isFirst() {
    return stepIndex == 0;
  }

  boolean isLast() {
    return stepIndex == steps.size() - 1;
  }

  boolean canAdvance() {
    return validationProblem() == null;
  }

  String validationProblem() {
    if (locationDelay.getStatus() == Animation.Status.RUNNING) return "Checking location…";
    try {
      validate(steps.get(stepIndex));
      return null;
    } catch (BitferryError e) {
      return e.getMessage();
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

  /// Validate every step's entries and build the candidate task without running backend
  /// conformance yet (the wizard shell runs [Task#conform] off the FX thread).
  Task prepareCandidate() {
    for (Step step : steps) validate(step);
    return Dialogs.buildCandidateTask(context, this, null);
  }

  /// Synchronous check for callers outside the dialog. The shell uses
  /// prepareCandidate and runs conformance on the operations thread.
  Task finish() {
    Task candidate = prepareCandidate();
    candidate.conform();
    return candidate;
  }

  // ---------------------------------------------------------------- TaskDraft

  /// The operation defaults for everything the wizard never asks: no filters, the
  /// default execution options, no repository wipe, the mass-run participation, the
  /// newest snapshot and the default repository service. The only two of its own are
  /// the encryption checkbox (no salt, the CLI's -e profile) and the password storage.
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
    return encryptedSync() ? cryptMode : null;
  }

  @Override
  public String profile() {
    // The CLI's -e/-d: the default crypt profile (the standard filename encryption)
    return encryptedSync() ? "@default" : "";
  }

  @Override
  public String password() {
    return enteredPassword;
  }

  @Override
  public String salt() {
    return encryptedSync() ? enteredSalt : "";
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
    return manual;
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

  /// Whether the sync goal encrypts the files it writes.
  private boolean encrypts() {
    return "encrypt".equals(cryptMode) && !restic();
  }

  /// Whether the sync goal decrypts an already-encrypted source.
  private boolean decrypts() {
    return "decrypt".equals(cryptMode) && !restic();
  }

  /// Whether the sync goal uses rclone crypt encryption (encrypt or decrypt).
  private boolean encryptedSync() {
    return cryptMode != null && !restic();
  }

  /// The step list entry: the repository ends of the restic operations are titled so,
  /// and the two-way sync names its directories (it has no source and destination).
  private String stepTitle(Step step) {
    return switch (step) {
      case OPERATION -> "Operation";
      case ENCRYPTION -> "Encryption";
      case SOURCE -> is(Restore.OPERATION) ? "Repository" : is(Equalize.OPERATION) ? "One directory" : "Source";
      case DESTINATION -> is(Backup.OPERATION) ? "Repository" : is(Equalize.OPERATION) ? "Another directory" : "Destination";
      case PASSWORD -> "Password";
      case MASS_RUN -> "Execute";
      case FINISH -> "Finish";
    };
  }

  /// The title and the lead-in of a location page for the current operation.
  private LocationTexts locationTexts(Step role) {
    boolean sourceEnd = role == Step.SOURCE;
    if (is(Backup.OPERATION)) {
      return sourceEnd
        ? new LocationTexts("Where are the files now?",
          "Select the folder to back up. It must be a Bitferry volume: the task and its password are stored in it.")
        : new LocationTexts("Where should the backups be stored?",
          "A backup repository is a folder that stores the backups in deduplicated, compressed and encrypted form. "
          + "It can be on another disk, a network share or cloud storage. An empty folder becomes a new "
          + "repository when the task is created; a folder that already holds a repository is shared with the "
          + "tasks that use it.");
    }
    if (is(Restore.OPERATION)) {
      return sourceEnd
        ? new LocationTexts("Which repository holds the backup?",
          "Select the folder that holds the backup repository. It can be on any disk, a network share or cloud storage.")
        : new LocationTexts("Where should the files be put back?",
          "Select the folder that receives the files. Files that are already there with the same names are replaced; "
          + "the other files are kept. It must be a Bitferry volume: the task and the repository password are stored in it.");
    }
    // An encrypted sync keeps its password in the volume of its source (the
    // unencrypted end) and stores the other end encrypted
    if (encrypts()) {
      if (is(Equalize.OPERATION)) {
        return sourceEnd
          ? new LocationTexts("Where is one of the directories?",
            "Select one of the two directories to keep in sync. The other one holds its files encrypted. This one must "
            + "be a Bitferry volume: the task and the encryption password are stored in it.")
          : new LocationTexts("Which is the other directory?",
            "Select the directory to keep in sync with the first one. Its files are stored encrypted, readable only with "
            + "the password. New and changed files are copied in both directions.");
      }
      return sourceEnd
        ? new LocationTexts("Where are the files now?",
          "Select the folder that holds the files to copy. It must be a Bitferry volume: the task and the encryption "
          + "password are stored in it.")
        : new LocationTexts("Where should the files go?",
          "Select the folder that receives the files. They are stored encrypted there, readable only with the password. "
          + "It is made an exact copy of the source, so files that are not in the source are deleted from it.");
    }
    // A decrypting sync reads an already-encrypted source (which must be a non-empty
    // Bitferry volume) and keeps its password in the volume of its destination
    if (decrypts()) {
      if (is(Equalize.OPERATION)) {
        return sourceEnd
          ? new LocationTexts("Where is one of the directories?",
            "Select the directory that already holds encrypted files. It must be a Bitferry volume (so an unplugged "
            + "disk makes the task stale instead of looking empty) and must already contain encrypted files.")
          : new LocationTexts("Which is the other directory?",
            "Select the unencrypted directory to keep in sync with the first one. It must be a Bitferry volume: "
            + "the task and the decryption password are stored in it.");
      }
      return sourceEnd
        ? new LocationTexts("Where are the encrypted files now?",
          "Select the folder that already holds the encrypted files to decrypt. It must be a Bitferry volume (so an "
          + "unplugged disk makes the task stale instead of looking empty) and must already contain encrypted files.")
        : new LocationTexts("Where should the decrypted files go?",
          "Select the folder that receives the decrypted files. It is made an exact copy of the source, so files that "
          + "are not in the source are deleted from it. It must be a Bitferry volume: the task and the decryption "
          + "password are stored in it.");
    }
    if (is(Equalize.OPERATION)) {
      return sourceEnd
        ? new LocationTexts("Where is one of the directories?",
          "Select one of the two directories to keep in sync. New and changed files are copied to the other one. "
          + "At least one of the two locations must be a Bitferry volume, because the task is stored in it.")
        : new LocationTexts("Which is the other directory?",
          "Select the directory to keep in sync with the first one. New and changed files are copied in both "
          + "directions. At least one of the two locations must be a Bitferry volume, because the task is stored in it.");
    }
    return sourceEnd
      ? new LocationTexts("Where are the files now?",
        "Select the folder that holds the files to copy. At least one of the two locations must be a Bitferry "
        + "volume, because the task is stored in it.")
      : new LocationTexts("Where should the files go?",
        "Select the folder that receives the files. It is made an exact copy of the source, so files that are not in "
        + "the source are deleted from it. At least one of the two locations must be a Bitferry volume, because "
        + "the task is stored in it.");
  }

  /// The operations come with a different number of steps: the list is rebuilt from
  /// the current one (the operation is only ever changed on the first page, and so is
  /// the encryption).
  private void rebuildSteps() {
    steps.clear();
    steps.add(Step.OPERATION);
    if (operation != null && !restic()) steps.add(Step.ENCRYPTION);
    steps.add(Step.SOURCE);
    steps.add(Step.DESTINATION);
    if (restic() || encryptedSync()) steps.add(Step.PASSWORD);
    steps.add(Step.MASS_RUN);
    steps.add(Step.FINISH);
  }

  /// The step list on the left: the current step bold and accented, the rest dark.
  private void renderSteps() {
    stepsBox.getChildren().remove(1, stepsBox.getChildren().size());
    for (int i = 0; i < steps.size(); i++) {
      Label label = new Label((i + 1) + "  " + stepTitle(steps.get(i)));
      label.setMaxWidth(Double.MAX_VALUE);
      label.setStyle(i == stepIndex ? "-fx-font-weight: bold; -fx-padding: 2 0 2 0;" : "-fx-padding: 2 0 2 0;");
      if (i == stepIndex) label.getStyleClass().add("text-accent");
      stepsBox.getChildren().add(label);
    }
  }

  private void showPage() {
    locationDelay.stop();
    locationShowing = false;
    switch (steps.get(stepIndex)) {
      case OPERATION -> pages.setContent(operationPage);
      case ENCRYPTION -> showEncryptionPage();
      case SOURCE -> showLocationPage(Step.SOURCE);
      case DESTINATION -> showLocationPage(Step.DESTINATION);
      case PASSWORD -> showPasswordPage();
      case MASS_RUN -> showMassRunPage();
      case FINISH -> showFinishPage();
    }
    renderSteps();
    fitPageHeight();
    if (stepListener != null) stepListener.run();
  }

  /// Fit the scroll pane height to the current page's preferred height (at least 400 px),
  /// resizing the dialog window so taller pages like Password + Salt show without a vertical scrollbar.
  private void fitPageHeight() {
    Node content = pages.getContent();
    if (!(content instanceof Region region)) return;
    Platform.runLater(() -> {
      double width = pages.getWidth() > 0 ? pages.getWidth() : pages.getPrefWidth();
      if (width <= 0) width = 480;
      region.applyCss();
      double target = Math.max(400, Math.ceil(region.prefHeight(width)) + 8);
      if (Math.abs(pages.getPrefHeight() - target) > 1.0) {
        pages.setPrefHeight(target);
        if (pages.getScene() != null && pages.getScene().getWindow() != null) {
          pages.getScene().getWindow().sizeToScene();
        }
      }
    });
  }

  private void selectOperation(Operation choice) {
    if (operation == choice) return;
    // The repository password belongs to the operation it was typed for: the other
    // restic operation likely targets another repository, the rclone ones carry none
    boolean keepsPassword = !restic() && !isRestic(choice);
    // A repository must never become a sync endpoint after changing goals.
    boolean keepsSource = !is(Restore.OPERATION) && !Restore.OPERATION.equals(choice.name());
    boolean keepsDestination = !restic() && !isRestic(choice);
    operation = choice;
    operationDetails.setText(choice.details());
    // The encryption step is offered for the sync goals only, and does not survive
    // the restic ones (their repository is encrypted by itself)
    boolean sync = !isRestic(choice);
    if (!sync) cryptNoneChoice.setSelected(true);
    encryptHint.setText(sync ? encryptionHint(choice, cryptMode) : "");
    if (!keepsPassword) {
      password.setText("");
      passwordConfirm.setText("");
      salt.setText("");
      saltConfirm.setText("");
    }
    if (!keepsSource) source = "";
    if (!keepsDestination) {
      destination = "";
      scopeTag = "";
      // The combo box keeps its selection across the rebuilds: drop it too, or the next
      // repository page would revive the choice
      updatingScope = true;
      try {
        scope.getSelectionModel().clearSelection();
      } finally {
        updatingScope = false;
      }
    }
    rebuildSteps();
    renderSteps();
    stateChanged();
  }

  private static boolean isRestic(Operation choice) {
    return Backup.OPERATION.equals(choice.name()) || Restore.OPERATION.equals(choice.name());
  }

  /// The hint beside the encryption radios: what it protects, and where the password
  /// is kept (the volume of the unencrypted end).
  private static String encryptionHint(Operation choice, String mode) {
    boolean twoWay = Equalize.OPERATION.equals(choice.name());
    if ("decrypt".equals(mode)) {
      return "The files in " + (twoWay ? "the first directory" : "the source") + " are already encrypted and are "
        + "decrypted as they are read. Both locations must be Bitferry volumes: the source must already hold "
        + "encrypted files, and the password is kept in " + (twoWay ? "the other directory's" : "the destination") + " volume.";
    }
    if ("encrypt".equals(mode)) {
      return "The files are stored encrypted in " + (twoWay ? "the other directory" : "the destination") + " - their contents "
        + "and their names - so they can be read only with the password. Use it for a portable disk that may get lost. "
        + "The password is kept in " + (twoWay ? "the volume of the first directory, so that one must be" : "the source volume, so the source must be")
        + " a Bitferry volume.";
    }
    return "Files are synced without encryption. Encrypting stores them encrypted at the destination; decrypting reads "
      + "an already-encrypted source.";
  }

  // ---------------------------------------------------------------- encryption page

  private void showEncryptionPage() {
    if (operation != null && !isRestic(operation)) {
      encryptHint.setText(encryptionHint(operation, cryptMode));
    }
    pages.setContent(encryptionPage);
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
    chainLocation.setDisable(context == null || context.manager().liveTasks().isEmpty());
    refreshLocationPage();
    pages.setContent(locationPage);
  }

  private void locationChanged() {
    if (updatingLocation || !locationShowing) return;
    if (locationRole == Step.SOURCE) source = locationEntry.getText();
    else destination = locationEntry.getText();
    locationDelay.stop();
    if (locationEntry.isFocused() && !locationEntry.getText().isBlank()) {
      // Coalesce typing before resolving real paths, listing files or probing
      // repositories. A folder selected with Browse can be checked immediately.
      locationDelay.playFromStart();
      show(volumeOffer, false);
      show(scopeBox, false);
      show(repositoryNote, false);
      show(deletionNote, false);
      show(emptySourceNote, false);
      locationNote.setText("");
      stateChanged();
      return;
    }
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
      ? (typed.isEmpty() ? "" : "This location is not recognized - select a folder with Browse.")
      : describe(endpoint));
    locationNote.getStyleClass().remove("danger");
    if (!recognized) locationNote.getStyleClass().add("danger");

    // The volume is mandatory at the unencrypted end of the restic tasks (the task
    // and its password live there), at the source of an encrypted sync (the crypt
    // password lives there for encrypt, and decrypt requires a volume to avoid empty-mount
    // wipes), and at the destination of a decrypting sync (its vault lives there);
    // the plain rclone tasks need one at either end
    boolean mandatory = (sourceEnd && (is(Backup.OPERATION) || encryptedSync()))
      || (!sourceEnd && (is(Restore.OPERATION) || decrypts()));
    boolean eitherEnd = !sourceEnd && !restic() && !encryptedSync() && !volume && !(resolve(source) instanceof VolumeEndpoint);
    boolean offer = endpoint instanceof LocalEndpoint && (mandatory || eitherEnd);
    show(volumeOffer, offer);
    if (offer) {
      volumeWarning.setText(sourceEnd
        ? is(Backup.OPERATION)
          ? "This folder is not a Bitferry volume yet. A backup keeps its task and its password in the source volume."
          : decrypts()
            ? "This folder is not a Bitferry volume yet. A decrypting sync requires the encrypted source to be a Bitferry volume so an absent disk makes the task stale instead of looking empty."
            : "This folder is not a Bitferry volume yet. An encrypted sync keeps its task and the encryption password in the source volume."
        : is(Restore.OPERATION)
          ? "This folder is not a Bitferry volume yet. A restore keeps its task and the repository password in the destination volume."
          : decrypts()
            ? "This folder is not a Bitferry volume yet. A decrypting sync keeps its task and the decryption password in the destination volume."
            : "Neither location is a Bitferry volume yet. The task is stored in one of them, so at least one must be a volume.");
    }
    show(volumeExplanation, sourceEnd || offer);

    // The repository notes of the restic operations
    boolean existingRepository = !sourceEnd && is(Backup.OPERATION) && endpoint != null && Restic.isRepository(endpoint);
    repositoryNote.setText(existingRepository
      ? "This folder already holds a backup repository. The new task will add its snapshots to it."
      : "");
    show(repositoryNote, existingRepository);
    // The one-way sync makes the destination an exact copy of the source: whatever is
    // already there and absent from the source goes away at the first run. An encrypted
    // sync can use what is already there only if the same password encrypted it (the
    // core probes it at the finish). Bitferry's own hidden files stay out of every
    // task, so a folder holding nothing else is not warned about.
    boolean oneWay = is(Replicate.OPERATION);
    boolean occupied = !sourceEnd && (oneWay || encrypts()) && endpoint != null && holdsUserData(endpoint);
    if (occupied && (oneWay || encrypts())) {
      deletionNote.setText(encrypts()
        ? "This folder already holds files. The task can use only those encrypted with the same password - empty the "
          + "folder otherwise." + (oneWay ? " Those that are not in the source will be deleted when the task runs." : "")
        : "This folder already holds files. Those that are not in the source will be deleted when the task runs.");
    }
    show(deletionNote, occupied && (oneWay || encrypts()));
    boolean emptyEncryptedSource = sourceEnd && decrypts() && endpoint != null && !holdsUserData(endpoint);
    emptySourceNote.setText(emptyEncryptedSource
      ? "This folder holds no encrypted files. Select a folder that already contains encrypted files so the password can be verified."
      : "");
    show(emptySourceNote, emptyEncryptedSource);
    refreshScope(endpoint);
    if (locationShowing) fitPageHeight();
  }

  /// The snapshot scope choice of the restore repository: offered when several live
  /// backup tasks serve it (the single-task case derives itself, the empty repository
  /// falls back to the newest snapshot found). The choice belongs to the repository
  /// page: the destination of the restore shows the same location page and must leave
  /// it alone - or the task could never be finished with it.
  private void refreshScope(Endpoint endpoint) {
    show(scopeBox, false);
    if (locationRole != Step.SOURCE || !is(Restore.OPERATION)) return;
    List<String> candidates = endpoint == null ? List.of() : Restore.scopeCandidates(context.manager(), endpoint);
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
  private void onChainLocation() {
    EndpointChain.Side targetSide = locationRole == Step.SOURCE ? EndpointChain.Side.SOURCE : EndpointChain.Side.DESTINATION;
    Dialogs.pickChainedEndpoint(context, locationEntry, null, targetSide, true).ifPresent(this::applyChainedEndpoint);
  }

  private void applyChainedEndpoint(EndpointChain.Resolved resolved) {
    locationEntry.setText(EndpointChain.specifier(resolved.endpoint()));
    EndpointChain.BorrowedSettings b = resolved.borrowed();
    if (b == null) return;
    if ("restic".equals(b.backend()) && restic()) {
      if (b.password() != null) {
        password.setText(b.password());
        passwordConfirm.setText(b.password());
      }
      if (b.keyring() && !keyringChoice.isDisable()) keyringChoice.setSelected(true);
      else vaultChoice.setSelected(true);
      if (is(Restore.OPERATION) && locationRole == Step.SOURCE && b.snapshotScope() != null) {
        scopeTag = b.snapshotScope();
        for (ScopeChoice item : scope.getItems()) {
          if (b.snapshotScope().equals(item.tag())) {
            updatingScope = true;
            try {
              scope.getSelectionModel().select(item);
            } finally {
              updatingScope = false;
            }
            break;
          }
        }
      }
    } else if ("rclone".equals(b.backend()) && !restic() && b.encryptionMode() != null) {
      if (cryptMode == null) {
        if ("encrypt".equals(b.encryptionMode())) cryptEncryptChoice.setSelected(true);
        else if ("decrypt".equals(b.encryptionMode())) cryptDecryptChoice.setSelected(true);
      }
      if (b.encryptionMode().equals(cryptMode)) {
        if (b.password() != null) {
          password.setText(b.password());
          passwordConfirm.setText(b.password());
        }
        String s = b.salt() != null ? b.salt() : "";
        salt.setText(s);
        saltConfirm.setText(s);
        if (b.keyring() && !keyringChoice.isDisable()) keyringChoice.setSelected(true);
        else vaultChoice.setSelected(true);
      }
    }
    refreshLocationPage();
    stateChanged();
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
  /// folder (the form the engine accepts outside the volumes). A path that is not
  /// absolute names no location: the engine would resolve it against the process
  /// working directory, binding the task to wherever the launcher happened to start.
  /// Malformed paths are ordinary incomplete input, not exceptional UI events.
  private Endpoint resolve(String raw) {
    String text = raw == null ? "" : raw.trim();
    if (text.isEmpty() || context == null || namesRelativePath(text)) return null;
    try {
      return Endpoints.parse(context.manager(), attached(text));
    } catch (BitferryError | InvalidPathException e) {
      if (!isAbsolutePath(text)) return null;
      try {
        return new LocalEndpoint(Path.of(text));
      } catch (InvalidPathException ignored) {
        return null;
      }
    }
  }

  /// Whether the typed location names a relative path: the engine resolves such a root
  /// against the process working directory, so it is no location of the user's. The
  /// volume-relative :tag:path form carries a path inside its volume only, and the
  /// malformed roots are left to the parser's own rejection.
  private static boolean namesRelativePath(String text) {
    String path = text;
    if (text.startsWith("::")) path = text.substring(2);
    else if (text.startsWith(":")) return false;
    else if (text.startsWith(LOCAL)) path = text.substring(LOCAL.length());
    try {
      return !Path.of(path).isAbsolute();
    } catch (InvalidPathException ignored) {
      return false;
    }
  }

  /// The typed location with the explicit local: path lying inside a registered volume
  /// attached to that volume: the wizard has no forced-local binding, so such a folder
  /// is the volume's the way a browsed one is. The other texts pass through.
  private String attached(String text) {
    if (context == null || !text.startsWith(LOCAL)) return text;
    try {
      return TaskFormController.endpointSpecifier(context.manager(), Path.of(text.substring(LOCAL.length())));
    } catch (InvalidPathException ignored) {
      return text;
    }
  }

  private static boolean isAbsolutePath(String text) {
    return text.startsWith("/") || text.startsWith("\\\\") || text.matches("^[a-zA-Z]:[/\\\\].*");
  }

  /// The stored location in the form the engine accepts: a volume-bound location as
  /// typed, a plain folder outside the volumes in the explicit local: form (a typed
  /// absolute path gets it here). An empty or unrecognized entry passes as typed: the
  /// validation never lets one through to the task.
  private String specifier(String raw) {
    String text = raw == null ? "" : raw.trim();
    Endpoint endpoint = resolve(text);
    if (endpoint instanceof VolumeEndpoint) return attached(text);
    if (endpoint instanceof LocalEndpoint local) return LOCAL + local.root();
    return text;
  }

  /// Whether the folder holds anything a one-way sync would delete at the first run:
  /// any entry other than Bitferry's own hidden files (they stay out of every task).
  /// An absent or unreadable folder has nothing to warn about.
  private static boolean holdsUserData(Endpoint endpoint) {
    try (var stream = Files.list(Path.of(endpoint.processOpts()))) {
      return stream.anyMatch(entry -> !entry.getFileName().toString().startsWith(Bitferry.STORAGE));
    } catch (IOException | RuntimeException e) {
      return false;
    }
  }

  /// The plain-language description of a location ("Inside volume 71410d3d (D:\data),
  /// folder: backup" / "A plain folder, not a Bitferry volume").
  private String describe(Endpoint endpoint) {
    if (endpoint == null) return "not selected yet";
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
    String intro;
    if (encrypts()) {
      intro = "Choose the password that encrypts the files written to the "
        + (is(Equalize.OPERATION) ? "other directory" : "destination") + ". It encrypts their contents and their "
        + "names: they can be read only with it. It cannot be recovered: if it is lost, the files are lost with it.";
    } else if (decrypts()) {
      intro = "Enter the password that decrypts the files in the "
        + (is(Equalize.OPERATION) ? "first directory" : "source")
        + ". It is verified against the existing encrypted files before the task is created.";
    } else if (is(Restore.OPERATION)) {
      intro = "Enter the password of the repository. It is needed every time files are restored from it.";
    } else if (is(Backup.OPERATION) && Restic.isRepository(resolve(destination))) {
      intro = "Enter the password of the existing repository. The new task will add its snapshots to it.";
    } else {
      intro = "Choose the repository password. It encrypts everything in the repository. It cannot be recovered: "
        + "if it is lost, the backups are lost with it.";
    }
    passwordTitle.setText(decrypts() ? "Decryption password" : encrypts() ? "Encryption password" : "Repository password");
    password.setPromptText(decrypts() ? "required decryption password" : encrypts() ? "required encryption password" : "required repository password");
    passwordIntro.setText(intro);
    boolean rcloneCrypt = encryptedSync();
    show(saltLabel, rcloneCrypt);
    show(salt, rcloneCrypt);
    show(saltConfirmLabel, rcloneCrypt);
    show(saltConfirm, rcloneCrypt);
    show(saltHint, rcloneCrypt);
    // The password vault rides the volume of the unencrypted end: the source of a
    // backup and of an encrypting sync, the destination of a restore and of a decrypting sync
    String end = is(Restore.OPERATION) || decrypts() ? "destination" : "source";
    vaultHint.setText("Stored inside the " + end + " volume, disguised but not encrypted, so it travels with the disk: "
      + "the task works on any computer the disk is plugged into.");
    keyringHint.setText(KeyringVault.INSTANCE.available()
      ? "Stored in this computer's password manager (Windows Credential Manager, macOS Keychain, GNOME Keyring). "
        + "It stays on this computer and does not travel with the disk."
      : "No password manager is usable on this computer, so the volume is used instead.");
    pages.setContent(passwordPage);
  }

  // ---------------------------------------------------------------- mass run page

  private void showMassRunPage() {
    massRunHint.setText(massRunHint(manual));
    pages.setContent(massRunPage);
  }

  private static String massRunHint(boolean manualOnly) {
    return manualOnly
      ? "The task is unchecked in the Execute column and will only run when you select it and click Execute in the Tasks tab."
      : "The task is checked in the Execute column and runs whenever you click Execute in the main toolbar.";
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
    } else if (is(Equalize.OPERATION)) {
      // The same names as the steps: the operation has no source and destination
      addSummary("One directory:", from);
      addSummary("Another directory:", to);
    } else {
      addSummary("From:", from);
      addSummary("To:", to);
    }
    if (restic() || encryptedSync()) addSummary("Password kept:", keyring ? "on this computer" : "on the Bitferry volume");
    if (encryptedSync() && !enteredSalt.isEmpty()) addSummary("Salt:", "custom salt");
    addSummary("Runs with Execute:", manual ? "no, only on its own" : "yes, with the other tasks");

    defaultsList.getChildren().clear();
    if (is(Backup.OPERATION)) {
      addDefault("The repository is checked, old snapshots removed and the repository compacted after 7 days or "
        + "after 5 backups, whichever comes first.");
      addDefault("Snapshots are kept: one per hour for the last day, one per day for the last week, one per week for "
        + "the last month, one per month for the last year, and one per year beyond that.");
    } else if (is(Restore.OPERATION)) {
      addDefault("The newest snapshot is restored. Files that are already in the destination with the same names "
        + "are replaced; the other files there are kept.");
    } else {
      addDefault(decrypts()
        ? "Encrypted files from the source are decrypted with the password, using the standard options."
        : encrypts()
          ? "Files are encrypted with the password, using the standard options."
          : "Files are copied without encryption, using the standard options.");
      if (is(Replicate.OPERATION)) addDefault("Files that are not in the source are deleted from the destination.");
    }
    // What Modify can change later differs: the crypt encryption of a sync task is a
    // creation-time choice (only where the password is kept can change afterwards),
    // while the restic repository is encrypted by itself
    if (restic()) {
      modifyHint.setText("Exclusions, scheduling and other options can be changed later with Modify.");
    } else if (encryptedSync()) {
      modifyHint.setText("Exclusions, the password storage and other options can be changed later with Modify. "
        + "The password itself and the encryption cannot.");
    } else {
      modifyHint.setText("Exclusions and other options can be changed later with Modify. Encryption cannot be added "
        + "to a sync task later: it is chosen when the task is created.");
    }
    pages.setContent(finishPage);
  }

  private void addSummary(String label, String value) {
    Label name = new Label(label);
    name.setStyle("-fx-font-weight: bold;");
    Label text = new Label(value);
    text.setWrapText(true);
    text.setMaxWidth(Double.MAX_VALUE);
    summary.add(name, 0, summary.getRowCount());
    summary.add(text, 1, summary.getRowCount() - 1);
  }

  private void addDefault(String text) {
    Label label = new Label("•  " + text);
    label.setWrapText(true);
    label.setMaxWidth(Double.MAX_VALUE);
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
      case ENCRYPTION -> {
        // One of the three encryption mode radios is always selected
      }
      case SOURCE -> validateLocation(Step.SOURCE);
      case DESTINATION -> validateLocation(Step.DESTINATION);
      case PASSWORD -> {
        if (enteredPassword.isEmpty()) throw new BitferryError(encryptedSync() ? "Enter the encryption password" : "Enter the repository password");
        if (!enteredPassword.equals(enteredConfirm)) throw new BitferryError("The passwords do not match");
        if (encryptedSync() && !enteredSalt.equals(enteredSaltConfirm)) throw new BitferryError("The salts do not match");
      }
      case MASS_RUN -> {
        // One of the two mass-run participation radios is always selected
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
        ? "Select " + missingLocation(sourceEnd) + " first"
        : "This location is not recognized - select a folder with Browse.");
    }
    boolean volume = endpoint instanceof VolumeEndpoint;
    // The core keeps the task (and the restic password) in the volume of the unencrypted end
    if (sourceEnd && is(Backup.OPERATION) && !volume) {
      throw new BitferryError("A backup keeps its task and its password in the source volume - select a folder inside a "
        + "Bitferry volume, or make this folder one");
    }
    if (!sourceEnd && is(Restore.OPERATION) && !volume) {
      throw new BitferryError("A restore keeps its task and the repository password in the destination volume - select a "
        + "folder inside a Bitferry volume, or make this folder one");
    }
    // An encrypted sync keeps its crypt password in the source volume (encrypt) or in
    // the destination volume (decrypt); decrypt also requires the encrypted source to
    // be a non-empty Bitferry volume so an absent disk makes the task stale instead of
    // looking empty and so the probe verifies the password before the task is created
    if (sourceEnd && encrypts() && !volume) {
      throw new BitferryError("An encrypted sync keeps its password in the source volume - select a folder inside a "
        + "Bitferry volume, or make this folder one");
    }
    if (sourceEnd && decrypts() && !volume) {
      throw new BitferryError("A decrypting sync requires the encrypted source to be a Bitferry volume - select a "
        + "folder inside a Bitferry volume, or make this folder one");
    }
    if (sourceEnd && decrypts() && !holdsUserData(endpoint)) {
      throw new BitferryError("The encrypted source folder is empty - select a folder that already holds encrypted "
        + "files so the password can be verified");
    }
    if (!sourceEnd && decrypts() && !volume) {
      throw new BitferryError("A decrypting sync keeps its task and the decryption password in the destination "
        + "volume - select a folder inside a Bitferry volume, or make this folder one");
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

  /// The location the page still waits for, as the message names it: either of the two
  /// directories of the two-way sync (it has no source and destination), the repository
  /// of the restic operations, the source and the destination of the others.
  private String missingLocation(boolean sourceEnd) {
    if (is(Equalize.OPERATION)) return sourceEnd ? "one directory" : "the other directory";
    return "the " + (sourceEnd ? (is(Restore.OPERATION) ? "repository" : "source") : "destination") + " folder";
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
