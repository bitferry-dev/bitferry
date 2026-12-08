package org.bitferry.gui;

import org.bitferry.*;
import javafx.event.*;
import javafx.scene.control.*;
import javafx.stage.*;

import java.util.*;

/// The encryption and vault dialog shell: the FXML-backed form (encryption.fxml +
/// EncryptionDialogController) wrapped in a plain dialog shell carrying the title,
/// the buttons, and the validation filter (a failing form keeps the dialog open with
/// the typed input intact). Returns the captured settings on OK, empty on cancel.
final class EncryptionDialog {

  /// The dialog prompter seam (swappable by the tests).
  static java.util.function.Function<Dialog<ButtonType>, Optional<ButtonType>> dialogPrompter = Dialog::showAndWait;

  private EncryptionDialog() {}

  /// Static helper to display the security dialog and return the resulting settings.
  static Optional<EncryptionSettings> show(AppContext context, String title, String header,
                                           EncryptionDialogController form) {
    Dialog<ButtonType> dialog = new Dialog<>();
    if (context.ownerWindow != null) dialog.initOwner(context.ownerWindow);
    dialog.setTitle(title);
    dialog.setHeaderText(header);
    dialog.setResizable(true);
    dialog.getDialogPane().setContent(form.pane());
    dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
    Dialogs.centerOnScreen(dialog, context.ownerWindow);
    // The validation rides on the OK button's action filter: a failing form keeps
    // the dialog open with the typed input intact (mirroring the task form dialog)
    Button ok = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
    ok.addEventFilter(ActionEvent.ACTION, event -> {
      try {
        form.validate();
      } catch (BitferryError e) {
        Dialogs.alert(context, javafx.scene.control.Alert.AlertType.ERROR, "Invalid form", e.getMessage());
        event.consume();
      }
    });
    return dialogPrompter.apply(dialog).filter(ButtonType.OK::equals).map(x -> form.settings());
  }
}
