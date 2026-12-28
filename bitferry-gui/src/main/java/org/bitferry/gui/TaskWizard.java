package org.bitferry.gui;

import javafx.event.*;
import javafx.scene.control.*;
import org.bitferry.task.Task;

import java.util.*;
import java.util.function.Function;
import javafx.scene.layout.Region;

/// The task creation wizard dialog shell: the FXML-backed wizard (task_wizard.fxml +
/// TaskWizardController) wrapped in a plain dialog carrying the Back, Next, Finish
/// and Cancel buttons. The step advance rides the Next button's action filter
/// (consumed always - the advance never dismisses the dialog; a failing step keeps
/// it open with the typed input intact); the Finish button closes the dialog only
/// after the wizard's pre-commit check passes, mirroring the task form's OK filter.
/// The explanatory labels are grey by design, so the darkening pass of the other
/// shells is deliberately absent. Returns the finished wizard on Finish, empty on
/// cancel.
final class TaskWizard {

  /// The navigation buttons: the back/next button data places them at the left of
  /// the button bar, the finish one among the OK buttons.
  static final ButtonType BACK = new ButtonType("Back", ButtonBar.ButtonData.BACK_PREVIOUS);
  static final ButtonType NEXT = new ButtonType("Next", ButtonBar.ButtonData.NEXT_FORWARD);
  static final ButtonType FINISH = new ButtonType("Create task", ButtonBar.ButtonData.OK_DONE);

  /// The dialog prompter seam (swappable by the tests).
  static Function<Dialog<ButtonType>, Optional<ButtonType>> dialogPrompter = Dialog::showAndWait;

  private TaskWizard() {}

  /// Show the wizard; the finished wizard returns on Finish for the caller to create
  /// the task from (empty on cancel).
  static Optional<TaskWizardController> show(AppContext context, TaskWizardController wizard) {
    Dialog<ButtonType> dialog = new Dialog<>();
    if (context.ownerWindow != null) dialog.initOwner(context.ownerWindow);
    dialog.setTitle("New task");
    dialog.setResizable(true);
    dialog.getDialogPane().setContent(wizard.pane());
    dialog.getDialogPane().getButtonTypes().setAll(BACK, NEXT, FINISH, ButtonType.CANCEL);
    Dialogs.centerOnScreen(dialog, context.ownerWindow);
    Button back = (Button) dialog.getDialogPane().lookupButton(BACK);
    Button next = (Button) dialog.getDialogPane().lookupButton(NEXT);
    Button finish = (Button) dialog.getDialogPane().lookupButton(FINISH);
    Icons.equip(back, Icons.Symbol.ARROW_LEFT);
    Icons.equip(next, Icons.Symbol.ARROW_RIGHT);
    Icons.equip(finish, Icons.Symbol.APPLY);

    // Dialog buttons dismiss by default. Back and Next are navigation, so both
    // consume the action; only Finish and Cancel are allowed to close the shell.
    back.addEventFilter(ActionEvent.ACTION, event -> {
      event.consume();
      wizard.back();
    });
    // Both the step advance and the finish report a rejected input the same way: the
    // validation alert (the structured one for the failures it knows how to parse)
    next.addEventFilter(ActionEvent.ACTION, event -> {
      event.consume();
      try {
        wizard.next();
      } catch (RuntimeException e) {
        Dialogs.showValidationError(context, e);
      }
    });
    // The pre-commit check runs off the FX thread before the dialog can dismiss (the
    // same guard as the task form's OK filter: the backend probes may take a moment)
    finish.addEventFilter(ActionEvent.ACTION, event -> {
      try {
        Task candidate = wizard.prepareCandidate();
        Dialogs.conformBeforeDismiss(context, dialog, FINISH, candidate, event);
      } catch (RuntimeException e) {
        Dialogs.showValidationError(context, e);
        event.consume();
      }
    });
    Label problem = new Label();
    problem.setId("validationProblem");
    problem.setWrapText(true);
    problem.getStyleClass().add("danger");
    problem.setMinHeight(Region.USE_PREF_SIZE);
    wizard.pane().setBottom(problem);
    wizard.onStepChanged(() -> followStep(wizard, back, next, finish, problem));
    followStep(wizard, back, next, finish, problem);
    try {
      return dialogPrompter.apply(dialog).filter(FINISH::equals).map(x -> wizard);
    } finally {
      // showAndWait returns after the dialog is hidden; the finally also covers the
      // synchronous test prompter and exceptional dismissal without leaking the listener.
      wizard.close();
    }
  }

  /// The buttons follow the current step: Back is unavailable on the first one, the
  /// last one swaps Next for Finish (the default button follows the swap, so Enter
  /// never reaches the hidden button). Next also follows the current page's entries,
  /// preventing an advance while its required choice or input is absent or invalid.
  private static void followStep(TaskWizardController wizard, Button back, Button next, Button finish, Label problem) {
    boolean last = wizard.isLast();
    back.setDisable(wizard.isFirst());
    String message = wizard.validationProblem();
    problem.setText(message == null ? "" : message);
    next.setDisable(message != null);
    next.setAccessibleHelp(message);
    next.setVisible(!last);
    next.setManaged(!last);
    next.setDefaultButton(!last);
    finish.setVisible(last);
    finish.setManaged(last);
    finish.setDefaultButton(last);
  }
}
