package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.*;
import javafx.event.Event;
import javafx.fxml.*;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.VBox;
import javafx.scene.paint.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import java.util.prefs.Preferences;
import javafx.geometry.Orientation;

/// Tests for TasksController and its EndpointTableCell rendering in the global tasks list:
/// full paths for local and intact volume endpoints, smaller colored volume tags in front
/// of intact volume-relative full paths, and the usual :tag:path with colored tags for stale endpoints.
class TasksControllerTest {

    private static final CountDownLatch FX_READY = new CountDownLatch(1);
    private static AppContext context;
    private static Manager manager;
    private static Volume volume;
    private static Path localDir;

    @BeforeAll
    static void initFx() throws Exception {
        try {
            Platform.startup(FX_READY::countDown);
            if (!FX_READY.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("JavaFX failed to start");
            }
        } catch (IllegalStateException ignored) {
            // Already started by another test
        }

        CountDownLatch init = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                context = new AppContext();
                manager = context.manager();
                Path volRoot = Files.createTempDirectory("bitferry-tasks-vol");
                volume = Volume.create(manager, volRoot);
                localDir = Files.createTempDirectory("bitferry-tasks-local");
            } catch (Throwable t) {
                error.set(t);
            } finally {
                init.countDown();
            }
        });
        if (!init.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Init timed out");
        if (error.get() != null) throw new IllegalStateException("Init failed", error.get());
    }

    @AfterAll
    static void stopFx() {
    }

    @Test
    void rowFormatsEndpointsWithFullPathsForIntactAndUsualForStale() throws Exception {
        // 1. Intact task: local source -> intact volume destination
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":sub/dir"),
            null, List.of(), List.of());
        manager.commit(intactTask);

        TasksController.Row intactRow = new TasksController.Row(intactTask);
        assertEquals(localDir.toRealPath().toString(), intactRow.source.get(),
            "local endpoint should display full canonical path");
        String expectedDst = ":" + volume.tag() + ": " + volume.root().resolve("sub/dir").normalize();
        assertEquals(expectedDst, intactRow.destination.get(),
            "intact volume endpoint should show volume tag in front of the full resolved path");

        // 2. Stale task with unregistered volume
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "unregistered_vol", "stale/path"),
            Endpoints.parse(manager, "local:" + localDir),
            null, List.of(), List.of());

        TasksController.Row staleRow = new TasksController.Row(staleTask);
        assertEquals(":unregistered_vol: stale/path", staleRow.source.get(),
            "stale volume endpoint should display :tag: path");
        assertEquals(localDir.toRealPath().toString(), staleRow.destination.get());
    }

    @Test
    void endpointTableCellRendersIntactVolumeEndpointWithSmallerColoredTagAndFullPath() throws Exception {
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":data"),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(intactTask);

        onFx(() -> {
            // Test destination cell (intact volume endpoint)
            TasksController.EndpointTableCell destCell =
                new TasksController.EndpointTableCell(TasksController.Row::destinationEndpoint);
            destCell.update(row, row.destination.get());

            assertTrue(destCell.tagLabel().isVisible());
            assertEquals(":" + volume.tag() + ": ", destCell.tagLabel().getText());
            assertEquals(Color.web("#00838f"), destCell.tagLabel().getTextFill(),
                "intact volume tag should be colored cyan");
            assertTrue(destCell.tagLabel().getStyle().contains("-fx-font-size: 0.85em;"),
                "intact volume tag should have smaller font");
            assertEquals(volume.root().resolve("data").normalize().toString(), destCell.pathLabel().getText(),
                "path label should show the full resolved path");
            assertFalse(destCell.isStale());

            // Test source cell (local endpoint)
            TasksController.EndpointTableCell srcCell =
                new TasksController.EndpointTableCell(TasksController.Row::sourceEndpoint);
            srcCell.update(row, row.source.get());

            assertFalse(srcCell.tagLabel().isVisible(), "local endpoint should not show a volume tag");
            assertEquals(localDir.toRealPath().toString(), srcCell.pathLabel().getText(),
                "local endpoint should show full path");
        });
    }

    @Test
    void endpointTableCellRendersStaleVolumeEndpointWithColoredTagAndUsualSubpath() throws Exception {
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "missingvol", "backup"),
            Endpoints.parse(manager, "local:" + localDir),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(staleTask);

        onFx(() -> {
            TasksController.EndpointTableCell cell =
                new TasksController.EndpointTableCell(TasksController.Row::sourceEndpoint);
            cell.update(row, row.source.get());

            assertTrue(cell.tagLabel().isVisible());
            assertEquals(":missingvol: ", cell.tagLabel().getText(),
                "stale endpoint should have :tag: prefix with trailing space");
            assertEquals(Color.web("#c62828"), cell.tagLabel().getTextFill(),
                "stale volume tag should be colored red");
            assertEquals("backup", cell.pathLabel().getText(),
                "path label should show the usual subpath for stale volume");
            assertTrue(cell.isStale());
        });
    }

    @Test
    void endpointTableCellSelectionColors() throws Exception {
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":data"),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(intactTask);

        onFx(() -> {
            TasksController.EndpointTableCell cell =
                new TasksController.EndpointTableCell(TasksController.Row::destinationEndpoint);
            cell.update(row, row.destination.get());

            // Unselected
            cell.updateColors(false);
            assertEquals(Color.web("#00838f"), cell.tagLabel().getTextFill());
            assertEquals(Color.web("#222222"), cell.pathLabel().getTextFill());

            // Selected: the existing volume tag turns white like the path
            cell.updateColors(true);
            assertEquals(Color.WHITE, cell.tagLabel().getTextFill());
            assertEquals(Color.WHITE, cell.pathLabel().getTextFill());
        });
    }

    @Test
    void tasksControllerLoadsAndRefreshesWithTableCells() throws Exception {
        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
            loader.load();
            TasksController controller = loader.getController();
            controller.init(context, new LogController(), (tags, serve) -> {});
            controller.refresh(manager);
            assertNotNull(controller);
        });
    }

    @Test
    void perTaskButtonsDisableForStaleTasksExceptDelete() throws Exception {
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":buttons-intact"),
            null, List.of(), List.of());
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "missing_vol_for_buttons", "sub"),
            Endpoints.parse(manager, ":" + volume.tag() + ":buttons-stale"),
            null, List.of(), List.of());
        manager.registerTask(intactTask);
        manager.registerTask(staleTask);

        AtomicInteger runs = new AtomicInteger();
        boolean wasShowStale = context.showStale();
        context.showStale(true);
        try {
        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
            loader.load();
            TasksController controller = loader.getController();
            controller.init(context, new LogController(), (tags, serve) -> runs.incrementAndGet());
            controller.refresh(manager);

            @SuppressWarnings("unchecked")
            var table = (TableView<TasksController.Row>) field(controller, "table");
            var modify = (Button) field(controller, "modify");
            var execute = (Button) field(controller, "execute");
            var serve = (Button) field(controller, "serve");
            var repair = (Button) field(controller, "repair");
            var delete = (Button) field(controller, "delete");

            // No selection: all per-task buttons disabled
            table.getSelectionModel().clearSelection();
            assertTrue(modify.isDisable());
            assertTrue(execute.isDisable());
            assertTrue(serve.isDisable());
            assertTrue(repair.isDisable());
            assertTrue(delete.isDisable());

            // Intact selection: all per-task buttons enabled
            TasksController.Row intactRow = table.getItems().stream()
                .filter(r -> r.task == intactTask).findFirst().orElseThrow();
            table.getSelectionModel().select(intactRow);
            assertFalse(modify.isDisable());
            assertFalse(execute.isDisable());
            assertFalse(serve.isDisable());
            assertFalse(repair.isDisable());
            assertFalse(delete.isDisable());

            // Stale selection: execute/serve/repair disabled; modify and delete stay enabled
            TasksController.Row staleRow = table.getItems().stream()
                .filter(r -> r.task == staleTask).findFirst().orElseThrow();
            table.getSelectionModel().select(staleRow);
            assertFalse(modify.isDisable());
            assertTrue(execute.isDisable());
            assertTrue(serve.isDisable());
            assertTrue(repair.isDisable());
            assertFalse(delete.isDisable());

            // Handlers ignore stale selection if invoked directly
            var onExec = TasksController.class.getDeclaredMethod("onExecute");
            onExec.setAccessible(true);
            onExec.invoke(controller);
            var onServe = TasksController.class.getDeclaredMethod("onServe");
            onServe.setAccessible(true);
            onServe.invoke(controller);
            assertEquals(0, runs.get());

            // Locking actions disables modify and delete too; unlocking restores stale gating
            controller.setActionsDisabled(true);
            assertTrue(modify.isDisable());
            assertTrue(delete.isDisable());
            controller.setActionsDisabled(false);
            assertFalse(modify.isDisable());
            assertFalse(delete.isDisable());
            assertTrue(execute.isDisable());
        });
        } finally {
            context.showStale(wasShowStale);
        }
    }

    @Test
    void staleTasksVisibilityFollowsShowStaleFlag() throws Exception {
        AppContext localContext = new AppContext();
        Manager localManager = localContext.manager();
        Path volRoot = Files.createTempDirectory("bitferry-stale-vis-vol");
        Volume vol = Volume.create(localManager, volRoot);
        Task intactTask = new Copy(localManager,
            Endpoints.parse(localManager, "local:" + localDir),
            Endpoints.parse(localManager, ":" + vol.tag() + ":vis-intact"),
            null, List.of(), List.of());
        Task staleTask = new Replicate(localManager,
            new VolumeEndpoint(localManager, "missing_vol_vis", "sub"),
            Endpoints.parse(localManager, ":" + vol.tag() + ":vis-stale"),
            null, List.of(), List.of());
        localManager.registerTask(intactTask);
        localManager.registerTask(staleTask);

        var prefs = Preferences.userNodeForPackage(WindowSettings.class);
        String savedVerbose = prefs.get("verbose", null);
        String savedShowStale = prefs.get("showStale", null);
        try {
        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/main.fxml"));
            loader.load();
            MainController main = loader.getController();
            WindowSettings settings = WindowSettings.load();
            settings.setVerbose(false);
            settings.setShowStale(false);
            main.init(localContext, settings);

            TasksController tasksController = (TasksController) field(main, "tasksPaneController");
            tasksController.refresh(localManager);
            @SuppressWarnings("unchecked")
            var table = (TableView<TasksController.Row>) field(tasksController, "table");
            var verboseBox = (CheckBox) field(main, "verbose");
            var showStaleBox = (CheckBox) field(main, "showStale");
            var onVerbose = MainController.class.getDeclaredMethod("onVerbose");
            onVerbose.setAccessible(true);
            var onShowStale = MainController.class.getDeclaredMethod("onShowStale");
            onShowStale.setAccessible(true);

            // Default (non-verbose, showStale off): only the intact task is shown
            assertFalse(verboseBox.isSelected());
            assertFalse(showStaleBox.isSelected());
            assertEquals(List.of(intactTask.tag()), table.getItems().stream().map(r -> r.task.tag()).toList());

            // Toggling verbose on does NOT surface the stale task
            verboseBox.setSelected(true);
            onVerbose.invoke(main);
            assertTrue(localManager.verbose());
            assertEquals(List.of(intactTask.tag()), table.getItems().stream().map(r -> r.task.tag()).toList());

            // Toggling verbose off and showStale on surfaces the stale task immediately
            verboseBox.setSelected(false);
            onVerbose.invoke(main);
            assertFalse(localManager.verbose());
            showStaleBox.setSelected(true);
            onShowStale.invoke(main);
            assertTrue(localContext.showStale());
            assertEquals(2, table.getItems().size());
            assertTrue(table.getItems().stream().anyMatch(r -> r.task == staleTask));

            // Toggling showStale off hides the stale task again
            showStaleBox.setSelected(false);
            onShowStale.invoke(main);
            assertFalse(localContext.showStale());
            assertEquals(List.of(intactTask.tag()), table.getItems().stream().map(r -> r.task.tag()).toList());
        });
        } finally {
            if (savedVerbose == null) prefs.remove("verbose");
            else prefs.put("verbose", savedVerbose);
            if (savedShowStale == null) prefs.remove("showStale");
            else prefs.put("showStale", savedShowStale);
        }
    }

    @Test
    void selectedRowKeepsPlainPaletteWhileTheTableIsNotFocused() throws Exception {
        // Left unregistered: the rows go onto the table directly
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":data"),
            null, List.of(), List.of());
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "missingvol", "backup"),
            Endpoints.parse(manager, ":" + volume.tag() + ":stale"),
            null, List.of(), List.of());

        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
            Parent root = loader.load();
            TasksController controller = loader.getController();
            controller.init(context, new LogController(), (tags, serve) -> {});
            @SuppressWarnings("unchecked")
            var table = (TableView<TasksController.Row>) field(controller, "table");
            table.getItems().setAll(new TasksController.Row(intactTask), new TasksController.Row(staleTask));
            // No window: the table never gains focus, so its selected row sits on
            // the light grey bar, where only the plain palette stays readable
            Scene scene = new Scene(root, 980, 160);
            scene.getRoot().applyCss();
            scene.getRoot().layout();
            table.getSelectionModel().select(1);
            scene.getRoot().applyCss();
            scene.getRoot().layout();
            assertFalse(table.isFocused());

            TasksController.EndpointTableCell source = endpointCell(table, field(controller, "sourceColumn"), 1);
            TasksController.EndpointTableCell destination = endpointCell(table, field(controller, "destinationColumn"), 1);
            assertTrue(source.getTableRow().isSelected());
            // The stale source tag keeps the plain red, the intact destination tag the plain cyan
            assertEquals(":missingvol: ", source.tagLabel().getText());
            assertEquals(Color.web("#c62828"), source.tagLabel().getTextFill());
            assertEquals(Color.web("#222222"), source.pathLabel().getTextFill());
            assertEquals(":" + volume.tag() + ": ", destination.tagLabel().getText());
            assertEquals(Color.web("#00838f"), destination.tagLabel().getTextFill());
            assertEquals(Color.web("#222222"), destination.pathLabel().getTextFill());
            assertFalse(TasksController.onSelectionBar(source));
            // ...and the stale status its plain red
            Label status = (Label) tableCell(table, field(controller, "statusColumn"), 1).getGraphic();
            assertEquals(Color.web("#c62828"), status.getTextFill());
        });
    }

    @Test
    void statusPaletteContrastsOnTheSelectionBar() {
        assertEquals(Color.web("#2e7d32"), TasksController.statusColor(true, false));
        assertEquals(Color.web("#c62828"), TasksController.statusColor(false, false));
        // The plain extremes for a selected row of a focused table
        assertEquals(Color.WHITE, TasksController.statusColor(true, true));
        assertEquals(Color.BLACK, TasksController.statusColor(false, true));
    }

    @Test
    void enterEditsTheSelectedTaskAndInsertStartsTheWizard() throws Exception {
        Task task = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":keys"),
            null, List.of(), List.of());
        manager.registerTask(task);
        List<String> taskDialogs = new ArrayList<>();
        List<String> wizardDialogs = new ArrayList<>();
        Function<Dialog<ButtonType>, Optional<ButtonType>> taskPrompter = Dialogs.taskDialogPrompter;
        Function<Dialog<ButtonType>, Optional<ButtonType>> wizardPrompter = TaskWizard.dialogPrompter;
        Dialogs.taskDialogPrompter = dialog -> {
            taskDialogs.add(dialog.getTitle());
            return Optional.empty();
        };
        TaskWizard.dialogPrompter = dialog -> {
            wizardDialogs.add(dialog.getTitle());
            return Optional.empty();
        };
        try {
            onFx(() -> {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
                Parent root = loader.load();
                TasksController controller = loader.getController();
                controller.init(context, new LogController(), (tags, serve) -> {});
                controller.refresh(manager);
                @SuppressWarnings("unchecked")
                var table = (TableView<TasksController.Row>) field(controller, "table");
                // The main window carries a default Execute button: reproduced here to
                // prove the edit key does not reach it
                Button executeAll = new Button("Execute");
                executeAll.setDefaultButton(true);
                AtomicInteger defaultFired = new AtomicInteger();
                executeAll.setOnAction(e -> defaultFired.incrementAndGet());
                VBox pane = new VBox(executeAll, root);
                Scene scene = new Scene(pane, 980, 400);
                pane.applyCss();
                pane.layout();
                // A scene copies a key event while dispatching it, so the keys are judged
                // by their effects: the dialogs requested and the default button fired

                // Nothing selected (the table picks its first row on the first layout by
                // itself): Enter is left to the window, as before
                table.getSelectionModel().clearSelection();
                Event.fireEvent(table, key(KeyCode.ENTER));
                assertEquals(1, defaultFired.get(), "an unconsumed Enter fires the default button");
                assertTrue(taskDialogs.isEmpty());

                // Selected: Enter edits the task instead, keeping the key from the default button
                TasksController.Row row = table.getItems().stream()
                    .filter(r -> r.task == task).findFirst().orElseThrow();
                table.getSelectionModel().select(row);
                Event.fireEvent(table, key(KeyCode.ENTER));
                assertEquals(List.of("Modify task " + task.tag()), taskDialogs);
                assertEquals(1, defaultFired.get(), "the editing Enter must not fire the default button");

                // Insert starts the new task wizard
                Event.fireEvent(table, key(KeyCode.INSERT));
                assertEquals(List.of("New task"), wizardDialogs);

                // A run in progress: neither key acts (like the disabled buttons), while
                // the selected row still keeps Enter from the default button
                controller.setActionsDisabled(true);
                Event.fireEvent(table, key(KeyCode.ENTER));
                Event.fireEvent(table, key(KeyCode.INSERT));
                assertEquals(1, taskDialogs.size());
                assertEquals(1, wizardDialogs.size());
                assertEquals(1, defaultFired.get(), "a selected row keeps Enter whatever the lock");
            });
        } finally {
            Dialogs.taskDialogPrompter = taskPrompter;
            TaskWizard.dialogPrompter = wizardPrompter;
        }
    }

    @Test
    void deleteShortcutInvokesConfirmationWithCancelAsDefault() throws Exception {
        Task task = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":delkey"),
            null, List.of(), List.of());
        manager.registerTask(task);

        List<String> titles = new ArrayList<>();
        List<Boolean> okDefaults = new ArrayList<>();
        List<Boolean> cancelDefaults = new ArrayList<>();
        Function<Alert, Optional<ButtonType>> origPrompter = Dialogs.dialogPrompter;
        Dialogs.dialogPrompter = alert -> {
            titles.add(alert.getTitle());
            okDefaults.add(((Button) alert.getDialogPane().lookupButton(ButtonType.OK)).isDefaultButton());
            cancelDefaults.add(((Button) alert.getDialogPane().lookupButton(ButtonType.CANCEL)).isDefaultButton());
            return Optional.of(ButtonType.CANCEL);
        };
        try {
            onFx(() -> {
                // 1. Tasks table Delete shortcut
                FXMLLoader tasksLoader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
                tasksLoader.load();
                TasksController tasksController = tasksLoader.getController();
                tasksController.init(context, new LogController(), (tags, serve) -> {});
                tasksController.refresh(manager);
                @SuppressWarnings("unchecked")
                var tasksTable = (TableView<TasksController.Row>) field(tasksController, "table");

                tasksTable.getSelectionModel().clearSelection();
                Event.fireEvent(tasksTable, key(KeyCode.DELETE));
                assertTrue(titles.isEmpty(), "Delete with no selection must do nothing");

                TasksController.Row taskRow = tasksTable.getItems().stream()
                    .filter(r -> r.task == task).findFirst().orElseThrow();
                tasksTable.getSelectionModel().select(taskRow);
                Event.fireEvent(tasksTable, key(KeyCode.DELETE));
                assertEquals(List.of("Delete task"), titles);
                assertEquals(List.of(false), okDefaults);
                assertEquals(List.of(true), cancelDefaults);

                tasksController.setActionsDisabled(true);
                Event.fireEvent(tasksTable, key(KeyCode.DELETE));
                assertEquals(1, titles.size(), "Delete while locked must do nothing");

                // 2. Volumes table Delete shortcut
                FXMLLoader volumesLoader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/volumes.fxml"));
                volumesLoader.load();
                VolumesController volumesController = volumesLoader.getController();
                volumesController.init(context, new LogController());
                volumesController.refresh(manager);
                @SuppressWarnings("unchecked")
                var volumesTable = (TableView<VolumesController.Row>) field(volumesController, "table");

                volumesTable.getSelectionModel().clearSelection();
                Event.fireEvent(volumesTable, key(KeyCode.DELETE));
                assertEquals(1, titles.size(), "Volume Delete with no selection must do nothing");

                VolumesController.Row volRow = volumesTable.getItems().stream()
                    .filter(r -> r.volume == volume).findFirst().orElseThrow();
                volumesTable.getSelectionModel().select(volRow);
                Event.fireEvent(volumesTable, key(KeyCode.DELETE));
                assertEquals(List.of("Delete task", "Delete Bitferry volume"), titles);
                assertEquals(List.of(false, false), okDefaults);
                assertEquals(List.of(true, true), cancelDefaults);

                volumesController.setActionsDisabled(true);
                Event.fireEvent(volumesTable, key(KeyCode.DELETE));
                assertEquals(2, titles.size(), "Volume Delete while locked must do nothing");
            });
        } finally {
            Dialogs.dialogPrompter = origPrompter;
        }
    }

    @Test
    void insertShortcutInVolumesPaneInvokesNewVolume() throws Exception {
        AtomicInteger chooserCalls = new AtomicInteger();
        var origDirPrompter = Dialogs.directoryPrompter;
        Dialogs.directoryPrompter = (chooser, owner) -> {
            chooserCalls.incrementAndGet();
            return null;
        };
        try {
            onFx(() -> {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/volumes.fxml"));
                loader.load();
                VolumesController volumesController = loader.getController();
                volumesController.init(context, new LogController());
                volumesController.refresh(manager);
                @SuppressWarnings("unchecked")
                var volumesTable = (TableView<VolumesController.Row>) field(volumesController, "table");

                Event.fireEvent(volumesTable, key(KeyCode.INSERT));
                assertEquals(1, chooserCalls.get(), "Insert must invoke new volume chooser");

                volumesController.setActionsDisabled(true);
                Event.fireEvent(volumesTable, key(KeyCode.INSERT));
                assertEquals(1, chooserCalls.get(), "Insert while locked must do nothing");
            });
        } finally {
            Dialogs.directoryPrompter = origDirPrompter;
        }
    }

    @Test
    void plusMinusAsteriskShortcutsToggleSelectedTaskRunnable() throws Exception {
        Task task = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":toggle-keys"),
            null, List.of(), List.of());
        task.setRunnable(true);
        manager.registerTask(task);

        AtomicReference<TasksController.Row> rowRef = new AtomicReference<>();
        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
            loader.load();
            TasksController controller = loader.getController();
            controller.init(context, new LogController(), (tags, serve) -> {});
            controller.refresh(manager);
            @SuppressWarnings("unchecked")
            var table = (TableView<TasksController.Row>) field(controller, "table");

            TasksController.Row row = table.getItems().stream()
                .filter(r -> r.task == task).findFirst().orElseThrow();
            rowRef.set(row);

            // No selection: keys do nothing
            table.getSelectionModel().clearSelection();
            Event.fireEvent(table, key(KeyCode.MINUS));
            assertTrue(row.runnable.get());

            // Select row: - disables, + enables, * inverts
            table.getSelectionModel().select(row);
            Event.fireEvent(table, key(KeyCode.MINUS));
            assertFalse(row.runnable.get());

            Event.fireEvent(table, key(KeyCode.ADD));
            assertTrue(row.runnable.get());

            Event.fireEvent(table, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.DIGIT8, true, false, false, false));
            assertFalse(row.runnable.get());

            Event.fireEvent(table, key(KeyCode.MULTIPLY));
            assertTrue(row.runnable.get());

            Event.fireEvent(table, key(KeyCode.SUBTRACT));
            assertFalse(row.runnable.get());

            Event.fireEvent(table, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.EQUALS, true, false, false, false));
            assertTrue(row.runnable.get());

            // Locked: keys do nothing
            controller.setActionsDisabled(true);
            Event.fireEvent(table, key(KeyCode.MINUS));
            assertTrue(row.runnable.get());
        });

        // Wait for queued operations-executor mutations to land on the model
        context.operations().submit(() -> null).get(5, TimeUnit.SECONDS);
        assertTrue(task.isRunnable());
    }

    @Test
    void ctrlEnterRunsSelectedTaskAlone() throws Exception {
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":ctrl-enter-intact"),
            null, List.of(), List.of());
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "missing_vol_ctrl_enter", "sub"),
            Endpoints.parse(manager, ":" + volume.tag() + ":ctrl-enter-stale"),
            null, List.of(), List.of());
        manager.registerTask(intactTask);
        manager.registerTask(staleTask);

        List<List<String>> startedTags = new ArrayList<>();
        List<String> taskDialogs = new ArrayList<>();
        Function<Dialog<ButtonType>, Optional<ButtonType>> origTaskPrompter = Dialogs.taskDialogPrompter;
        Dialogs.taskDialogPrompter = dialog -> {
            taskDialogs.add(dialog.getTitle());
            return Optional.empty();
        };
        boolean wasShowStale = context.showStale();
        context.showStale(true);
        try {
            onFx(() -> {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
                loader.load();
                TasksController controller = loader.getController();
                controller.init(context, new LogController(), (tags, serve) -> {
                    assertFalse(serve);
                    startedTags.add(tags);
                });
                controller.refresh(manager);
                @SuppressWarnings("unchecked")
                var table = (TableView<TasksController.Row>) field(controller, "table");

                KeyEvent ctrlEnter = shortcutKey(KeyCode.ENTER, false);

                // No selection: Ctrl+Enter does nothing
                table.getSelectionModel().clearSelection();
                Event.fireEvent(table, ctrlEnter);
                assertTrue(startedTags.isEmpty());

                // Stale selection: Ctrl+Enter does nothing
                TasksController.Row staleRow = table.getItems().stream()
                    .filter(r -> r.task == staleTask).findFirst().orElseThrow();
                table.getSelectionModel().select(staleRow);
                Event.fireEvent(table, ctrlEnter);
                assertTrue(startedTags.isEmpty());

                // Intact selection: Ctrl+Enter runs only that task and does not open Modify
                TasksController.Row intactRow = table.getItems().stream()
                    .filter(r -> r.task == intactTask).findFirst().orElseThrow();
                table.getSelectionModel().select(intactRow);
                Event.fireEvent(table, ctrlEnter);
                assertEquals(List.of(List.of(intactTask.tag())), startedTags);
                assertTrue(taskDialogs.isEmpty(), "Ctrl+Enter must not open Modify dialog");

                // Locked: Ctrl+Enter does nothing
                controller.setActionsDisabled(true);
                Event.fireEvent(table, ctrlEnter);
                assertEquals(1, startedTags.size());
            });
        } finally {
            context.showStale(wasShowStale);
            Dialogs.taskDialogPrompter = origTaskPrompter;
        }
    }

    @Test
    void globalShortcutsTriggerReloadExecuteAllAndAbort() throws Exception {
        AppContext localContext = new AppContext();
        CountDownLatch reloaded = new CountDownLatch(2);
        localContext.onModelChanged(reloaded::countDown);
        CountDownLatch firstRunDone = new CountDownLatch(1);
        CountDownLatch secondRunDone = new CountDownLatch(1);
        var prefs = Preferences.userNodeForPackage(WindowSettings.class);
        String savedVerbose = prefs.get("verbose", null);
        try {
            AtomicReference<Parent> rootRef = new AtomicReference<>();
            AtomicReference<Label> statusRef = new AtomicReference<>();
            onFx(() -> {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/main.fxml"));
                Parent root = loader.load();
                MainController main = loader.getController();
                WindowSettings settings = WindowSettings.load();
                settings.setVerbose(false);
                main.init(localContext, settings);

                var abortBtn = (Button) field(main, "abort");
                var statusLbl = (Label) field(main, "status");
                rootRef.set(root);
                statusRef.set(statusLbl);

                // Shift+F9 and Ctrl+Esc are safe no-ops when abort is disabled
                assertTrue(abortBtn.isDisable());
                Event.fireEvent(root, new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F9, true, false, false, false));
                Event.fireEvent(root, shortcutKey(KeyCode.ESCAPE, false));

                // F9 triggers executeAll on the fresh empty manager (before any reload)
                statusLbl.textProperty().addListener((obs, was, now) -> {
                    if ("No intact tasks to execute".equals(now)) {
                        firstRunDone.countDown();
                    }
                });
                Event.fireEvent(root, key(KeyCode.F9));
            });
            assertTrue(firstRunDone.await(10, TimeUnit.SECONDS), "F9 must trigger executeAll");

            onFx(() -> {
                Label statusLbl = statusRef.get();
                statusLbl.setText("Ready");
                statusLbl.textProperty().addListener((obs, was, now) -> {
                    if ("No intact tasks to execute".equals(now)) {
                        secondRunDone.countDown();
                    }
                });
                Event.fireEvent(rootRef.get(), shortcutKey(KeyCode.ENTER, true));
            });
            assertTrue(secondRunDone.await(10, TimeUnit.SECONDS), "Ctrl+Shift+Enter must trigger executeAll");

            onFx(() -> {
                // F5 and Ctrl+R trigger reload
                Event.fireEvent(rootRef.get(), key(KeyCode.F5));
                Event.fireEvent(rootRef.get(), shortcutKey(KeyCode.R, false));
            });
            assertTrue(reloaded.await(15, TimeUnit.SECONDS), "F5 and Ctrl+R must trigger two reloads");
        } finally {
            if (savedVerbose == null) prefs.remove("verbose");
            else prefs.put("verbose", savedVerbose);
        }
    }

    @Test
    void ctrlTVCtrlShiftVSNavigateTabsAndToggleModes() throws Exception {
        AppContext localContext = new AppContext();
        Manager localManager = localContext.manager();
        Path vol1Root = Files.createTempDirectory("bitferry-nav-vol1");
        Path vol2Root = Files.createTempDirectory("bitferry-nav-vol2");
        Volume vol1 = Volume.create(localManager, vol1Root);
        Volume vol2 = Volume.create(localManager, vol2Root);
        Task task1 = new Copy(localManager,
            Endpoints.parse(localManager, "local:" + localDir),
            Endpoints.parse(localManager, ":" + vol1.tag() + ":nav1"),
            null, List.of(), List.of());
        Task task2 = new Copy(localManager,
            Endpoints.parse(localManager, "local:" + localDir),
            Endpoints.parse(localManager, ":" + vol2.tag() + ":nav2"),
            null, List.of(), List.of());
        localManager.registerTask(task1);
        localManager.registerTask(task2);

        var prefs = Preferences.userNodeForPackage(WindowSettings.class);
        String savedVerbose = prefs.get("verbose", null);
        String savedSimulate = prefs.get("simulate", null);
        try {
            onFx(() -> {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/main.fxml"));
                Parent root = loader.load();
                MainController main = loader.getController();
                WindowSettings settings = WindowSettings.load();
                settings.setVerbose(false);
                settings.setSimulate(false);
                main.init(localContext, settings);

                VolumesController volumesController = (VolumesController) field(main, "volumesPaneController");
                TasksController tasksController = (TasksController) field(main, "tasksPaneController");
                volumesController.refresh(localManager);
                tasksController.refresh(localManager);

                var tabs = (TabPane) field(main, "contentTabs");
                @SuppressWarnings("unchecked")
                var volumesTable = (TableView<VolumesController.Row>) field(volumesController, "table");
                @SuppressWarnings("unchecked")
                var tasksTable = (TableView<TasksController.Row>) field(tasksController, "table");
                var verboseBox = (CheckBox) field(main, "verbose");
                var simulateBox = (CheckBox) field(main, "simulate");

                // Start with no selection in either table
                volumesTable.getSelectionModel().clearSelection();
                tasksTable.getSelectionModel().clearSelection();

                // Ctrl+V switches to Volumes and selects first row
                Event.fireEvent(root, shortcutKey(KeyCode.V, false));
                assertEquals("Volumes", tabs.getSelectionModel().getSelectedItem().getText());
                assertEquals(0, volumesTable.getSelectionModel().getSelectedIndex());

                // Pick row 1 in Volumes, switch to Tasks with Ctrl+T (selects row 0 since unselected)
                volumesTable.getSelectionModel().select(1);
                Event.fireEvent(root, shortcutKey(KeyCode.T, false));
                assertEquals("Tasks", tabs.getSelectionModel().getSelectedItem().getText());
                assertEquals(0, tasksTable.getSelectionModel().getSelectedIndex());

                // Pick row 1 in Tasks, jump to Volumes (keeps row 1), jump back to Tasks (keeps row 1)
                tasksTable.getSelectionModel().select(1);
                Event.fireEvent(root, shortcutKey(KeyCode.V, false));
                assertEquals("Volumes", tabs.getSelectionModel().getSelectedItem().getText());
                assertEquals(1, volumesTable.getSelectionModel().getSelectedIndex());

                Event.fireEvent(root, shortcutKey(KeyCode.T, false));
                assertEquals("Tasks", tabs.getSelectionModel().getSelectedItem().getText());
                assertEquals(1, tasksTable.getSelectionModel().getSelectedIndex());

                // Ctrl+Shift+V toggles verbose
                assertFalse(verboseBox.isSelected());
                Event.fireEvent(root, shortcutKey(KeyCode.V, true));
                assertTrue(verboseBox.isSelected());
                assertTrue(localContext.verbose());
                Event.fireEvent(root, shortcutKey(KeyCode.V, true));
                assertFalse(verboseBox.isSelected());
                assertFalse(localContext.verbose());

                // Ctrl+Shift+S toggles simulate when enabled, ignored when disabled
                assertFalse(simulateBox.isSelected());
                Event.fireEvent(root, shortcutKey(KeyCode.S, true));
                assertTrue(simulateBox.isSelected());
                assertTrue(localContext.simulate());

                simulateBox.setDisable(true);
                Event.fireEvent(root, shortcutKey(KeyCode.S, true));
                assertTrue(simulateBox.isSelected(), "Ctrl+Shift+S must do nothing while simulate is disabled");
            });
        } finally {
            if (savedVerbose == null) prefs.remove("verbose");
            else prefs.put("verbose", savedVerbose);
            if (savedSimulate == null) prefs.remove("simulate");
            else prefs.put("simulate", savedSimulate);
        }
    }

    @Test
    void rowAndCellColorsAdaptToDarkAndLightThemes() throws Exception {
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "missing_theme_vol", "sub"),
            Endpoints.parse(manager, ":" + volume.tag() + ":theme-ok"),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(staleTask);

        onFx(() -> {
            try {
                // Dark theme: light foregrounds on normal/unfocused rows and high-contrast focused bar
                Themes.apply(Themes.Preset.DRACULA);
                assertEquals(Color.web("#6ccb5f"), TasksController.statusColor(true, false));
                assertEquals(Color.web("#ff7b72"), TasksController.statusColor(false, false));
                assertEquals(Color.WHITE, TasksController.statusColor(true, true));
                assertEquals(Color.web("#ffcdd2"), TasksController.statusColor(false, true));
                assertEquals(Color.web("#e6edf3"), TasksController.EndpointTableCell.pathColor(false));
                assertEquals(Color.WHITE, TasksController.EndpointTableCell.pathColor(true));
                assertEquals(Color.web("#4cc2ff"), TasksController.EndpointTableCell.tagColor(false, false));
                assertEquals(Color.web("#ff7b72"), TasksController.EndpointTableCell.tagColor(true, false));

                // Live polarity switch updates rendered cells via trackSelectionBar
                TasksController.EndpointTableCell destCell =
                    new TasksController.EndpointTableCell(TasksController.Row::destinationEndpoint);
                destCell.update(row, row.destination.get());
                assertEquals(Color.web("#4cc2ff"), destCell.tagLabel().getTextFill());
                assertEquals(Color.web("#e6edf3"), destCell.pathLabel().getTextFill());

                // Light AtlantaFX theme: dark/plain palette on light selection bar
                Themes.apply(Themes.Preset.PRIMER_LIGHT);
                assertEquals(Color.web("#00838f"), destCell.tagLabel().getTextFill());
                assertEquals(Color.web("#222222"), destCell.pathLabel().getTextFill());
                assertEquals(Color.web("#2e7d32"), TasksController.statusColor(true, true));
                assertEquals(Color.web("#c62828"), TasksController.statusColor(false, true));
            } finally {
                Themes.apply(Themes.Preset.MODENA);
            }
        });
    }

    @Test
    void volumesAndTasksTablesShowVerticalScrollBarWhenShrunkBelowSidebarHeight() throws Exception {
        AppContext localContext = new AppContext();
        Manager localManager = localContext.manager();
        Path volDir = Files.createTempDirectory("bitferry-scroll-vol").resolve("volume");
        Volume localVol = Volume.create(localManager, volDir);
        List<Task> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            Task t = new Copy(localManager,
                Endpoints.parse(localManager, ":" + localVol.tag() + ":src-" + i),
                Endpoints.parse(localManager, "local:" + Files.createTempDirectory("bitferry-scroll-dst-" + i)),
                null, List.of(), List.of());
            localManager.registerTask(t);
            tasks.add(t);
        }

        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(MainController.class.getResource("/org/bitferry/gui/main.fxml"));
            Parent root = loader.load();
            MainController main = loader.getController();
            main.init(localContext, null);

            Scene scene = new Scene(root, 1000, 600);
            SplitPane split = (SplitPane) field(main, "split");
            split.setDividerPositions(0.32);

            TabPane tabs = (TabPane) field(main, "contentTabs");
            TasksController tasksCtrl = (TasksController) field(main, "tasksPaneController");
            tasksCtrl.refresh(localManager);
            TableView<?> tasksTable = (TableView<?>) field(tasksCtrl, "table");

            tabs.getSelectionModel().select(1);
            root.applyCss();
            root.layout();
            root.applyCss();
            root.layout();

            assertTrue(tasksTable.getHeight() < 220,
                "Tasks table must shrink with SplitPane instead of being pinned by sidebar minHeight: height=" + tasksTable.getHeight());
            ScrollBar vbar = tasksTable.lookupAll(".scroll-bar").stream()
                .filter(ScrollBar.class::isInstance)
                .map(ScrollBar.class::cast)
                .filter(sb -> sb.getOrientation() == Orientation.VERTICAL)
                .findFirst().orElseThrow();
            assertEquals(20, tasksTable.getItems().size());
            assertTrue(vbar.isVisible(), "Vertical scrollbar must be visible when 20 tasks exceed table height: height="
                + tasksTable.getHeight() + ", visibleAmount=" + vbar.getVisibleAmount() + ", vbarHeight=" + vbar.getHeight());

            // Reloading re-fits the columns at the settled width: the fit that ran on the
            // first layout is a pulse stale (the resize refit is deferred to the next
            // pulse, and this window-less scene never pulses), so run the fit explicitly
            // before judging the widths.
            tasksCtrl.refresh(localManager);
            fitColumnsNow(tasksCtrl);

            // Source and Destination auto-expand while other columns shrink to content.
            // The content fit of the fixed columns is font-dependent (the CI runner's
            // fonts differ from the development desktops), so the expectation mirrors the
            // fit arithmetic — the pinned minWidths and the 18px scrollbar reserve of
            // TasksController.fitColumnsToContent — instead of a hard-coded column ratio.
            // The pref widths are the fit's output contract; the on-screen distribution of
            // the scrollbar reserve rides the next FX pulse, which this scene never runs.
            TableColumn<?, ?> tagCol = (TableColumn<?, ?>) field(tasksCtrl, "tagColumn");
            TableColumn<?, ?> sourceCol = (TableColumn<?, ?>) field(tasksCtrl, "sourceColumn");
            TableColumn<?, ?> destCol = (TableColumn<?, ?>) field(tasksCtrl, "destinationColumn");
            TableColumn<?, ?> statusCol = (TableColumn<?, ?>) field(tasksCtrl, "statusColumn");
            assertTrue(tagCol.getMinWidth() < tagCol.getMaxWidth());
            assertTrue(statusCol.getMinWidth() < statusCol.getMaxWidth());
            double fixedMin = 0;
            for (String name : List.of("runnableColumn", "tagColumn", "operationColumn", "statusColumn", "vaultColumn")) {
                TableColumnBase<?, ?> fixedCol = (TableColumnBase<?, ?>) field(tasksCtrl, name);
                assertEquals(fixedCol.getMinWidth(), fixedCol.getPrefWidth(), 0.0,
                    name + " must be pinned at its content fit");
                fixedMin += fixedCol.getMinWidth();
            }
            double remaining = Math.max(sourceCol.getMinWidth() + destCol.getMinWidth(),
                tasksTable.getWidth() - fixedMin - 18);
            double half = Math.floor(remaining / 2.0);
            double expectedSource = Math.max(sourceCol.getMinWidth(), half);
            double expectedDest = Math.max(destCol.getMinWidth(), remaining - half);
            assertEquals(expectedSource, sourceCol.getPrefWidth(), 1.0,
                "Source column must be auto-expanded to half of the leftover width: pref=" + sourceCol.getPrefWidth()
                    + ", expected=" + expectedSource + ", table=" + tasksTable.getWidth()
                    + ", fixedMin=" + fixedMin + ", vbarWidth=" + vbar.getWidth());
            assertEquals(expectedDest, destCol.getPrefWidth(), 1.0,
                "Destination column must absorb the other half: pref=" + destCol.getPrefWidth()
                    + ", expected=" + expectedDest + ", table=" + tasksTable.getWidth()
                    + ", fixedMin=" + fixedMin + ", vbarWidth=" + vbar.getWidth());

            // Reloading after layout must keep all columns (including Status and Vault volume) within table width
            root.applyCss();
            root.layout();
            double totalWidth = tasksTable.getColumns().stream().mapToDouble(TableColumnBase::getWidth).sum();
            assertTrue(totalWidth <= tasksTable.getWidth() + 1.0,
                "All columns must fit within table width after reload: total=" + totalWidth + ", table=" + tasksTable.getWidth());
        });

        // Resizing the table must keep fixed-content columns at their fitted widths while
        // Source and Destination absorb the change (deferred fit runs on the next pulse).
        CountDownLatch resizeDone = new CountDownLatch(1);
        AtomicReference<Throwable> resizeError = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                FXMLLoader loader = new FXMLLoader(MainController.class.getResource("/org/bitferry/gui/main.fxml"));
                Parent root = loader.load();
                MainController main = loader.getController();
                main.init(localContext, null);
                Scene scene = new Scene(root, 1000, 600);
                TabPane tabs = (TabPane) field(main, "contentTabs");
                TasksController tasksCtrl = (TasksController) field(main, "tasksPaneController");
                tasksCtrl.refresh(localManager);
                tabs.getSelectionModel().select(1);
                root.applyCss();
                root.layout();
                root.applyCss();
                root.layout();

                TableColumn<?, ?> tagCol = (TableColumn<?, ?>) field(tasksCtrl, "tagColumn");
                TableColumn<?, ?> opCol = (TableColumn<?, ?>) field(tasksCtrl, "operationColumn");
                TableColumn<?, ?> sourceCol = (TableColumn<?, ?>) field(tasksCtrl, "sourceColumn");
                double tagWidthBefore = tagCol.getWidth();
                double opWidthBefore = opCol.getWidth();
                double sourceWidthBefore = sourceCol.getWidth();

                root.resizeRelocate(0, 0, 1600, 600);
                root.applyCss();
                root.layout();
                Platform.runLater(() -> {
                    try {
                        root.applyCss();
                        root.layout();
                        assertEquals(tagWidthBefore, tagCol.getWidth(), 5.0, "Tag column must not bloat on widen");
                        assertEquals(opWidthBefore, opCol.getWidth(), 5.0, "Operation column must not bloat on widen");
                        assertTrue(sourceCol.getWidth() > sourceWidthBefore + 200, "Source column must absorb added width");

                        root.resizeRelocate(0, 0, 1000, 600);
                        root.applyCss();
                        root.layout();
                        Platform.runLater(() -> {
                            try {
                                root.applyCss();
                                root.layout();
                                assertEquals(tagWidthBefore, tagCol.getWidth(), 5.0, "Tag column must not shrink on narrow");
                                assertEquals(opWidthBefore, opCol.getWidth(), 5.0, "Operation column must not shrink on narrow");
                            } catch (Throwable t) {
                                resizeError.set(t);
                            } finally {
                                resizeDone.countDown();
                            }
                        });
                    } catch (Throwable t) {
                        resizeError.set(t);
                        resizeDone.countDown();
                    }
                });
            } catch (Throwable t) {
                resizeError.set(t);
                resizeDone.countDown();
            }
        });
        assertTrue(resizeDone.await(10, TimeUnit.SECONDS), "resize check timed out");
        if (resizeError.get() != null) throw new AssertionError(resizeError.get());
    }

    @Test
    void sidebarButtonsShowFullLabelsEvenWithVerticalScrollbar() throws Exception {
        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
            Parent root = loader.load();
            TasksController controller = loader.getController();
            // Short height forces the sidebar vertical scrollbar to appear
            Scene scene = new Scene(root, 1000, 220);
            root.applyCss();
            root.layout();
            root.applyCss();
            root.layout();

            for (String id : List.of("wizard", "create", "modify", "massAll", "massNone", "massInvert",
                "execute", "serve", "repair", "delete")) {
                Button button = (Button) field(controller, id);
                double pref = button.prefWidth(-1);
                assertTrue(button.getWidth() >= pref - 0.5,
                    "Sidebar button '" + button.getText() + "' is narrower than its label prefWidth: width="
                        + button.getWidth() + ", pref=" + pref);
            }
        });
    }

    @Test
    void missingPasswordTaskDisplaysMissingStatusAndAllowsRepair() throws Exception {
        Path root = Files.createTempDirectory("tasks-missing-pw-vol");
        Path repoDir = Files.createTempDirectory("tasks-missing-pw-repo");
        Manager setup = new Manager();
        setup.backendExecutor(new SystemExecutor(new CommandExecutor() {
            @Override
            public int execute(List<String> command, Path workingDirectory, Map<String, String> environment, java.util.function.Consumer<String> output) {
                return 0;
            }

            @Override
            public Result capture(List<String> command, Path workingDirectory, Map<String, String> environment) {
                return new Result(0, "[]", "");
            }
        }));
        Volume vol = Volume.create(setup, root);
        Backup backup = new Backup(setup, Endpoints.parse(setup, ":" + vol.tag() + ":"), Endpoints.parse(setup, "local:" + repoDir),
            "secret", null, null, null, null, List.of());
        setup.commit(backup);
        vol.removeVault(backup.tag());
        setup.commit();

        Manager restored = new Manager().restore(List.of(root));
        Task broken = restored.task(backup.tag());
        assertTrue(broken.hasMissingCredentials());

        onFx(() -> {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
            loader.load();
            TasksController controller = loader.getController();
            controller.init(new AppContext(), new LogController(), (tags, serve) -> {});
            controller.refresh(restored);

            @SuppressWarnings("unchecked")
            TableView<TasksController.Row> table = (TableView<TasksController.Row>) field(controller, "table");
            assertEquals(1, table.getItems().size());
            TasksController.Row row = table.getItems().getFirst();
            assertEquals("⚠ missing password", row.status.get());

            table.getSelectionModel().select(0);
            Button repairBtn = (Button) field(controller, "repair");
            assertFalse(repairBtn.isDisable(), "repair must stay enabled when password is missing");
        });
    }

    private static KeyEvent shortcutKey(KeyCode code, boolean shift) {
        boolean mac = System.getProperty("os.name", "").toLowerCase().contains("mac");
        return new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, shift, !mac, false, mac);
    }

    /// Runs the block on the FX thread failing the test on whatever the block throws
    /// there: a failed assertion is an Error, so a block catching the exceptions
    /// alone would let it vanish on the FX thread leaving the test green
    private static void onFx(FxBlock block) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Platform.runLater(() -> {
            try {
                block.run();
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(20, TimeUnit.SECONDS), "the FX thread block did not finish");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    @FunctionalInterface
    private interface FxBlock {
        void run() throws Exception;
    }

    private static KeyEvent key(KeyCode code) {
        return new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false);
    }

    /// The rendered cell of the given row in the given column
    private static TableCell<?, ?> tableCell(TableView<?> table, Object column, int index) {
        return table.lookupAll(".table-cell").stream()
            .map(c -> (TableCell<?, ?>) c)
            .filter(c -> c.getTableColumn() == column && c.getIndex() == index)
            .findFirst().orElseThrow();
    }

    /// The rendered endpoint cell of the given row in the given column
    private static TasksController.EndpointTableCell endpointCell(
        TableView<?> table, Object column, int index) {
        return (TasksController.EndpointTableCell) tableCell(table, column, index);
    }

    private static Object field(Object target, String name) throws Exception {
        var f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    /// Runs the deferred column fit synchronously: the production path defers the
    /// resize-triggered fit to the next FX pulse, but a window-less test scene does
    /// not pulse, so the widths would stay stale at assertion time
    private static void fitColumnsNow(TasksController controller) throws Exception {
        var m = TasksController.class.getDeclaredMethod("fitColumnsToContent");
        m.setAccessible(true);
        m.invoke(controller);
    }
}
