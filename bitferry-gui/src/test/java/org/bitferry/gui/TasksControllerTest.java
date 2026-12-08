package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.*;
import javafx.fxml.*;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.paint.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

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
        assertEquals(":unregistered_vol:stale/path", staleRow.source.get(),
            "stale volume endpoint should display usual :tag:path");
        assertEquals(localDir.toRealPath().toString(), staleRow.destination.get());
    }

    @Test
    void endpointTableCellRendersIntactVolumeEndpointWithSmallerColoredTagAndFullPath() throws Exception {
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":data"),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(intactTask);

        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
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
            } catch (Exception e) {
                fail(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test
    void endpointTableCellRendersStaleVolumeEndpointWithColoredTagAndUsualSubpath() throws Exception {
        Task staleTask = new Replicate(manager,
            new VolumeEndpoint(manager, "missingvol", "backup"),
            Endpoints.parse(manager, "local:" + localDir),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(staleTask);

        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                TasksController.EndpointTableCell cell =
                    new TasksController.EndpointTableCell(TasksController.Row::sourceEndpoint);
                cell.update(row, row.source.get());

                assertTrue(cell.tagLabel().isVisible());
                assertEquals(":missingvol:", cell.tagLabel().getText(),
                    "stale endpoint should have usual :tag: prefix");
                assertEquals(Color.web("#c62828"), cell.tagLabel().getTextFill(),
                    "stale volume tag should be colored red");
                assertEquals("backup", cell.pathLabel().getText(),
                    "path label should show the usual subpath for stale volume");
                assertTrue(cell.isStale());
            } catch (Exception e) {
                fail(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test
    void endpointTableCellSelectionColors() throws Exception {
        Task intactTask = new Copy(manager,
            Endpoints.parse(manager, "local:" + localDir),
            Endpoints.parse(manager, ":" + volume.tag() + ":data"),
            null, List.of(), List.of());
        TasksController.Row row = new TasksController.Row(intactTask);

        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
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
            } catch (Exception e) {
                fail(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test
    void tasksControllerLoadsAndRefreshesWithTableCells() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
                loader.load();
                TasksController controller = loader.getController();
                controller.init(context, new LogController(), (tags, serve) -> {});
                controller.refresh(manager);
                assertNotNull(controller);
            } catch (Exception e) {
                fail(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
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

        CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
        Platform.runLater(() -> {
            try {
                FXMLLoader loader = new FXMLLoader(getClass().getResource("/org/bitferry/gui/tasks.fxml"));
                loader.load();
                TasksController controller = loader.getController();
                controller.init(context, new LogController(), (tags, serve) -> runs.incrementAndGet());
                controller.refresh(manager);

                @SuppressWarnings("unchecked")
                var table = (javafx.scene.control.TableView<TasksController.Row>) field(controller, "table");
                var modify = (javafx.scene.control.Button) field(controller, "modify");
                var execute = (javafx.scene.control.Button) field(controller, "execute");
                var serve = (javafx.scene.control.Button) field(controller, "serve");
                var repair = (javafx.scene.control.Button) field(controller, "repair");
                var delete = (javafx.scene.control.Button) field(controller, "delete");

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
            } catch (Exception e) {
                fail(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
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

        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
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
                assertEquals(":missingvol:", source.tagLabel().getText());
                assertEquals(Color.web("#c62828"), source.tagLabel().getTextFill());
                assertEquals(Color.web("#222222"), source.pathLabel().getTextFill());
                assertEquals(":" + volume.tag() + ": ", destination.tagLabel().getText());
                assertEquals(Color.web("#00838f"), destination.tagLabel().getTextFill());
                assertEquals(Color.web("#222222"), destination.pathLabel().getTextFill());
                assertFalse(TasksController.onSelectionBar(source));
                // ...and the stale status its plain red
                Label status = (Label) tableCell(table, field(controller, "statusColumn"), 1).getGraphic();
                assertEquals(Color.web("#c62828"), status.getTextFill());
            } catch (Exception e) {
                fail(e);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test
    void statusPaletteContrastsOnTheSelectionBar() {
        assertEquals(Color.web("#2e7d32"), TasksController.statusColor(true, false));
        assertEquals(Color.web("#c62828"), TasksController.statusColor(false, false));
        // The plain extremes for a selected row of a focused table
        assertEquals(Color.WHITE, TasksController.statusColor(true, true));
        assertEquals(Color.BLACK, TasksController.statusColor(false, true));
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
}
