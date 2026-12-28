package org.bitferry.gui;

import org.bitferry.*;
import javafx.event.*;
import javafx.scene.control.*;
import javafx.stage.*;

import java.util.Optional;
import java.util.function.Function;

/// Modal dialog shell for editing backup repository service configuration ([ServiceSettings]):
/// wraps [ServiceDialogController] with OK/Cancel buttons and pre-close validation.
final class ServiceDialog {

  /// Dialog prompter seam (swappable by tests).
  static Function<Dialog<ButtonType>, Optional<ButtonType>> dialogPrompter = Dialog::showAndWait;

  private ServiceDialog() {}

  static Optional<ServiceSettings> show(AppContext context, String title, String header,
                                        ServiceDialogController form) {
    Dialog<ButtonType> dialog = new Dialog<>();
    Window owner = context != null ? context.ownerWindow : null;
    if (owner != null) dialog.initOwner(owner);
    dialog.setTitle(title);
    dialog.setHeaderText(header);
    dialog.setResizable(true);
    dialog.getDialogPane().setContent(form.pane());
    dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
    Dialogs.centerOnScreen(dialog, owner);

    Button ok = (Button) dialog.getDialogPane().lookupButton(ButtonType.OK);
    ok.addEventFilter(ActionEvent.ACTION, event -> {
      try {
        form.validate();
      } catch (RuntimeException e) {
        Dialogs.showError(context, "Invalid service settings", e);
        event.consume();
      }
    });

    return dialogPrompter.apply(dialog).filter(ButtonType.OK::equals).map(x -> form.settings());
  }
}
