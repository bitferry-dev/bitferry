package org.bitferry.gui;

import org.bitferry.BitferryError;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import org.junit.jupiter.api.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Region;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import org.bitferry.endpoint.LocalEndpoint;
import org.bitferry.task.Backup;
import org.bitferry.task.Restore;

class MessageDialogTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);
  }

  @Test
  void buildsRichContentWithTableConsistentColorsAndPlainSummary() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        Themes.apply(Themes.Preset.MODENA);
        Alert alert = MessageDialog.create(Alert.AlertType.CONFIRMATION, "Volume discovery")
          .paragraph("This location is not scanned for volumes on start.")
          .detail(d -> d
            .row("Volume", s -> s.volumeTag("myvol"))
            .row("Stale", s -> s.staleTag("oldvol"))
            .row("Status", s -> s.ok("intact").text(" / ").danger("stale"))
            .row("Location", s -> s.path(Path.of("/tmp/example"))))
          .preview("Preview (simulated)", List.of("line 1", "line 2"), "(empty)")
          .prompt("Add the location to the scanned locations?")
          .buttons(ButtonType.OK, ButtonType.CANCEL)
          .defaultButton(ButtonType.CANCEL)
          .build();

        assertEquals("Volume discovery", alert.getTitle());
        assertTrue(alert.getContentText().contains("not scanned for volumes"));
        assertTrue(alert.getContentText().contains("Volume: myvol"));
        assertTrue(alert.getContentText().contains("line 1\nline 2"));
        assertTrue(alert.getDialogPane().getContent() instanceof VBox);
        VBox wrapper = (VBox) alert.getDialogPane().getContent();
        assertEquals(Pos.CENTER_LEFT, wrapper.getAlignment());
        GridPane grid = (GridPane) wrapper.getChildren().getFirst();
        assertEquals(new Insets(14, 18, 10, 18), grid.getPadding());
        assertNull(alert.getDialogPane().getGraphic());
        alert.getDialogPane().applyCss();
        assertNull(alert.getDialogPane().getGraphic(), "subsequent CSS pass must not recreate DialogPane graphic");
        Scene scene = alert.getDialogPane().getScene();
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        double pw = alert.getDialogPane().prefWidth(-1);
        double ph = alert.getDialogPane().prefHeight(pw);
        assertTrue(pw < 700, "dialog prefWidth should be compact, was " + pw);
        assertTrue(ph < 500, "dialog prefHeight should be compact, was " + ph);

        // Resizing the dialog pane wider expands the interior content dynamically
        alert.getDialogPane().resizeRelocate(0, 0, 820, 480);
        alert.getDialogPane().layout();
        assertTrue(grid.getWidth() > 750, "grid container should expand with dialog width, was " + grid.getWidth());
        Node detailCard = grid.lookup(".dialog-detail-card");
        assertNotNull(detailCard);
        Node g = grid.getChildren().stream()
          .filter(n -> GridPane.getColumnIndex(n) == 0)
          .findFirst().orElseThrow();
        double gCenterY = g.getBoundsInParent().getMinY() + g.getBoundsInParent().getHeight() / 2.0;
        double cardCenterY = detailCard.getBoundsInParent().getMinY() + detailCard.getBoundsInParent().getHeight() / 2.0;
        assertEquals(cardCenterY, gCenterY, 1.0,
          "icon center Y (" + gCenterY + ") must match detail card center Y (" + cardCenterY + ")");

        List<Text> texts = collectTexts(alert.getDialogPane().getContent());
        Text volText = texts.stream().filter(t -> "myvol".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#00838f"), volText.getFill());

        Text staleText = texts.stream().filter(t -> "oldvol".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#c62828"), staleText.getFill());

        Text okText = texts.stream().filter(t -> "intact".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#2e7d32"), okText.getFill());

        String expectedPath = Path.of("/tmp/example").toString();
        Text pathText = texts.stream().filter(t -> expectedPath.equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#222222"), pathText.getFill());
        assertEquals(
          Font.font("Monospace", FontWeight.NORMAL,
            Font.getDefault().getSize()).getFamily(),
          pathText.getFont().getFamily());

        assertTrue(((Button) alert.getDialogPane().lookupButton(ButtonType.CANCEL)).isDefaultButton());
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void darkThemeUsesDarkTableColors() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        Themes.apply(Themes.Preset.PRIMER_DARK);
        Alert alert = MessageDialog.create(Alert.AlertType.INFORMATION, "Dark test")
          .detail(d -> d
            .row("Volume", s -> s.volumeTag("vol"))
            .row("Path", s -> s.path("/tmp/dark")))
          .build();

        List<Text> texts = collectTexts(alert.getDialogPane().getContent());
        Text volText = texts.stream().filter(t -> "vol".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#4cc2ff"), volText.getFill());
        Text pathText = texts.stream().filter(t -> "/tmp/dark".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#e6edf3"), pathText.getFill());
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        Themes.apply(Themes.Preset.MODENA);
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void unstorableTaskErrorRendersStructuredMessageDialog() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    var origSink = Dialogs.alertSink;
    List<Alert> captured = new ArrayList<>();
    Dialogs.alertSink = captured::add;
    try {
      Platform.runLater(() -> {
        try {
          var src = new LocalEndpoint(Path.of("/tmp/src-plain"));
          var dst = new LocalEndpoint(Path.of("/tmp/dst-plain"));
          Dialogs.showValidationError(new AppContext(), new Dialogs.UnstorableTaskError(src, dst));
          assertEquals(1, captured.size());
          Alert alert = captured.getFirst();
          assertEquals("Cannot store task", alert.getTitle());
          assertTrue(alert.getContentText().contains("stored inside a Bitferry volume"), alert.getContentText());
          assertTrue(alert.getContentText().contains("local:" + src.root()), alert.getContentText());
          assertTrue(alert.getContentText().contains("local:" + dst.root()), alert.getContentText());
          assertTrue(alert.getContentText().contains("Use Smart or Volume"), alert.getContentText());
          alert.getDialogPane().getScene().getRoot().applyCss();
          alert.getDialogPane().getScene().getRoot().layout();
          var badges = alert.getDialogPane().getContent().lookupAll(".dialog-button-ref");
          assertEquals(2, badges.size(), "Smart and Volume should render as inline button badges");
          assertTrue(badges.stream().allMatch(b -> b.lookup(".label") != null));
          assertTrue(badges.stream().allMatch(b -> b.getBaselineOffset() < ((Region) b).getHeight()),
            "badge should align by its label baseline rather than its bottom edge");
          captured.clear();
          Dialogs.showValidationError(new AppContext(), new Dialogs.UnstorableTaskError(Backup.OPERATION, src, dst));
          assertTrue(captured.getFirst().getContentText().contains("Repository: local:" + dst.root()));
          assertTrue(captured.getFirst().getContentText().contains("(source or repository)"));
          captured.clear();
          Dialogs.showValidationError(new AppContext(), new Dialogs.UnstorableTaskError(Restore.OPERATION, src, dst));
          assertTrue(captured.getFirst().getContentText().contains("Repository: local:" + src.root()));
          assertTrue(captured.getFirst().getContentText().contains("(repository or destination)"));
          double pw = alert.getDialogPane().prefWidth(-1);
          double ph = alert.getDialogPane().prefHeight(pw);
          double phUnconstrained = alert.getDialogPane().prefHeight(-1);
          assertTrue(ph < 280, "dialog prefHeight(pw) should be compact, was pw=" + pw + " ph=" + ph);
          assertTrue(phUnconstrained < 280, "dialog prefHeight(-1) should be compact, was pw=" + pw + " ph(-1)=" + phUnconstrained);
        } catch (Throwable t) {
          failure.set(t);
        } finally {
          done.countDown();
        }
      });
      assertTrue(done.await(10, TimeUnit.SECONDS));
      if (failure.get() != null) throw new AssertionError(failure.get());
    } finally {
      Dialogs.alertSink = origSink;
    }
  }

  @Test
  void rcloneProbeValidationErrorRendersStructuredMessageDialog() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    var origSink = Dialogs.alertSink;
    List<Alert> captured = new ArrayList<>();
    Dialogs.alertSink = captured::add;
    try {
      Platform.runLater(() -> {
        try {
          BitferryError err = new BitferryError(
            "the existing encrypted content in '/data/a2' is not compatible with the provided encryption options "
              + "(wrong password or filename encryption mode) [probe exit code 0, rclone reported: "
              + "[ | 2026/12/15 17:24:08 NOTICE: ph92: Skipping undecryptable dir name: bad PKCS#7 padding | ]]");
          Dialogs.showValidationError(new AppContext(), err);
          assertEquals(1, captured.size());
          Alert alert = captured.getFirst();
          assertEquals("Validation failed", alert.getTitle());
          assertTrue(alert.getContentText().contains("Location: /data/a2"), alert.getContentText());
          // The cause comes from the message (what the backend output established), not
          // from a hardcoded guess: the same dialog serves every diagnosis
          assertTrue(alert.getContentText().contains("Cause: Wrong password or filename encryption mode"), alert.getContentText());
          // The location and the cause have their own rows: the statement carries neither
          assertTrue(alert.getContentText().contains("The existing encrypted content is not compatible with the provided encryption options."),
            alert.getContentText());
          assertFalse(alert.getContentText().contains("in '/data/a2'"), alert.getContentText());
          assertTrue(alert.getContentText().contains("Probe exit: 0"), alert.getContentText());
          assertTrue(alert.getContentText().contains("Skipping undecryptable dir name"), alert.getContentText());
          assertFalse(alert.getContentText().contains("[ | "), alert.getContentText());

          captured.clear();
          Dialogs.showValidationError(new AppContext(),
            new BitferryError("the existing content in '/data/b1' is not compatible with the provided encryption options "
              + "(the files there are not rclone-encrypted, or were encrypted with another password or filename encryption mode) "
              + "[probe exit code 1, rclone reported: [ | NOTICE: not an encrypted file - does not match suffix | ]]"));
          assertEquals(1, captured.size());
          String plain = captured.getFirst().getContentText();
          assertTrue(plain.contains("Location: /data/b1"), plain);
          assertTrue(plain.contains("Cause: The files there are not rclone-encrypted"), plain);
          assertTrue(plain.contains("Probe exit: 1"), plain);
          assertFalse(plain.contains("Wrong password/salt"), plain);
          assertFalse(plain.contains("in '/data/b1'"), plain);

          captured.clear();
          // The probe that could not decide (an unrecognized backend failure) must not
          // claim the password is wrong either
          Dialogs.showValidationError(new AppContext(),
            new BitferryError("the existing content in '/data/c3' could not be checked against the encryption options "
              + "(rclone exited with code 2) [probe exit code 2, rclone reported: [ | NOTICE: something else | ]]"));
          String unchecked = captured.getFirst().getContentText();
          assertTrue(unchecked.contains("The existing content could not be checked against the encryption options."), unchecked);
          assertTrue(unchecked.contains("Cause: Rclone exited with code 2"), unchecked);
          assertFalse(unchecked.contains("Wrong password"), unchecked);
          assertFalse(unchecked.contains("in '/data/c3'"), unchecked);

          captured.clear();
          Dialogs.showValidationError(new AppContext(),
            new BitferryError("Restic repository at /tmp/repo does not accept the provided password (key rotation is only permitted through backup tasks)"));
          assertTrue(captured.getFirst().getContentText().contains("does not accept the provided password"));
          assertTrue(captured.getFirst().getContentText().contains("Repository: /tmp/repo"));
          assertTrue(captured.getFirst().getContentText().contains("Incorrect repository password"));
        } catch (Throwable t) {
          failure.set(t);
        } finally {
          done.countDown();
        }
      });
      assertTrue(done.await(10, TimeUnit.SECONDS));
      if (failure.get() != null) throw new AssertionError(failure.get());
    } finally {
      Dialogs.alertSink = origSink;
    }
  }

  @Test
  void structuredBitferryErrorRendersDetailCardAndCause() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    var origSink = Dialogs.alertSink;
    List<Alert> captured = new ArrayList<>();
    Dialogs.alertSink = captured::add;
    try {
      Platform.runLater(() -> {
        try {
          BitferryError error = BitferryError.structured("Bitferry volume storage could not be saved",
              new IOException("Read-only file system"))
            .volumeTag("Volume", "media")
            .path("Storage", "/mnt/media/.bitferry")
            .message("Bitferry volume media storage saving failure: Read-only file system")
            .build();
          Dialogs.showError(new AppContext(), "Save failed", error);
          assertEquals(1, captured.size());
          Alert alert = captured.getFirst();
          String text = alert.getContentText();
          assertTrue(text.contains("Bitferry volume storage could not be saved."), text);
          assertTrue(text.contains("Volume: media"), text);
          assertTrue(text.contains("Storage: /mnt/media/.bitferry"), text);
          assertTrue(text.contains("Cause: Read-only file system"), text);
          assertFalse(text.contains("storage saving failure:"), text);
        } catch (Throwable t) {
          failure.set(t);
        } finally {
          done.countDown();
        }
      });
      assertTrue(done.await(10, TimeUnit.SECONDS));
      if (failure.get() != null) throw new AssertionError(failure.get());
    } finally {
      Dialogs.alertSink = origSink;
    }
  }

  private static List<Text> collectTexts(Node root) {
    List<Text> out = new ArrayList<>();
    if (root instanceof Text t) {
      out.add(t);
    } else if (root instanceof TextFlow tf) {
      for (Node child : tf.getChildren()) out.addAll(collectTexts(child));
    } else if (root instanceof ScrollPane sp && sp.getContent() != null) {
      out.addAll(collectTexts(sp.getContent()));
    } else if (root instanceof Parent p) {
      for (Node child : p.getChildrenUnmodifiable()) out.addAll(collectTexts(child));
    }
    return out;
  }
}
