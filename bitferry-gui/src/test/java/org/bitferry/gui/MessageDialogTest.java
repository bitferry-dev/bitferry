package org.bitferry.gui;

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
          .preview("Preview (dry run)", List.of("line 1", "line 2"), "(empty)")
          .prompt("Add the location to the scanned locations?")
          .buttons(ButtonType.OK, ButtonType.CANCEL)
          .defaultButton(ButtonType.CANCEL)
          .build();

        assertEquals("Volume discovery", alert.getTitle());
        assertTrue(alert.getContentText().contains("not scanned for volumes"));
        assertTrue(alert.getContentText().contains("Volume: myvol"));
        assertTrue(alert.getContentText().contains("line 1\nline 2"));
        assertTrue(alert.getDialogPane().getContent() instanceof javafx.scene.layout.HBox);
        javafx.scene.layout.HBox outer = (javafx.scene.layout.HBox) alert.getDialogPane().getContent();
        assertEquals(javafx.geometry.Pos.CENTER_LEFT, outer.getAlignment());
        assertEquals(new javafx.geometry.Insets(14, 18, 10, 18), outer.getPadding());
        assertEquals(2, outer.getChildren().size());
        assertEquals(Double.MAX_VALUE, outer.getMaxWidth());
        assertEquals(Double.MAX_VALUE, outer.getMaxHeight());
        assertNull(alert.getDialogPane().getGraphic());
        alert.getDialogPane().applyCss();
        assertNull(alert.getDialogPane().getGraphic(), "subsequent CSS pass must not recreate DialogPane graphic");
        javafx.scene.Scene scene = alert.getDialogPane().getScene();
        scene.getRoot().applyCss();
        scene.getRoot().layout();
        double pw = alert.getDialogPane().prefWidth(-1);
        double ph = alert.getDialogPane().prefHeight(pw);
        assertTrue(pw < 700, "dialog prefWidth should be compact, was " + pw);
        assertTrue(ph < 500, "dialog prefHeight should be compact, was " + ph);

        // Resizing the dialog pane wider expands the interior content dynamically
        alert.getDialogPane().resizeRelocate(0, 0, 820, 480);
        alert.getDialogPane().layout();
        assertTrue(outer.getWidth() > 750, "outer container should expand with dialog width, was " + outer.getWidth());
        VBox inner = (VBox) outer.getChildren().get(1);
        assertTrue(inner.getWidth() > 650, "inner content should expand with dialog width, was " + inner.getWidth());

        List<Text> texts = collectTexts(alert.getDialogPane().getContent());
        Text volText = texts.stream().filter(t -> "myvol".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#00838f"), volText.getFill());

        Text staleText = texts.stream().filter(t -> "oldvol".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#c62828"), staleText.getFill());

        Text okText = texts.stream().filter(t -> "intact".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#2e7d32"), okText.getFill());

        Text pathText = texts.stream().filter(t -> "/tmp/example".equals(t.getText())).findFirst().orElseThrow();
        assertEquals(Color.web("#222222"), pathText.getFill());
        assertEquals(
          javafx.scene.text.Font.font("Monospace", javafx.scene.text.FontWeight.NORMAL,
            javafx.scene.text.Font.getDefault().getSize()).getFamily(),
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

  private static List<Text> collectTexts(Node root) {
    List<Text> out = new ArrayList<>();
    if (root instanceof Text t) {
      out.add(t);
    } else if (root instanceof TextFlow tf) {
      for (Node child : tf.getChildren()) out.addAll(collectTexts(child));
    } else if (root instanceof ScrollPane sp && sp.getContent() != null) {
      out.addAll(collectTexts(sp.getContent()));
    } else if (root instanceof javafx.scene.Parent p) {
      for (Node child : p.getChildrenUnmodifiable()) out.addAll(collectTexts(child));
    }
    return out;
  }
}
