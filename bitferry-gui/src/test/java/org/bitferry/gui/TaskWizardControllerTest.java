package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import org.bitferry.vault.KeyringVault;
import org.bitferry.vault.Passwords;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import org.junit.jupiter.api.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/// Drives the real task_wizard.fxml controller: the goals offered and the step list per
/// operation, the explanations of the location pages, the per-page validation (the volume
/// rules of the locations, the repository password pair), the operation defaults exposed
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
            Dialogs.chainPrompter = null;
            Dialogs.alertSink = javafx.scene.control.Alert::show;
            TaskWizard.dialogPrompter = javafx.scene.control.Dialog::showAndWait;
        }
    }

    @Test
    void stepsFollowTheOperation() throws Exception {
        TaskWizardController wizard = load();
        assertEquals(List.of("Operation", "Source", "Destination", "Execute", "Finish"), wizard.steps());
        runFx(() -> wizard.selectOperation("backup"));
        assertEquals(List.of("Operation", "Source", "Repository", "Password", "Execute", "Finish"), wizard.steps());
        runFx(() -> wizard.selectOperation("restore"));
        assertEquals(List.of("Operation", "Repository", "Destination", "Password", "Execute", "Finish"), wizard.steps());
        // The two-way sync has no source and destination: its steps name the two directories
        runFx(() -> wizard.selectOperation("equalize"));
        assertEquals(List.of("Operation", "Encryption", "One directory", "Another directory", "Execute", "Finish"), wizard.steps());
        runFx(() -> wizard.selectOperation("replicate"));
        assertEquals(List.of("Operation", "Encryption", "Source", "Destination", "Execute", "Finish"), wizard.steps());
        assertEquals(0, wizard.stepIndex());
    }

    @Test
    void firstPageOffersTheGoals() throws Exception {
        TaskWizardController wizard = load();
        VBox choices = field(wizard, "operationChoices");
        AtomicReference<List<String>> offered = new AtomicReference<>();
        runFx(() -> offered.set(choices.getChildren().stream().map(node -> ((RadioButton) node).getText()).toList()));
        assertEquals(List.of(
            "Backup — keep point-in-time snapshots",
            "Restore — bring files back from a backup",
            "One-way sync — make the destination an exact copy of the source",
            "Two-way sync — carry changes both ways between two folders"), offered.get());
        // The copy and update operations stay in the advanced form
        for (String advanced : List.of("copy", "update")) {
            assertThrows(BitferryError.class, () -> runFx(() -> wizard.selectOperation(advanced)));
        }
    }

    @Test
    void nextRefusesToPassAnUnchosenOperation() throws Exception {
        TaskWizardController wizard = load();
        BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Choose what the task should do", err.getMessage());
        runFx(() -> wizard.selectOperation("replicate"));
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
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        BitferryError unpicked = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Select the source folder first", unpicked.getMessage());
        runFx(() -> setLocation(wizard, "nowhere in particular"));
        assertEquals("This location is not recognized - select a folder with Browse.", wizard.locationNote());
        BitferryError unrecognized = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("This location is not recognized - select a folder with Browse.", unrecognized.getMessage());
        assertEquals(2, wizard.stepIndex());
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

        // The restore operation swaps the ends: the repository comes first - and the
        // locations typed for the backup do not carry over (the repository changes ends)
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(() -> wizard.selectOperation("restore"));
        runFx(wizard::next);
        assertEquals("Which repository holds the backup?", wizard.locationTitle());
        assertEquals("", wizard.source());
        runFx(() -> setLocation(wizard, repository.toString()));
        runFx(wizard::next);
        assertEquals("Where should the files be put back?", wizard.locationTitle());
        assertTrue(wizard.locationIntro().contains("must be a Bitferry volume"), wizard.locationIntro());
    }

    @Test
    void twoWaySyncNamesItsDirectories() throws Exception {
        TaskWizardController wizard = load();
        // The one-way operations ask for the source and the destination...
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertEquals("Where are the files now?", wizard.locationTitle());
        BitferryError source = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Select the source folder first", source.getMessage());
        // ...the two-way sync is symmetric: its pages and messages name the two directories
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(() -> wizard.selectOperation("equalize"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertEquals("Where is one of the directories?", wizard.locationTitle());
        BitferryError one = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Select one directory first", one.getMessage());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":here"));
        runFx(wizard::next);
        assertEquals("Which is the other directory?", wizard.locationTitle());
        BitferryError other = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Select the other directory first", other.getMessage());
    }

    @Test
    void crossingToOrFromRestoreDropsTheTypedLocations() throws Exception {
        TaskWizardController wizard = load();
        Path repository = Files.createTempDirectory("bitferry-wizard-crossing");
        // Restore: the repository first, then the target
        runFx(() -> wizard.selectOperation("restore"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + repository));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::back);
        runFx(wizard::back);
        // ...then the goal changes: kept, the typed locations would come back with the
        // repository as the folder to back up or to copy, and the data as its target
        for (String goal : List.of("backup", "replicate", "equalize")) {
            runFx(() -> wizard.selectOperation(goal));
            runFx(wizard::next);
            TextField entry = field(wizard, "locationEntry");
            assertEquals("", wizard.source(), goal);
            assertEquals("", entry.getText(), goal);
            runFx(wizard::back);
        }
        // The data source stays, but a backup repository cannot become a sync destination.
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + repository));
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        assertEquals(":" + volume.tag() + ":data", wizard.source());
        runFx(wizard::next);
        runFx(wizard::next);
        assertEquals("", wizard.destination());
        assertFalse(wizard.canAdvance());
        runFx(wizard::back);
        // ...until the goal crosses to the restore
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(() -> wizard.selectOperation("restore"));
        runFx(wizard::next);
        assertEquals("", wizard.source());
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
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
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
        // One goal, one operation: the one-way sync replicates, the two-way one equalizes
        Map<String, Class<? extends Task>> expected = Map.of(
            "replicate", Replicate.class,
            "equalize", Equalize.class,
            "backup", Backup.class,
            "restore", Restore.class);
        for (String operation : List.of("replicate", "equalize", "backup", "restore")) {
            phase = "candidate " + operation;
            TaskWizardController wizard = load();
            boolean restic = "backup".equals(operation) || "restore".equals(operation);
            runFx(() -> wizard.selectOperation(operation));
            runFx(wizard::next);
            if (!restic) runFx(wizard::next);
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
            // The choice belongs to the repository page: the destination page shows the
            // same location page and must keep it, or the task could never be finished
            runFx(wizard::next);
            assertEquals(2, wizard.stepIndex());
            assertFalse(wizard.offersScope());
            assertEquals(chosen, wizard.snapshotScope());
            runFx(() -> setLocation(wizard, ":" + volume.tag() + ":restored"));
            assertEquals(chosen, wizard.snapshotScope());
            runFx(wizard::next);
            assertEquals(3, wizard.stepIndex());
            assertEquals(chosen, wizard.snapshotScope());

            // Switching away from the restore drops the repository and the choice with
            // it: the repository changes ends, so the typed locations no longer apply
            runFx(wizard::back);
            runFx(wizard::back);
            runFx(wizard::back);
            runFx(() -> wizard.selectOperation("replicate"));
            runFx(() -> wizard.selectOperation("restore"));
            runFx(wizard::next);
            assertEquals("", wizard.source());
            assertFalse(wizard.offersScope());
            assertEquals("", wizard.snapshotScope());
            // The combo box selection went with it: the same repository asks again
            runFx(() -> setLocation(wizard, "local:" + repository));
            assertEquals("", wizard.snapshotScope());
            assertEquals(-1, scope.getSelectionModel().getSelectedIndex());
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
    void restoreFromASharedRepositoryFinishesWithTheChosenScope() throws Exception {
        Assumptions.assumeTrue(available("restic"), "restic not available");

        // A real repository served by two backup tasks
        Path repository = Files.createTempDirectory("bitferry-wizard-shared-finish");
        String restic = System.getenv("RESTIC") != null && !System.getenv("RESTIC").isBlank() ? System.getenv("RESTIC") : "restic";
        ProcessBuilder init = new ProcessBuilder(restic, "init", "-r", repository.toString());
        init.environment().put("RESTIC_PASSWORD", "shared-secret");
        assertEquals(0, init.start().waitFor());
        Endpoint repo = Endpoints.parse(manager, "local:" + repository);
        Backup one = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":first"), repo,
            "shared-secret", null, null, null, null, null, null, List.of(), false);
        Backup two = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":second"), repo,
            "shared-secret", null, null, null, null, null, null, List.of(), false);
        manager.registerTask(one);
        manager.registerTask(two);
        try {
            TaskWizardController wizard = load();
            runFx(() -> wizard.selectOperation("restore"));
            runFx(wizard::next);
            runFx(() -> setLocation(wizard, "local:" + repository));
            ComboBox<?> scope = field(wizard, "scope");
            runFx(() -> scope.getSelectionModel().select(1));
            String chosen = wizard.snapshotScope();
            runFx(wizard::next);
            runFx(() -> setLocation(wizard, ":" + volume.tag() + ":restored"));
            runFx(wizard::next);
            runFx(() -> setPassword(wizard, "shared-secret", "shared-secret"));
            runFx(wizard::next);
            runFx(wizard::next);
            assertTrue(wizard.isLast());
            // The repository password is probed here: the scope chosen two pages back is
            // what the task is built with
            Task candidate = wizard.finish();
            assertInstanceOf(Restore.class, candidate);
            assertEquals(chosen, ((Restore) candidate).snapshotTag());
        } finally {
            manager.deregisterTask(one);
            manager.deregisterTask(two);
        }
    }

    @Test
    void oneWaySyncWarnsAboutTheFilesItWillDelete() throws Exception {
        TaskWizardController wizard = load();
        Path occupied = Files.createTempDirectory("bitferry-wizard-occupied");
        Files.writeString(occupied.resolve("old.txt"), "x");
        Path empty = Files.createTempDirectory("bitferry-wizard-empty");
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        // The source is never warned about
        assertFalse(wizard.warnsAboutDeletion());
        runFx(wizard::next);
        // Nothing to lose in an empty folder, nor in one holding Bitferry's own files only
        runFx(() -> setLocation(wizard, empty.toString()));
        assertFalse(wizard.warnsAboutDeletion());
        runFx(() -> setLocation(wizard, volume.root().toString()));
        assertFalse(wizard.warnsAboutDeletion());
        runFx(() -> setLocation(wizard, occupied.toString()));
        assertTrue(wizard.warnsAboutDeletion());
        assertEquals("This folder already holds files. Those that are not in the source will be deleted when the task runs.",
            ((Label) field(wizard, "deletionNote")).getText());
        // The same folder is no cause for alarm with the other goals
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(wizard::back);
        for (String goal : List.of("equalize", "backup")) {
            runFx(() -> wizard.selectOperation(goal));
            runFx(wizard::next);
            if (!"backup".equals(goal)) runFx(wizard::next);
            runFx(wizard::next);
            runFx(() -> setLocation(wizard, occupied.toString()));
            assertFalse(wizard.warnsAboutDeletion(), goal);
            runFx(wizard::back);
            if (!"backup".equals(goal)) runFx(wizard::back);
            runFx(wizard::back);
        }
    }

    @Test
    void finishPageSaysWhatModifyCanChange() throws Exception {
        TaskWizardController wizard = load();
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        // An unencrypted sync task: the crypt encryption is a creation-time choice, it
        // cannot be added later
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":copy"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        assertEquals("Exclusions and other options can be changed later with Modify. Encryption cannot be added to a "
            + "sync task later: it is chosen when the task is created.", wizard.modifyHint());
        // An encrypted one: only where the password is kept can change afterwards
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(() -> encrypt.setSelected(true));
        runFx(wizard::next);
        runFx(wizard::next);
        runFx(wizard::next);
        runFx(() -> setPassword(wizard, "secret", "secret"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        assertEquals("Exclusions, the password storage and other options can be changed later with Modify. The password "
            + "itself and the encryption cannot.", wizard.modifyHint());
        // Change goals from the operation page. Backup has its own repository.
        while (!wizard.isFirst()) runFx(wizard::back);
        runFx(() -> wizard.selectOperation("backup"));
        assertFalse(encrypt.isSelected());
        runFx(wizard::next);
        runFx(wizard::next);
        assertEquals("", wizard.destination());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":archive"));
        runFx(wizard::next);
        runFx(() -> setPassword(wizard, "secret", "secret"));
        runFx(wizard::next);
        runFx(wizard::next);
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        assertEquals("Exclusions, scheduling and other options can be changed later with Modify.", wizard.modifyHint());
    }

    @Test
    void syncGoalsOfferEncryption() throws Exception {
        TaskWizardController wizard = load();
        RadioButton none = field(wizard, "cryptNoneChoice");
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        RadioButton decrypt = field(wizard, "cryptDecryptChoice");
        // No goal yet, then the restic ones: nothing to offer (the repository is encrypted by itself)
        assertFalse(wizard.offersEncryption());
        for (String restic : List.of("backup", "restore")) {
            runFx(() -> wizard.selectOperation(restic));
            assertFalse(wizard.offersEncryption(), restic);
        }
        // The sync goals offer it, defaulting to none
        for (String sync : List.of("replicate", "equalize")) {
            runFx(() -> wizard.selectOperation(sync));
            assertTrue(wizard.offersEncryption(), sync);
            assertTrue(none.isSelected(), sync);
            assertFalse(encrypt.isSelected(), sync);
            assertFalse(decrypt.isSelected(), sync);
        }
        // The hint names the folder that comes out encrypted and the volume keeping the password
        runFx(() -> encrypt.setSelected(true));
        assertTrue(wizard.encryptionHint().startsWith("The files are stored encrypted in the other directory"), wizard.encryptionHint());
        assertTrue(wizard.encryptionHint().contains("so that one must be a Bitferry volume"), wizard.encryptionHint());
        runFx(() -> wizard.selectOperation("replicate"));
        assertTrue(wizard.encryptionHint().startsWith("The files are stored encrypted in the destination"), wizard.encryptionHint());
        assertTrue(wizard.encryptionHint().contains("so the source must be a Bitferry volume"), wizard.encryptionHint());
        runFx(() -> none.setSelected(true));
        // Encrypt/decrypt add the password step; none drops it
        assertEquals(List.of("Operation", "Encryption", "Source", "Destination", "Execute", "Finish"), wizard.steps());
        runFx(() -> encrypt.setSelected(true));
        assertEquals(List.of("Operation", "Encryption", "Source", "Destination", "Password", "Execute", "Finish"), wizard.steps());
        assertEquals("encrypt", wizard.encryption());
        assertEquals("@default", wizard.profile());
        runFx(() -> decrypt.setSelected(true));
        assertEquals(List.of("Operation", "Encryption", "Source", "Destination", "Password", "Execute", "Finish"), wizard.steps());
        assertEquals("decrypt", wizard.encryption());
        assertEquals("@default", wizard.profile());
        runFx(() -> none.setSelected(true));
        assertEquals(List.of("Operation", "Encryption", "Source", "Destination", "Execute", "Finish"), wizard.steps());
        assertNull(wizard.encryption());
        // The choice survives the switch between the sync goals, not to a restic one
        runFx(() -> encrypt.setSelected(true));
        runFx(() -> wizard.selectOperation("equalize"));
        assertTrue(encrypt.isSelected());
        runFx(() -> wizard.selectOperation("backup"));
        assertFalse(encrypt.isSelected());
        assertTrue(none.isSelected());
        assertFalse(wizard.offersEncryption());
    }

    @Test
    void encryptedSyncNeedsTheSourceVolume() throws Exception {
        TaskWizardController wizard = load();
        Path plain = Files.createTempDirectory("bitferry-wizard-crypt-src");
        RadioButton none = field(wizard, "cryptNoneChoice");
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(() -> encrypt.setSelected(true));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, "local:" + plain));
        // The password is kept in the source volume: the folder is offered to become one
        assertTrue(wizard.offersVolume());
        BitferryError err = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(err.getMessage().contains("An encrypted sync keeps its password in the source volume"), err.getMessage());
        assertEquals(2, wizard.stepIndex());
        // Without the encryption the same folder would do (the volume may sit at the other end)
        runFx(wizard::back);
        runFx(() -> none.setSelected(true));
        runFx(wizard::next);
        assertFalse(wizard.offersVolume());
        runFx(wizard::next);
        assertEquals(3, wizard.stepIndex());
    }

    @Test
    void encryptedSyncCarriesTheCryptMode() throws Exception {
        Path destination = Files.createTempDirectory("bitferry-wizard-encrypted");
        TaskWizardController wizard = load();
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(() -> encrypt.setSelected(true));
        runFx(wizard::next);
        assertTrue(wizard.locationIntro().startsWith("Select the folder that holds the files to copy. It must be a Bitferry volume"),
            wizard.locationIntro());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        assertTrue(wizard.locationIntro().contains("They are stored encrypted there"), wizard.locationIntro());
        runFx(() -> setLocation(wizard, destination.toString()));
        runFx(wizard::next);
        assertEquals(4, wizard.stepIndex());
        assertEquals("Encryption password", wizard.passwordTitle());
        assertTrue(wizard.passwordIntro().startsWith("Choose the password that encrypts the files written to the destination."),
            wizard.passwordIntro());
        BitferryError empty = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("Enter the encryption password", empty.getMessage());
        runFx(() -> setPassword(wizard, "crypt-secret", "crypt-secret"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        // The draft carries what the CLI's -e does on top of the operation defaults
        assertEquals("encrypt", wizard.encryption());
        assertEquals("@default", wizard.profile());
        assertEquals("crypt-secret", wizard.password());
        assertEquals("", wizard.salt());
        Task candidate = Dialogs.buildCandidateTask(context, wizard, null);
        assertInstanceOf(Replicate.class, candidate);
        Rclone rclone = (Rclone) candidate;
        assertEquals("encrypt", rclone.encryption().operation());
        assertEquals(Rclone.PROFILE.get("default"), rclone.encryption().options());
        assertEquals("crypt-secret", rclone.encryption().password());
        // The password goes to the vault of the unencrypted end: the source volume
        assertEquals(volume, rclone.vaultVolume());
        // The backend command places the crypt remote against the destination
        List<String> command = candidate.commands().getFirst();
        assertTrue(command.contains("--crypt-remote"), command.toString());
        assertEquals(Bitferry.canonicalize(destination).toString(), command.get(command.size() - 3));
        assertEquals(":crypt:", command.getLast());
    }

    @Test
    void encryptedTwoWaySyncKeepsItsDirectoryWording() throws Exception {
        TaskWizardController wizard = load();
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        runFx(() -> wizard.selectOperation("equalize"));
        runFx(wizard::next);
        runFx(() -> encrypt.setSelected(true));
        assertEquals(List.of("Operation", "Encryption", "One directory", "Another directory", "Password", "Execute", "Finish"), wizard.steps());
        runFx(wizard::next);
        assertEquals("Where is one of the directories?", wizard.locationTitle());
        assertTrue(wizard.locationIntro().contains("The other one holds its files encrypted"), wizard.locationIntro());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":here"));
        runFx(wizard::next);
        assertEquals("Which is the other directory?", wizard.locationTitle());
        assertTrue(wizard.locationIntro().contains("Its files are stored encrypted"), wizard.locationIntro());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":there"));
        runFx(wizard::next);
        assertEquals("Encryption password", wizard.passwordTitle());
        assertTrue(wizard.passwordIntro().startsWith("Choose the password that encrypts the files written to the other directory."),
            wizard.passwordIntro());
        runFx(() -> setPassword(wizard, "crypt-secret", "crypt-secret"));
        runFx(wizard::next);
        Task candidate = Dialogs.buildCandidateTask(context, wizard, null);
        assertInstanceOf(Equalize.class, candidate);
        assertEquals("encrypt", ((Rclone) candidate).encryption().operation());
        assertEquals(volume, candidate.vaultVolume());
    }

    @Test
    void encryptedSyncWarnsAboutTheFilesAlreadyAtTheDestination() throws Exception {
        TaskWizardController wizard = load();
        Path occupied = Files.createTempDirectory("bitferry-wizard-crypt-occupied");
        Files.writeString(occupied.resolve("old.txt"), "x");
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        // The plain two-way sync merges whatever is there; the encrypted one can read only
        // what the same password encrypted
        runFx(() -> wizard.selectOperation("equalize"));
        runFx(wizard::next);
        runFx(() -> encrypt.setSelected(true));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":here"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, occupied.toString()));
        assertTrue(wizard.warnsAboutDeletion());
        assertEquals("This folder already holds files. The task can use only those encrypted with the same password - "
            + "empty the folder otherwise.", ((Label) field(wizard, "deletionNote")).getText());
    }

    @Test
    void encryptedSyncCreatedThroughTheShellEncryptsOnTheFirstRun() throws Exception {
        Assumptions.assumeTrue(available("rclone"), "rclone not available");

        Path destination = Files.createTempDirectory("bitferry-wizard-crypt");
        AppContext owner = new AppContext();
        Volume e2eVolume = Volume.create(owner.manager(), Files.createTempDirectory("bitferry-wizard-crypt-src").resolve("volume"));
        Path data = e2eVolume.root().resolve("data");
        Files.createDirectories(data);
        Files.writeString(data.resolve("hello.txt"), "plain text");
        List<Alert> alerts = new ArrayList<>();
        Dialogs.alertSink = alerts::add;

        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "One-way sync", ":" + e2eVolume.tag() + ":data", destination.toString(), "wizard-secret", true);
            return Optional.of(TaskWizard.FINISH);
        };
        runFx(() -> Dialogs.newTaskWizard(owner, new LogController(), () -> false));
        owner.operations().submit(() -> null).get(30, TimeUnit.SECONDS);

        assertTrue(alerts.isEmpty(), () -> "no alert expected: " + alerts);
        Manager restored = new Manager().restore(e2eVolume.root());
        Task created = restored.tasks().values().stream().filter(t -> t instanceof Rclone).findFirst()
            .orElseThrow(() -> new AssertionError("the sync task was not stored"));
        assertEquals("encrypt", ((Rclone) created).encryption().operation());
        // The password was published to the vault of the source volume
        assertEquals("wizard-secret", ((Rclone) created).encryption().password());
        // The first run stores the files encrypted: unreadable without the password
        List<String> output = new ArrayList<>();
        Task task = owner.manager().tasks().get(created.tag());
        Task.Outcome outcome = owner.operations().submit(() -> task.process(output::add)).get(60, TimeUnit.SECONDS);
        assertEquals(Task.Outcome.SUCCESS, outcome, () -> String.join("\n", output));
        try (var stream = Files.list(destination)) {
            assertTrue(stream.noneMatch(entry -> entry.getFileName().toString().equals("hello.txt")), "the name must be encrypted");
        }
        assertEquals("hello.txt", cryptListing(destination, "wizard-secret"));
        assertEquals("", cryptListing(destination, "another-secret"));
    }

    @Test
    void encryptedTwoWaySyncCreatedThroughTheShellCarriesChangesAcross() throws Exception {
        Assumptions.assumeTrue(available("rclone"), "rclone not available");

        Path other = Files.createTempDirectory("bitferry-wizard-crypt-2way");
        AppContext owner = new AppContext();
        Volume e2eVolume = Volume.create(owner.manager(), Files.createTempDirectory("bitferry-wizard-crypt-2way-src").resolve("volume"));
        Path data = e2eVolume.root().resolve("data");
        Files.createDirectories(data);
        Files.writeString(data.resolve("first.txt"), "one");
        List<Alert> alerts = new ArrayList<>();
        Dialogs.alertSink = alerts::add;

        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "Two-way sync", ":" + e2eVolume.tag() + ":data", other.toString(), "wizard-secret", true);
            return Optional.of(TaskWizard.FINISH);
        };
        runFx(() -> Dialogs.newTaskWizard(owner, new LogController(), () -> false));
        owner.operations().submit(() -> null).get(30, TimeUnit.SECONDS);
        assertTrue(alerts.isEmpty(), () -> "no alert expected: " + alerts);

        Task task = owner.manager().tasks().values().stream().filter(t -> t instanceof Equalize).findFirst()
            .orElseThrow(() -> new AssertionError("the two-way sync task was not registered"));
        // The first run merges the directories: the other one receives the file, encrypted
        List<String> output = new ArrayList<>();
        Task.Outcome first = owner.operations().submit(() -> task.process(output::add)).get(60, TimeUnit.SECONDS);
        assertEquals(Task.Outcome.SUCCESS, first, () -> String.join("\n", output));
        assertEquals("first.txt", cryptListing(other, "wizard-secret"));
        try (var stream = Files.list(other)) {
            assertTrue(stream.noneMatch(entry -> entry.getFileName().toString().equals("first.txt")), "the name must be encrypted");
        }
        // A file added to the first directory is carried over by the next run
        Files.writeString(data.resolve("second.txt"), "two");
        Task.Outcome second = owner.operations().submit(() -> task.process(output::add)).get(60, TimeUnit.SECONDS);
        assertEquals(Task.Outcome.SUCCESS, second, () -> String.join("\n", output));
        assertEquals(List.of("first.txt", "second.txt"), List.of(cryptListing(other, "wizard-secret").split("\\R")));
    }

    @Test
    void decryptingSyncRequiresSourceVolumeNonEmptySourceAndDestinationVolume() throws Exception {
        TaskWizardController wizard = load();
        Path plainSrc = Files.createTempDirectory("bitferry-wizard-decrypt-plain-src");
        Files.writeString(plainSrc.resolve("enc.bin"), "x");
        Path plainDst = Files.createTempDirectory("bitferry-wizard-decrypt-plain-dst");
        Path emptyVolSrc = volume.root().resolve("empty-crypt");
        Files.createDirectories(emptyVolSrc);
        Path populatedVolSrc = volume.root().resolve("populated-crypt");
        Files.createDirectories(populatedVolSrc);
        Files.writeString(populatedVolSrc.resolve("enc.bin"), "x");

        RadioButton decrypt = field(wizard, "cryptDecryptChoice");
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(() -> decrypt.setSelected(true));
        runFx(wizard::next);

        // Plain source folder: rejected because absent disk must make task stale rather than empty
        runFx(() -> setLocation(wizard, "local:" + plainSrc));
        assertTrue(wizard.offersVolume());
        BitferryError srcVolErr = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(srcVolErr.getMessage().contains("encrypted source to be a Bitferry volume"), srcVolErr.getMessage());

        // Empty volume source: rejected because conform() needs files to verify the password
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":empty-crypt"));
        assertFalse(wizard.offersVolume());
        Label emptySourceNote = field(wizard, "emptySourceNote");
        assertTrue(emptySourceNote.isVisible());
        BitferryError emptyErr = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(emptyErr.getMessage().contains("empty"), emptyErr.getMessage());

        // Non-empty volume source passes
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":populated-crypt"));
        assertFalse(emptySourceNote.isVisible());
        runFx(wizard::next);
        assertEquals(3, wizard.stepIndex());

        // Destination must also be a Bitferry volume (the password vault lives there)
        runFx(() -> setLocation(wizard, "local:" + plainDst));
        assertTrue(wizard.offersVolume());
        BitferryError dstVolErr = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertTrue(dstVolErr.getMessage().contains("destination volume"), dstVolErr.getMessage());
    }

    @Test
    void decryptingSyncCarriesTheCryptMode() throws Exception {
        Path encDir = volume.root().resolve("enc-src");
        Files.createDirectories(encDir);
        Files.writeString(encDir.resolve("cipher"), "x");

        TaskWizardController wizard = load();
        RadioButton decrypt = field(wizard, "cryptDecryptChoice");
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(() -> decrypt.setSelected(true));
        runFx(wizard::next);
        assertEquals("Where are the encrypted files now?", wizard.locationTitle());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":enc-src"));
        runFx(wizard::next);
        assertEquals("Where should the decrypted files go?", wizard.locationTitle());
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":dec-dst"));
        runFx(wizard::next);
        assertEquals("Decryption password", wizard.passwordTitle());
        assertTrue(wizard.passwordIntro().startsWith("Enter the password that decrypts the files in the source."),
            wizard.passwordIntro());
        runFx(() -> setPassword(wizard, "crypt-secret", "crypt-secret"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        assertEquals("decrypt", wizard.encryption());
        assertEquals("@default", wizard.profile());
        assertEquals("crypt-secret", wizard.password());
        assertEquals("", wizard.salt());

        Task candidate = Dialogs.buildCandidateTask(context, wizard, null);
        assertInstanceOf(Replicate.class, candidate);
        Rclone rclone = (Rclone) candidate;
        assertEquals("decrypt", rclone.encryption().operation());
        assertEquals(volume, rclone.vaultVolume());
        List<String> command = candidate.commands().getFirst();
        assertTrue(command.contains("--crypt-remote"), command.toString());
        assertEquals(":crypt:", command.get(command.size() - 2));
    }

    @Test
    void saltEntriesAppearOnlyForEncryptedSyncsAndValidateMatch() throws Exception {
        TaskWizardController wizard = load();
        PasswordField saltField = field(wizard, "salt");
        PasswordField saltConfirmField = field(wizard, "saltConfirm");

        // Restic backup hides salt entries
        runFx(() -> wizard.selectOperation("backup"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        Path repo = Files.createTempDirectory("bitferry-wizard-nosalt-repo");
        runFx(() -> setLocation(wizard, repo.toString()));
        runFx(wizard::next);
        assertFalse(saltField.isVisible());
        assertFalse(saltConfirmField.isVisible());

        // Encrypted sync shows salt entries and rejects mismatch
        runFx(wizard::back);
        runFx(wizard::back);
        runFx(wizard::back);
        RadioButton encrypt = field(wizard, "cryptEncryptChoice");
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(() -> encrypt.setSelected(true));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":enc"));
        runFx(wizard::next);
        assertTrue(saltField.isVisible());
        assertTrue(saltConfirmField.isVisible());
        runFx(() -> setPassword(wizard, "main-pass", "main-pass"));
        runFx(() -> setSalt(wizard, "my-salt", "other-salt"));
        BitferryError mismatch = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("The salts do not match", mismatch.getMessage());

        runFx(() -> setSalt(wizard, "my-salt", "my-salt"));
        runFx(wizard::next);
        runFx(wizard::next);
        assertTrue(wizard.isLast());
        assertEquals("my-salt", wizard.salt());
        Rclone rclone = (Rclone) Dialogs.buildCandidateTask(context, wizard, null);
        assertEquals("my-salt", rclone.encryption().password2());
        assertEquals("my-salt", Passwords.rcloneReveal(rclone.processEnvironment().get("RCLONE_CRYPT_PASSWORD2")));
    }

    @Test
    void decryptingSyncAndCustomSaltRoundTripThroughTheShell() throws Exception {
        Assumptions.assumeTrue(available("rclone"), "rclone not available");

        AppContext owner = new AppContext();
        Volume srcVol = Volume.create(owner.manager(), Files.createTempDirectory("bitferry-wizard-salt-src").resolve("volume"));
        Volume dstVol = Volume.create(owner.manager(), Files.createTempDirectory("bitferry-wizard-salt-dst").resolve("volume"));
        Path plainDir = srcVol.root().resolve("plain");
        Files.createDirectories(plainDir);
        Files.writeString(plainDir.resolve("secret.txt"), "hello salted world");

        Path encDir = dstVol.root().resolve("encrypted");
        Files.createDirectories(encDir);

        // 1. Encrypt with custom salt through the wizard
        List<Alert> alerts = new ArrayList<>();
        Dialogs.alertSink = alerts::add;
        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "One-way sync", ":" + srcVol.tag() + ":plain", ":" + dstVol.tag() + ":encrypted",
                "wizard-pass", "encrypt", "wizard-salt");
            return Optional.of(TaskWizard.FINISH);
        };
        runFx(() -> Dialogs.newTaskWizard(owner, new LogController(), () -> false));
        owner.operations().submit(() -> null).get(30, TimeUnit.SECONDS);
        assertTrue(alerts.isEmpty(), () -> "no alert expected: " + alerts);

        Task encTask = owner.manager().tasks().values().stream().filter(t -> t instanceof Replicate).findFirst()
            .orElseThrow();
        List<String> encOut = new ArrayList<>();
        assertEquals(Task.Outcome.SUCCESS, owner.operations().submit(() -> encTask.process(encOut::add)).get(60, TimeUnit.SECONDS),
            () -> String.join("\n", encOut));
        assertEquals("secret.txt", cryptListing(encDir, "wizard-pass", "wizard-salt"));
        assertEquals("", cryptListing(encDir, "wizard-pass", null));

        // 2. Decrypt with wrong password/salt through the wizard is rejected by conform()
        Path decDir = srcVol.root().resolve("decrypted");
        Files.createDirectories(decDir);
        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "One-way sync", ":" + dstVol.tag() + ":encrypted", ":" + srcVol.tag() + ":decrypted",
                "wizard-pass", "decrypt", "wrong-salt");
            ((Button) dialog.getDialogPane().lookupButton(TaskWizard.FINISH)).fire();
            return Optional.of(ButtonType.CANCEL);
        };
        runFx(() -> Dialogs.newTaskWizard(owner, new LogController(), () -> false));
        owner.operations().submit(() -> null).get(30, TimeUnit.SECONDS);
        assertFalse(alerts.isEmpty(), "wrong salt on decrypt must alert at finish");
        alerts.clear();

        // 3. Decrypt with matching password + custom salt succeeds and restores the file
        TaskWizard.dialogPrompter = dialog -> {
            walk(dialog, "One-way sync", ":" + dstVol.tag() + ":encrypted", ":" + srcVol.tag() + ":decrypted",
                "wizard-pass", "decrypt", "wizard-salt");
            return Optional.of(TaskWizard.FINISH);
        };
        runFx(() -> Dialogs.newTaskWizard(owner, new LogController(), () -> false));
        owner.operations().submit(() -> null).get(30, TimeUnit.SECONDS);
        assertTrue(alerts.isEmpty(), () -> "no alert expected: " + alerts);

        Task decTask = owner.manager().tasks().values().stream()
            .filter(t -> t instanceof Rclone r && "decrypt".equals(r.encryption().operation()))
            .findFirst().orElseThrow();
        List<String> decOut = new ArrayList<>();
        assertEquals(Task.Outcome.SUCCESS, owner.operations().submit(() -> decTask.process(decOut::add)).get(60, TimeUnit.SECONDS),
            () -> String.join("\n", decOut));
        assertEquals("hello salted world", Files.readString(decDir.resolve("secret.txt")));
    }

    @Test
    void massRunPageControlsManualFlag() throws Exception {
        TaskWizardController wizard = load();
        RadioButton include = field(wizard, "massRunIncludeChoice");
        RadioButton manualOnly = field(wizard, "massRunManualChoice");

        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":data"));
        runFx(wizard::next);
        runFx(() -> setLocation(wizard, ":" + volume.tag() + ":copy"));
        runFx(wizard::next);

        assertTrue(include.isSelected());
        assertFalse(wizard.manual());
        runFx(() -> manualOnly.setSelected(true));
        assertTrue(wizard.manual());
        runFx(wizard::next);
        assertTrue(wizard.isLast());

        Task candidate = Dialogs.buildCandidateTask(context, wizard, null);
        assertTrue(candidate.isManual());
    }

    @Test
    void wizardChainsEncryptedEndpointAndBorrowsPasswordAndSalt() throws Exception {
        Volume chainVol = Volume.create(manager, Files.createTempDirectory("bitferry-wizard-chain-vol").resolve("volume"));
        Path encDir = chainVol.root().resolve("wiz-chain-enc");
        Files.createDirectories(encDir);
        Files.writeString(encDir.resolve("cipher"), "x");

        Replicate donor = new Replicate(manager,
            Endpoints.parse(manager, ":" + chainVol.tag() + ":wiz-chain-src"),
            Endpoints.parse(manager, ":" + chainVol.tag() + ":wiz-chain-enc"),
            null, List.of(), List.of());
        donor.encrypt("wiz-pass", "wiz-salt", Rclone.Encryption.options("@default"), false);
        manager.registerTask(donor);

        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next); // on SOURCE step with default "Do not encrypt"

        Dialogs.chainPrompter = choices -> choices.stream()
            .filter(c -> c.donor() == donor && c.donorSide() == org.bitferry.endpoint.EndpointChain.Side.DESTINATION)
            .findFirst();
        runFx(() -> invoke(wizard, "onChainLocation"));

        assertEquals(":" + chainVol.tag() + ":wiz-chain-enc", wizard.source());
        assertEquals("decrypt", wizard.encryption());
        assertEquals("wiz-pass", wizard.password());
        assertEquals("wiz-salt", wizard.salt());
        assertEquals(List.of("Operation", "Encryption", "Source", "Destination", "Password", "Execute", "Finish"), wizard.steps());
    }

    @Test
    void relativePathsNameNoLocation() throws Exception {
        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        // The engine would resolve these against the working directory of the process: a
        // task must not end up bound to wherever the launcher happened to start
        for (String typed : List.of("local:", "local:.", "local:relative/dir", "::relative", ".")) {
            runFx(() -> setLocation(wizard, typed));
            assertEquals("This location is not recognized - select a folder with Browse.", wizard.locationNote(), typed);
            assertFalse(wizard.canAdvance(), typed);
            assertEquals(typed, wizard.source(), typed);
        }
    }

    @Test
    void explicitLocalPathInsideAVolumeAttachesToIt() throws Exception {
        TaskWizardController wizard = load();
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        Path data = volume.root().resolve("data");
        // The same folder is the volume's whichever form it is typed in: the wizard keeps
        // no forced-local binding, and a task bound to a plain path would lose the
        // position independence the volume gives
        runFx(() -> setLocation(wizard, "local:" + data));
        assertEquals("Inside volume " + volume.tag() + " (" + volume.root() + "), folder: data", wizard.locationNote());
        assertEquals(":" + volume.tag() + ":data", wizard.source());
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
            assertEquals(TaskFormController.endpointSpecifier(owner.manager(), plain), wizard.source());
            assertTrue(wizard.source().startsWith(":") && wizard.source().endsWith(":"), wizard.source());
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
            walk(dialog, "Backup", ":" + e2eVolume.tag() + ":data", repository.toString(), "wizard-secret", false);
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
            walk(dialog, "Backup", ":" + volume.tag() + ":data", repository.toString(), "wrong-password", false);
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
        runFx(() -> wizard.selectOperation("replicate"));
        runFx(wizard::next);
        runFx(wizard::next);
        // The forms are invalid for their platform's Path parser. The text listener must
        // turn them into an ordinary unrecognized location, not an FX exception. The FX
        // text control drops the NUL, so on this side the entry keeps the bare local:
        // prefix - itself no location, as nothing may resolve against the working directory.
        String malformed = "local:" + (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows") ? "\"" : "\0");
        runFx(() -> setLocation(wizard, malformed));
        TextField entry = field(wizard, "locationEntry");
        assertEquals("This location is not recognized - select a folder with Browse.", wizard.locationNote());
        assertFalse(wizard.canAdvance());
        assertEquals(entry.getText(), wizard.source());
        BitferryError error = assertThrows(BitferryError.class, () -> runFx(wizard::next));
        assertEquals("This location is not recognized - select a folder with Browse.", error.getMessage());
        assertEquals(2, wizard.stepIndex());
        // The parser's own rejection of the NUL never escapes either
        assertNull(invoke(wizard, "resolve", "local:\0"));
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
                Label problem = descendant(dialog.getDialogPane().getContent(), "validationProblem");
                assertEquals("The passwords do not match", problem.getText());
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
                assertEquals(4, wizard.stepIndex(), "Mass run step follows Password");
                assertFalse(next.isDisable());
                next.fire();
                assertTrue(wizard.isLast());
                assertFalse(next.isVisible());
                assertFalse(next.isManaged());
                assertTrue(finish.isVisible());
                assertTrue(finish.isDefaultButton());
                back.fire();
                assertEquals(4, wizard.stepIndex());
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

    private static void setSalt(TaskWizardController wizard, String salt, String confirmation) {
        PasswordField entered = field(wizard, "salt");
        PasswordField repeated = field(wizard, "saltConfirm");
        entered.setText(salt);
        repeated.setText(confirmation);
    }

    private static void walk(Dialog<ButtonType> dialog, String operation, String source, String destination, String password,
                             boolean encrypt) {
        walk(dialog, operation, source, destination, password, encrypt ? "encrypt" : null, null);
    }

    /// Walk the pages of the shown wizard the way the user does: choose the
    /// operation, select the encryption mode when the goal offers it, type the two
    /// locations, type the password (and optional salt) - the pages advance through
    /// the Next button, whose filter validates each page exactly as in the real dialog.
    private static void walk(Dialog<ButtonType> dialog, String operation, String source, String destination, String password,
                             String cryptMode, String salt) {
        Node root = dialog.getDialogPane().getContent();
        Button next = (Button) dialog.getDialogPane().lookupButton(TaskWizard.NEXT);
        VBox choices = descendant(root, "operationChoices");
        choices.getChildren().stream()
            .filter(RadioButton.class::isInstance).map(RadioButton.class::cast)
            .filter(radio -> radio.getText().startsWith(operation))
            .findFirst().orElseThrow().setSelected(true);
        next.fire();
        // The encryption page shows for the sync goals only
        Node encryptionPage = descendant(root, "encryptionPage");
        if (encryptionPage != null) {
            String targetId = "encrypt".equals(cryptMode) ? "cryptEncryptChoice"
                : "decrypt".equals(cryptMode) ? "cryptDecryptChoice" : "cryptNoneChoice";
            RadioButton choice = descendant(root, targetId);
            choice.setSelected(true);
            next.fire();
        }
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
            if (salt != null) {
                PasswordField saltField = descendant(root, "salt");
                PasswordField saltConfirmField = descendant(root, "saltConfirm");
                saltField.setText(salt);
                saltConfirmField.setText(salt);
            }
            next.fire();
        }
        // Mass run participation page (present for all operations)
        next.fire();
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

    private static Object invoke(Object target, String methodName, Object... args) {
        try {
            var method = target.getClass().getDeclaredMethod(methodName,
                Arrays.stream(args).map(Object::getClass).toArray(Class<?>[]::new));
            method.setAccessible(true);
            return method.invoke(target, args);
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

    /// The decrypted view of the folder as the rclone crypt remote lists it: what the
    /// password decrypts, one name per line, nothing when it decrypts none of it.
    private static String cryptListing(Path folder, String password) throws Exception {
        return cryptListing(folder, password, null);
    }

    private static String cryptListing(Path folder, String password, String salt) throws Exception {
        String rclone = System.getenv("RCLONE") != null && !System.getenv("RCLONE").isBlank() ? System.getenv("RCLONE") : "rclone";
        ProcessBuilder listing = new ProcessBuilder(rclone, "lsf", "--config",
            System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows") ? "NUL" : "/dev/null",
            "--crypt-remote", folder.toString(), ":crypt:");
        listing.environment().put("RCLONE_CRYPT_PASSWORD", Passwords.rcloneObscure(password));
        if (salt != null && !salt.isEmpty()) {
            listing.environment().put("RCLONE_CRYPT_PASSWORD2", Passwords.rcloneObscure(salt));
        }
        Process process = listing.start();
        String listed = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        process.waitFor();
        return listed;
    }

    @Test
    void restoreWizardAdvancesAfterSelectingSourceWithOfflineBackupVolumePresent() throws Exception {
        Path repository = Files.createTempDirectory("bitferry-wizard-restore-offline");
        Backup staleBackup = new Backup(manager, Endpoints.parse(manager, ":" + volume.tag() + ":data"),
            new VolumeEndpoint(manager, "deadbeef", "repo"), "secret", null, null, null, null, null, null, List.of(), false);
        manager.registerTask(staleBackup);
        try {
            TaskWizardController wizard = load();
            TaskWizard.dialogPrompter = dialog -> {
                dialog.setX(-10000);
                dialog.setY(-10000);
                dialog.show();
                try {
                    Button next = (Button) dialog.getDialogPane().lookupButton(TaskWizard.NEXT);
                    VBox choices = descendant(dialog.getDialogPane().getContent(), "operationChoices");
                    choices.getChildren().stream()
                        .filter(RadioButton.class::isInstance).map(RadioButton.class::cast)
                        .filter(radio -> radio.getText().startsWith("Restore"))
                        .findFirst().orElseThrow().setSelected(true);
                    next.fire();
                    assertEquals(1, wizard.stepIndex());
                    assertTrue(next.isDisable());

                    TextField location = descendant(dialog.getDialogPane().getContent(), "locationEntry");
                    location.setText("local:" + repository);
                    assertFalse(next.isDisable(), "Next must be enabled after selecting the restore repository");
                    next.fire();
                    assertEquals(2, wizard.stepIndex());
                    return Optional.empty();
                } finally {
                    dialog.hide();
                }
            };
            runFx(() -> assertTrue(TaskWizard.show(context, wizard).isEmpty()));
        } finally {
            manager.deregisterTask(staleBackup);
        }
    }
}
