package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import org.bitferry.vault.KeyringVault;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/// Drives the real task_wizard.fxml controller: the step list per operation, the
/// explanations of the location pages, the per-page validation (the volume rules of
/// the locations, the repository password pair), the operation defaults exposed
/// through the task draft, and the whole creation through the dialog shell.
class TaskWizardControllerTest {

    private static final CountDownLatch FX_READY = new CountDownLatch(1);
    private static AppContext context;
    private static Manager manager;
    private static Volume volume;
    private static volatile String phase = "startup";
    private final List<TaskWizardController> loadedWizards = new ArrayList<>();

    @BeforeAll
    static void startFx() throws Exception {
        try {
            Platform.startup(FX_READY::countDown);
            if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the FX toolkit did not start");
        } catch (IllegalStateException ignored) {
            // Already started by another test class in this JVM
        }
        // The flag is JVM-global: a class of this run that closes the last window
        // must not take the toolkit (and the later runLater calls) down with it
        Platform.setImplicitExit(false);

        CountDownLatch built = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                context = new AppContext();
                manager = context.manager();
                volume = Volume.create(manager, Files.createTempDirectory("bitferry-wizard-probe").resolve("volume"));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                built.countDown();
            }
        });
        if (!built.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the fixture build timed out at " + phase);
        if (failure.get() != null) throw new IllegalStateException("the fixture build failed", failure.get());
    }

    @AfterAll
    static void stopFx() {
    }

    @AfterEach
    void resetPrompters() throws Exception {
        try {
            for (TaskWizardController wizard : loadedWizards) runFx(wizard::close);
        } finally {
            loadedWizards.clear();
            Dialogs.dialogPrompter = javafx.scene.control.Dialog::showAndWait;
            Dialogs.discoveryPrompter = javafx.scene.control.Dialog::showAndWait;
            Dialogs.alertSink = javafx.scene.control.Alert::show;
            TaskWizard.dialogPrompter = javafx.scene.control.Dialog::showAndWait;
        }
    }

    @Test
    void stepsFollowTheOperation() throws Exception {
        TaskWizardController wizard = load();
        assertEquals(List.of("Operation", "Source", "Destination", "Finish"), wizard.steps());
        runFx(() -> wizard.selectOperation("backup"));
        assertEquals(List.of("Operation", "Source", "Repository", "Password", "Finish"), wizard.steps());
        runFx(() -> wizard.selectOperation("restore"));
        assertEquals(List.of("Operation", "Repository", "Destination", "Password", "Finish"), wizard.steps());
        runFx(() -> wizard.selectOperation("equalize"));
        assertEquals(List.of("Operation", "Source", "Destination", "Finish"), wizard.steps());
        assertEquals(0, wizard.stepIndex());
    }

    @Test
    void nextRefusesToPassAnUnchosenOperation() throws Exception {
        TaskWizardController wizard = load();
        BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Choose what the task should do", err.getMessage());
        runFx(() -> wizard.selectOperation("copy"));
        runFx(wizard::next);
        assertEquals(1, wizard.stepIndex());
        runFx(wizard::back);
        assertEquals(0, wizard.stepIndex());
        runFx(wizard::next);
        assertEquals(1, wizard.stepIndex());
        // Back is a no-op on the first page
        runFx(wizard::back);
        runFx(wizard::back);
        assertEquals(0, wizard.stepIndex());
    }

    @Test
    void nextRefusesAnUnpickedOrUnrecognizedLocation() throws Exception {
        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("copy"));
        runFx(wizard::next);
        BitferryError unpicked = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Pick the source folder first", unpicked.getMessage());
        runFx(() -> setLocation(wizard, "nowhere in particular"));
        assertEquals("This location is not recognized - pick a folder with Browse.", wizard.locationNote());
        BitferryError unrecognized = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("This location is not recognized - pick a folder with Browse.", unrecognized.getMessage());
        assertEquals(1, wizard.stepIndex());
    }

    @Test
    void locationPagesExplainWhatTheyAskFor() throws Exception {
        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        assertEquals("Where are the files now?", wizard.locationTitle());
        assertTrue(wizard.locationIntro().contains("must be a Bitferry volume"), wizard.locationIntro());
        Path data = volume.root().resolve("data");
        runFx(() -> setLocation(wizard, data.toString()));
        assertEquals("Inside volume " + volume.tag() + " (" + volume.root() + "), folder: data", wizard.locationNote());
        assertEquals(data.toString(), wizard.source());
        assertFalse(wizard.offersVolume());

        runFx(wizard::next);
        assertEquals("Where should the backups be stored?", wizard.locationTitle());
        assertTrue(wizard.locationIntro().contains("backup repository"), wizard.locationIntro());
        Path repository = Files.createTempDirectory("bitferry-wizard-repo");
        runFx(() -> setLocation(wizard, repository.toString()));
        assertEquals("A plain folder, not a Bitferry volume: " + Bitferry.canonicalize(repository), wizard.locationNote());
        assertFalse(wizard.offersVolume());
        // A typed absolute path outside the volumes is stored in the engine's explicit local form
        assertEquals("local:" + Bitferry.canonicalize(repository), wizard.destination());

        runFx(wizard::next);
        assertTrue(wizard.passwordIntro().startsWith("Choose the repository password"), wizard.passwordIntro());
        assertEquals(3, wizard.stepIndex());
        // The location entry drives its state only while its page is on screen
        Path stray = Files.createTempDirectory("bitferry-wizard-stray");
        TextField location = field(wizard, "locationEntry");
        runFx(() -> location.setText("local:" + stray));
        assertEquals("local:" + Bitferry.canonicalize(repository), wizard.destination());

        // The restore operation swaps the ends: the repository comes first
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(() -> wizard.selectOperation("restore"));
        runFx(wizard::next);
        assertEquals("Which repository holds the backup?", wizard.locationTitle());
        runFx(wizard::next);
        assertEquals("Where should the files be put back?", wizard.locationTitle());
        assertTrue(wizard.locationIntro().contains("must be a Bitferry volume"), wizard.locationIntro());
    }

    @Test
    void backupRefusesAPlainFolderAsSourceAndOffersToMakeItAVolume() throws Exception {
        TaskWizardController wizard = load();
        Path plain = Files.createTempDirectory("bitferry-wizard-plain");
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + plain));
        assertTrue(wizard.offersVolume());
        BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(err.getMessage().contains("source volume"), err.getMessage());
        assertEquals(1, wizard.stepIndex());
    }

    @Test
    void restoreRefusesAPlainFolderAsDestination() throws Exception {
        TaskWizardController wizard = load();
        Path plain = Files.createTempDirectory("bitferry-wizard-restore-dst");
        Path repository = Files.createTempDirectory("bitferry-wizard-restore-repo");
        runFx(() -> wizard.selectOperation("restore"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + repository));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + plain));
        assertTrue(wizard.offersVolume());
        BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(err.getMessage().contains("destination volume"), err.getMessage());
        assertEquals(2, wizard.stepIndex());
    }

    @Test
    void rcloneTasksNeedAVolumeAtEitherEnd() throws Exception {
        TaskWizardController wizard = load();
        Path plainSource = Files.createTempDirectory("bitferry-wizard-copy-src");
        Path plainDestination = Files.createTempDirectory("bitferry-wizard-copy-dst");
        runFx(() -> wizard.selectOperation("copy"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + plainSource));
        // The second location may still be the volume: nothing is offered yet
        assertFalse(wizard.offersVolume());
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + plainDestination));
        assertTrue(wizard.offersVolume());
        BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(err.getMessage().contains("at least one of the two locations"), err.getMessage());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":copy"));
        assertFalse(wizard.offersVolume());
        runFx(wizard::next);
        assertTrue(wizard.isLast());
    }

    @Test
    void passwordPageRequiresAMatchingPair() throws Exception {
        TaskWizardController wizard = load();
        Path repository = Files.createTempDirectory("bitferry-wizard-pair-repo");
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + repository));
        runFx(wizard::next);
        assertEquals(3, wizard.stepIndex());
        runFx(() -> setPassword(wizard, "", ""));
        BitferryError empty = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Enter the repository password", empty.getMessage());
        runFx(() -> setPassword(wizard, "secret", "other"));
        BitferryError mismatch = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("The passwords do not match", mismatch.getMessage());
        runFx(() -> setPassword(wizard, "secret", "secret"));
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        assertEquals("secret", wizard.password());
        // The volume vault is the default storage
        assertFalse(wizard.keyring());
    }

    @Test
    void passwordPageTellsAboutAnExistingRepository() throws Exception {
        // The existing-repository detection is the presence of the repository config
        TaskWizardController wizard = load();
        Path existing = Files.createTempDirectory("bitferry-wizard-existing-repo");
        Files.writeString(existing.resolve("config"), "{}");
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, existing.toString()));
        assertEquals("This folder already holds a backup repository. The new task will add its snapshots to it.",
            wizard.repositoryNote());
        runFx(wizard::next);
        assertTrue(wizard.passwordIntro().startsWith("Enter the password of the existing repository"), wizard.passwordIntro());
    }

    @Test
    void keyringChoiceFollowsTheHostAvailability() throws Exception {
        TaskWizardController wizard = load();
        Path repository = Files.createTempDirectory("bitferry-wizard-keyring-repo");
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + repository));
        runFx(wizard::next);
        RadioButton keyringChoice = field(wizard, "keyringChoice");
        boolean usable = KeyringVault.INSTANCE.available();
        assertEquals(!usable, keyringChoice.isDisable());
        // The grayed-out choice cannot become a request
        runFx(() -> keyringChoice.setSelected(true));
        assertEquals(usable, wizard.keyring());
    }

    @Test
    void draftCarriesTheOperationDefaults() throws Exception {
        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("backup"));
        // The same task the CLI creates with every option omitted
        assertNull(wizard.execute());
        assertNull(wizard.format(), "the wizard must never wipe a repository");
        assertFalse(wizard.manual());
        assertEquals(ServiceSettings.DEFAULTS, wizard.serviceSettings());
        assertEquals("latest", wizard.snapshotId());
        assertNull(wizard.encryption());
        assertEquals("", wizard.include());
        assertEquals("", wizard.exclude());
        assertEquals("", wizard.snapshotScope());
    }

    @Test
    void candidateTaskFollowsTheOperation() throws Exception {
        Path repository = Files.createTempDirectory("bitferry-wizard-candidates");
        Map<String, Class<? extends Task>> expected = new HashMap<>();
        expected.put("copy", Copy.class);
        expected.put("update", Update.class);
        expected.put("replicate", Replicate.class);
        expected.put("equalize", Equalize.class);
        expected.put("backup", Backup.class);
        expected.put("restore", Restore.class);
        for (String operation : List.of("copy", "update", "replicate", "equalize", "backup", "restore")) {
            phase = "candidate " + operation;
            TaskWizardController wizard = load();
            boolean restic = "backup".equals(operation) || "restore".equals(operation);
            runFx(() -> wizard.selectOperation(operation));
            runFx(wizard::next);
            // The restic operations keep their password in the unencrypted end's volume:
            // the source of a backup, the destination of a restore
            String first = "restore".equals(operation) ? "local:" + repository : ":" + volume.tag() + ":data";
            runFx(() -> setLocation(wizard, first));
            runFx(wizard::next);
            String second = "backup".equals(operation) ? "local:" + repository : ":" + volume.tag() + ":copy";
            runFx(() -> setLocation(wizard, second));
            if (restic) {
                runFx(wizard::next);
                runFx(() -> setPassword(wizard, "secret", "secret"));
            }
            Task candidate = Dialogs.buildCandidateTask(context, wizard, null);
            assertInstanceOf(expected.get(operation), candidate, operation);
            assertFalse(candidate.isManual(), operation);
            // The ends follow the operation: the repository is a plain folder, the
            // unencrypted end sits in the volume
            boolean localSource = "restore".equals(operation);
            boolean localDestination = "backup".equals(operation);
            assertEquals(!localSource, candidate.source() instanceof VolumeEndpoint, operation);
            assertEquals(!localDestination, candidate.destination() instanceof VolumeEndpoint, operation);
            if (localSource) assertEquals(Bitferry.canonicalize(repository), ((LocalEndpoint) candidate.source()).root(), operation);
            if (localDestination) assertEquals(Bitferry.canonicalize(repository), ((LocalEndpoint) candidate.destination()).root(), operation);
            if (restic) {
                assertEquals("secret", ((Restic) candidate).password(), operation);
            } else {
                // The default execution options profile resolves for the omitted options
                assertEquals(Task.processRouteFor(operation).get("default"), candidate.processOptions(), operation);
            }
            if ("backup".equals(operation)) {
                Backup backup = (Backup) candidate;
                assertNull(backup.formatMode());
                // Core treats null retention as off: the wizard must pass the CLI's default profile
                assertEquals(Backup.FORGET.get("default"), backup.forget());
                // The check and the prune run unconditionally with no extra flags
                assertNull(backup.check());
                assertTrue(backup.prune() == null || backup.prune().isEmpty());
                assertEquals(Cadence.PROFILES.get("default"), backup.cadence());
            }
        }
        phase = "candidate done";
    }

    @Test
    void restoreAsksForTheBackupTaskWhenTheRepositoryIsShared() throws Exception {
        Path repository = Files.createTempDirectory("bitferry-wizard-shared-repo");
        Endpoint repo = Endpoints.parse(manager, "local:" + repository);
        // Two backup tasks on one repository, registered without their backend
        // initialization (the repository probing is the creation-time concern)
        Backup one = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":first"), repo,
            "secret", null, null, null, null, null, null, List.of(), false);
        Backup two = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":second"), repo,
            "secret", null, null, null, null, null, null, List.of(), false);
        manager.registerTask(one);
        manager.registerTask(two);
        try {
            TaskWizardController wizard = load();
            runFx(() -> wizard.selectOperation("restore"));
            runFx(wizard::next);
            runFx(() -> setLocation(wizard, "local:" + repository));
            assertTrue(wizard.offersScope());
            assertEquals("", wizard.repositoryNote());
            BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
            assertEquals("Choose which backup's snapshots should be restored", err.getMessage());
            ComboBox<?> scope = field(wizard, "scope");
            assertEquals(2, scope.getItems().size());
            runFx(() -> scope.getSelectionModel().select(1));
            String chosen = wizard.snapshotScope();
            assertTrue(List.of(one.tag(), two.tag()).contains(chosen), chosen);
            // The choice shows what each backup task backs up
            assertTrue(scope.getItems().get(1).toString().endsWith("second"), scope.getItems().get(1).toString());
            // The choice survives switching the operation away and back: the page
            // keeps showing it and the step passes without a re-choose
            runFx(wizard::back);
            runFx(() -> wizard.selectOperation("copy"));
            runFx(() -> wizard.selectOperation("restore"));
            runFx(wizard::next);
            assertEquals(chosen, wizard.snapshotScope());
            ComboBox<?> reshown = field(wizard, "scope");
            assertTrue(reshown.getSelectionModel().getSelectedItem().toString().startsWith(chosen), reshown.getSelectionModel().getSelectedItem().toString());
            runFx(wizard::next);
            assertEquals(2, wizard.stepIndex());
        } finally {
            manager.deregisterTask(one);
            manager.deregisterTask(two);
        }

        // With a single backup task on the repository the scope derives itself
        manager.registerTask(one);
        try {
            TaskWizardController wizard = load();
            runFx(() -> wizard.selectOperation("restore"));
            runFx(wizard::next);
            runFx(() -> setLocation(wizard, "local:" + repository));
            assertFalse(wizard.offersScope());
            assertEquals("Snapshots of backup task " + one.tag() + " will be restored.", wizard.repositoryNote());
            runFx(wizard::next);
            assertEquals(2, wizard.stepIndex());
            assertEquals("", wizard.snapshotScope());
        } finally {
            manager.deregisterTask(one);
        }
    }

    @Test
    void makingTheFolderAVolumeRebindsTheLocation() throws Exception {
        Path plain = Files.createTempDirectory("bitferry-wizard-make-volume");
        AppContext owner = new AppContext();
        TaskWizardController wizard = load(owner, new LogController());
        // The temp dir is outside the scanning policy: create without adding it there
        Dialogs.discoveryPrompter = alert -> Optional.of(ButtonType.NO);
        try {
            runFx(() -> wizard.selectOperation("backup"));
            runFx(wizard::next);
            runFx(() -> setLocation(wizard, "local:" + plain));
            assertTrue(wizard.offersVolume());
            runFx(() -> invoke(wizard, "onMakeVolume"));
            owner.operations().submit(() -> null).get(5, TimeUnit.SECONDS);
            runFx(() -> {});
            // The folder is a volume now: the offer is gone and the location follows it
            assertFalse(wizard.offersVolume());
            assertTrue(wizard.locationNote().startsWith("Inside volume "), wizard.locationNote());
            assertEquals(Bitferry.canonicalize(plain).toString(), wizard.source());
            runFx(wizard::next);
            assertEquals(2, wizard.stepIndex());
        } finally {
            runFx(wizard::close);
        }
    }

    @Test
    void finishingThroughTheShellCreatesTheTask() throws Exception {
        Assumptions.assumeTrue(available("restic"), "restic not available");

        Path repository = Files.createTempDirectory("bitferry-wizard-e2e-repo");
        AppContext owner = new AppContext();
        Volume e2eVolume = Volume.create(owner.manager(), Files.createTempDirectory("bitferry-wizard-e2e").resolve("volume"));
        List<Alert> alerts = new ArrayList<>();
        Dialogs.alertSink = alerts::add;

        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "Backup", ":" + e2eVolume.tag() + ":data", repository.toString(), "wizard-secret");
            return Optional.of(TaskWizard.FINISH);
        };
        runFx(() -> Dialogs.newTaskWizard(owner, new LogController(), () -> false));
        owner.operations().submit(() -> null).get(30, TimeUnit.SECONDS);

        assertTrue(alerts.isEmpty(), () -> "no alert expected: " + alerts);
        Manager restored = new Manager().restore(e2eVolume.root());
        Task created = restored.tasks().values().stream().filter(t -> t instanceof Backup).findFirst()
            .orElseThrow(() -> new AssertionError("the backup task was not stored"));
        assertFalse(created.isManual());
        assertEquals(Backup.FORGET.get("default"), ((Backup) created).forget());
        // The repository was initialized and accepts the typed password
        assertTrue(Files.isRegularFile(repository.resolve("config")));
        assertTrue(resticAccepts(repository, "wizard-secret"));
    }

    @Test
    void finishRefusesAWrongPasswordOnAnExistingRepository() throws Exception {
        Assumptions.assumeTrue(available("restic"), "restic not available");

        // An existing repository with its own password
        Path repository = Files.createTempDirectory("bitferry-wizard-foreign-repo");
        String restic = System.getenv("RESTIC") != null && !System.getenv("RESTIC").isBlank() ? System.getenv("RESTIC") : "restic";
        ProcessBuilder init = new ProcessBuilder(restic, "init", "-r", repository.toString());
        init.environment().put("RESTIC_PASSWORD", "right-password");
        assertEquals(0, init.start().waitFor());

        List<Alert> alerts = new ArrayList<>();
        Dialogs.alertSink = alerts::add;
        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "Backup", ":" + volume.tag() + ":data", repository.toString(), "wrong-password");
            // The Finish button is pressed on the last page; the refusal keeps the dialog open
            ((Button) dialog.getDialogPane().lookupButton(TaskWizard.FINISH)).fire();
            return Optional.empty();
        };
        int before = manager.tasks().size();
        runFx(() -> Dialogs.newTaskWizard(context, new LogController(), () -> false));
        assertEquals(1, alerts.size(), () -> String.valueOf(alerts));
        assertEquals(Alert.AlertType.ERROR, alerts.get(0).getAlertType());
        assertTrue(alerts.get(0).getContentText().contains("does not accept"), alerts.get(0).getContentText());
        assertEquals(before, manager.tasks().size(), "a refused finish must create nothing");
        // The existing repository keeps its password
        assertTrue(resticAccepts(repository, "right-password"));
    }

    @Test
    void malformedLocationIsRejectedWithoutEscapingValidation() throws Exception {
        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("copy"));
        runFx(wizard::next);
        // Both forms are invalid for their platform's Path parser. The text listener
        // must turn them into an ordinary unrecognized location, not an FX exception.
        String malformed = "local:" + (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows") ? "\"" : "\0");
        runFx(() -> setLocation(wizard, malformed));
        assertEquals("This location is not recognized - pick a folder with Browse.", wizard.locationNote());
        assertFalse(wizard.canAdvance());
        assertEquals(malformed, wizard.source());
        BitferryError error = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("This location is not recognized - pick a folder with Browse.", error.getMessage());
        assertEquals(1, wizard.stepIndex());
    }

    @Test
    void shellButtonsFollowEntriesAndBackDoesNotDismiss() throws Exception {
        TaskWizardController wizard = load();
        Path repository = Files.createTempDirectory("bitferry-wizard-buttons");
        TaskWizard.dialogPrompter = dialog -> {
            // Exercise the real laid-out dialog without taking over the user's screen.
            dialog.setX(-10000);
            dialog.setY(-10000);
            dialog.show();
            try {
                assertTrue(dialog.isShowing());
                Button back = (Button) dialog.getDialogPane().lookupButton(TaskWizard.BACK);
                Button next = (Button) dialog.getDialogPane().lookupButton(TaskWizard.NEXT);
                Button finish = (Button) dialog.getDialogPane().lookupButton(TaskWizard.FINISH);
                assertTrue(next.getWidth() > 0, "the real dialog must lay out its buttons");
                assertTrue(back.isDisable());
                assertTrue(next.isDisable(), "no operation is selected initially");

                VBox choices = descendant(dialog.getDialogPane().getContent(), "operationChoices");
                choices.getChildren().stream()
                    .filter(RadioButton.class::isInstance).map(RadioButton.class::cast)
                    .filter(radio -> radio.getText().startsWith("Backup"))
                    .findFirst().orElseThrow().setSelected(true);
                assertFalse(next.isDisable());
                next.fire();
                assertEquals(1, wizard.stepIndex());
                assertFalse(back.isDisable());
                assertTrue(next.isDisable(), "the source is empty");

                TextField location = descendant(dialog.getDialogPane().getContent(), "locationEntry");
                location.setText(":" + volume.tag() + ":data");
                assertFalse(next.isDisable());
                next.fire();
                assertEquals(2, wizard.stepIndex());
                assertTrue(next.isDisable(), "the repository is empty");
                location.setText(repository.toString());
                assertFalse(next.isDisable());
                next.fire();
                assertEquals(3, wizard.stepIndex());
                assertTrue(next.isDisable(), "the password pair is empty");

                PasswordField entered = descendant(dialog.getDialogPane().getContent(), "password");
                PasswordField repeated = descendant(dialog.getDialogPane().getContent(), "passwordConfirm");
                entered.setText("secret");
                assertTrue(next.isDisable());
                repeated.setText("different");
                assertTrue(next.isDisable(), "the passwords do not match");
                repeated.setText("secret");
                assertFalse(next.isDisable());

                back.fire();
                assertEquals(2, wizard.stepIndex(), "Back must return to the repository page");
                assertNull(dialog.getResult(), "Back must not dismiss the dialog");
                assertTrue(dialog.isShowing());
                assertFalse(next.isDisable(), "the retained repository remains valid");
                next.fire();
                assertEquals(3, wizard.stepIndex());
                assertFalse(next.isDisable(), "the retained password pair remains valid");
                next.fire();
                assertTrue(wizard.isLast());
                assertFalse(next.isVisible());
                assertFalse(next.isManaged());
                assertTrue(finish.isVisible());
                assertTrue(finish.isDefaultButton());
                back.fire();
                assertEquals(3, wizard.stepIndex());
                assertTrue(next.isVisible());
                assertTrue(next.isDefaultButton());
                assertFalse(finish.isVisible());
                assertTrue(dialog.isShowing());
                return Optional.empty();
            } finally {
                dialog.hide();
            }
        };
        runFx(() -> assertTrue(TaskWizard.show(context, wizard).isEmpty()));
    }

    // The helpers: the FXML controller is loaded through its factory, the private
    // fields are reached reflectively (mirroring the TaskFormControllerTest access
    // pattern)

    private TaskWizardController load() throws Exception {
        return load(context, new LogController());
    }

    private TaskWizardController load(AppContext owner, LogController logs) throws Exception {
        CountDownLatch loaded = new CountDownLatch(1);
        AtomicReference<TaskWizardController> reference = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                reference.set(TaskWizardController.load(owner, logs));
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                loaded.countDown();
            }
        });
        if (!loaded.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the wizard load timed out at " + phase);
        if (failure.get() != null) throw new IllegalStateException("the wizard load failed", failure.get());
        TaskWizardController wizard = reference.get();
        loadedWizards.add(wizard);
        return wizard;
    }

    // The FX action rethrows the application's own exceptions unchanged (the
    // assertions match the BitferryError messages)
    private static void runFx(Runnable action) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                done.countDown();
            }
        });
        if (!done.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("the fx action timed out at " + phase);
        if (failure.get() instanceof RuntimeException runtime) throw runtime;
        if (failure.get() instanceof Error error) throw error;
        if (failure.get() != null) throw new IllegalStateException("the fx action failed", failure.get());
    }

    private static void setLocation(TaskWizardController wizard, String specifier) {
        TextField location = field(wizard, "locationEntry");
        location.setText(specifier);
    }

    private static void setPassword(TaskWizardController wizard, String password, String confirmation) {
        PasswordField entered = field(wizard, "password");
        PasswordField repeated = field(wizard, "passwordConfirm");
        entered.setText(password);
        repeated.setText(confirmation);
    }

    /// Walk the pages of the shown wizard the way the user does: choose the
    /// operation, type the two locations, type the password - the pages advance
    /// through the Next button, whose filter validates each page exactly as in the
    /// real dialog.
    private static void walk(Dialog<ButtonType> dialog, String operation, String source, String destination, String password) {
        Node root = dialog.getDialogPane().getContent();
        Button next = (Button) dialog.getDialogPane().lookupButton(TaskWizard.NEXT);
        VBox choices = descendant(root, "operationChoices");
        choices.getChildren().stream()
            .filter(RadioButton.class::isInstance).map(RadioButton.class::cast)
            .filter(radio -> radio.getText().startsWith(operation))
            .findFirst().orElseThrow().setSelected(true);
        next.fire();
        TextField location = descendant(root, "locationEntry");
        location.setText(source);
        next.fire();
        location.setText(destination);
        next.fire();
        if (password != null) {
            PasswordField entered = descendant(root, "password");
            PasswordField repeated = descendant(root, "passwordConfirm");
            entered.setText(password);
            repeated.setText(password);
            next.fire();
        }
    }

    // The node carrying the fx:id within the wizard tree (the plain child traversal:
    // the controls carry no skins before the dialog shows, so the CSS lookups are
    // not available here)
    @SuppressWarnings("unchecked")
    private static <T extends Node> T descendant(Node node, String id) {
        if (id.equals(node.getId())) return (T) node;
        List<Node> children = new ArrayList<>();
        if (node instanceof Parent parent) children.addAll(parent.getChildrenUnmodifiable());
        if (node instanceof ScrollPane scroller && scroller.getContent() != null) children.add(scroller.getContent());
        for (Node child : children) {
            T found = descendant(child, id);
            if (found != null) return found;
        }
        return null;
    }

    private static void invoke(Object target, String methodName) {
        try {
            var method = target.getClass().getDeclaredMethod(methodName);
            method.setAccessible(true);
            method.invoke(target);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T field(TaskWizardController wizard, String name) {
        try {
            var field = TaskWizardController.class.getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(wizard);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean available(String executable) {
        String env = System.getenv(executable.toUpperCase());
        String command = env != null && !env.isBlank() ? env : executable;
        try {
            Process process = new ProcessBuilder(command, "version").start();
            return process.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean resticAccepts(Path repository, String password) throws Exception {
        String restic = System.getenv("RESTIC") != null && !System.getenv("RESTIC").isBlank() ? System.getenv("RESTIC") : "restic";
        ProcessBuilder probe = new ProcessBuilder(restic, "-r", repository.toString(), "cat", "config");
        probe.environment().put("RESTIC_PASSWORD", password);
        return probe.start().waitFor() == 0;
    }
}
