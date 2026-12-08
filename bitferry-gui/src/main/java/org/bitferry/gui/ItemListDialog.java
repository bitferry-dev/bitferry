package org.bitferry.gui;

import javafx.scene.control.*;
import javafx.stage.*;

import java.util.*;

/// A reusable dialog for per-argument entry edition, reordering, and profile loading
/// across include patterns, exclude patterns, and backend execution options. The
/// FXML-backed form (items.fxml + ItemListController) wrapped in a plain dialog
/// shell carrying the title, the buttons, and the result conversion.
final class ItemListDialog {

  private ItemListDialog() {}

  /// Static helper to display the list editor and return the resulting items list.
  static Optional<List<String>> show(Window owner, String title, String header, List<String> initialItems, Map<String, List<String>> profiles, String directoryChooserTitle) {
    ItemListController controller = ItemListController.load(initialItems, profiles, directoryChooserTitle);
    Dialog<List<String>> dialog = new Dialog<>();
    if (owner != null) dialog.initOwner(owner);
    Icons.applyAppIcon(dialog);
    dialog.setTitle(title);
    dialog.setHeaderText(header);
    dialog.setResizable(true);
    dialog.getDialogPane().setContent(controller.pane());
    dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
    dialog.getDialogPane().setPrefWidth(540);
    dialog.getDialogPane().setPrefHeight(400);
    Dialogs.centerOnScreen(dialog, owner);
    dialog.setResultConverter(buttonType -> buttonType == ButtonType.OK ? controller.cleanedItems() : null);
    return dialog.showAndWait();
  }

  /// Static helper to display the list editor without directory chooser.
  static Optional<List<String>> show(Window owner, String title, String header, List<String> initialItems, Map<String, List<String>> profiles) {
    return show(owner, title, header, initialItems, profiles, null);
  }
}
