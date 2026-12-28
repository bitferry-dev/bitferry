package org.bitferry.gui;

import org.bitferry.endpoint.*;
import javafx.scene.control.*;
import javafx.stage.*;

import java.util.*;
import java.util.function.Function;

/// Modal dialog for selecting a Restic snapshot tag scoping a restore task.
/// Wraps [SnapshotTagController], which extracts tags from the repository
/// asynchronously without blocking the task form.
final class SnapshotTagDialog {

  /// Dialog prompter seam (swappable by tests).
  static Function<Dialog<ButtonType>, Optional<ButtonType>> dialogPrompter = Dialog::showAndWait;

  private SnapshotTagDialog() {}

  static Optional<String> show(Window owner, AppContext context, Endpoint repository, String password, String initialTag) {
    SnapshotTagController controller = SnapshotTagController.load(context, repository, password, initialTag);
    return show(owner, controller);
  }

  static Optional<String> show(Window owner, SnapshotTagController controller) {
    Dialog<ButtonType> dialog = new Dialog<>();
    if (owner != null) dialog.initOwner(owner);
    Icons.applyAppIcon(dialog);
    dialog.setTitle("Select snapshot");
    dialog.setHeaderText("Select a snapshot for restore scoping");
    dialog.setResizable(true);
    dialog.getDialogPane().setContent(controller.pane());
    dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
    Dialogs.centerOnScreen(dialog, owner);

    Button ok = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
    ok.disableProperty().bind(controller.selectedRowProperty().isNull());
    controller.setOnConfirm(() -> {
      if (!ok.isDisable()) ok.fire();
    });

    return dialogPrompter.apply(dialog).filter(ButtonType.OK::equals).map(x -> controller.selectedTag());
  }
}
