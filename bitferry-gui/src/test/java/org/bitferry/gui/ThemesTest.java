package org.bitferry.gui;

import javafx.application.*;
import javafx.fxml.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.stage.*;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.prefs.*;

import static org.junit.jupiter.api.Assertions.*;

/// Tests for AtlantaFX theme resolution, runtime switching, preference persistence,
/// and MainController's theme menu wiring.
class ThemesTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static final Preferences prefs = Preferences.userNodeForPackage(WindowSettings.class);
  private static String savedTheme;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("the FX toolkit did not start");
    } catch (IllegalStateException ignored) {
      // Already started in this JVM
    }
    savedTheme = prefs.get("theme", null);
  }

  @AfterAll
  static void restoreTheme() throws Exception {
    if (savedTheme == null) {
      prefs.remove("theme");
    } else {
      prefs.put("theme", savedTheme);
    }
    prefs.flush();
    CountDownLatch reset = new CountDownLatch(1);
    Platform.runLater(() -> {
      Themes.apply(Themes.Preset.MODENA);
      reset.countDown();
    });
    reset.await(5, TimeUnit.SECONDS);
  }

  @Test
  void presetResolutionNormalizesUnknownAndCaseVariants() {
    assertEquals(12, Themes.Preset.values().length);
    assertEquals(Themes.Preset.MODENA, Themes.Preset.values()[0]);
    assertEquals("Modena (JavaFX default)", Themes.Preset.MODENA.label());
    assertEquals(Themes.Preset.MODENA.id(), Themes.DEFAULT_ID);
    assertEquals(Themes.Preset.MODENA, Themes.Preset.fromId(null));
    assertEquals(Themes.Preset.MODENA, Themes.Preset.fromId(""));
    assertEquals(Themes.Preset.MODENA, Themes.Preset.fromId("system"));
    assertEquals(Themes.Preset.MODENA, Themes.Preset.fromId("jmetro-light"));
    assertEquals(Themes.Preset.MODENA, Themes.Preset.fromId("nonexistent"));
    assertEquals(Themes.Preset.DRACULA, Themes.Preset.fromId("  DRACULA "));
    assertEquals("nord-dark", Themes.normalizeId("NORD-DARK"));
    assertEquals(Themes.Preset.TRANSIT_LIGHT, Themes.Preset.fromId("transit-light"));
    assertEquals(Themes.Preset.TRANSIT_DARK, Themes.Preset.fromId("transit-dark"));
    assertEquals(Themes.Preset.ISLANDS_LIGHT, Themes.Preset.fromId("islands-light"));
    assertEquals(Themes.Preset.ISLANDS_DARK, Themes.Preset.fromId("islands-dark"));
  }

  @Test
  void applyingThemesUpdatesUserAgentStylesheetAndDarkMode() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        Themes.apply(Themes.Preset.PRIMER_LIGHT);
        assertEquals(Themes.Preset.PRIMER_LIGHT, Themes.currentPreset());
        assertFalse(Themes.isDark());
        assertNotNull(Application.getUserAgentStylesheet());

        Themes.apply(Themes.Preset.DRACULA);
        assertEquals(Themes.Preset.DRACULA, Themes.currentPreset());
        assertTrue(Themes.isDark());
        assertNotNull(Application.getUserAgentStylesheet());

        Themes.apply(Themes.Preset.NORD_LIGHT);
        assertFalse(Themes.isDark());

        Themes.apply(Themes.Preset.CUPERTINO_DARK);
        assertTrue(Themes.isDark());

        Themes.apply(Themes.Preset.MODENA);
        assertEquals(Themes.Preset.MODENA, Themes.currentPreset());
        assertFalse(Themes.isDark());
        assertEquals(Application.STYLESHEET_MODENA, Application.getUserAgentStylesheet());

        Stage stage = new Stage();
        Scene scene = new Scene(new javafx.scene.layout.Pane());
        Themes.attachStylesheet(scene);
        stage.setScene(scene);
        assertEquals(2, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/modena.css"));
        assertTrue(scene.getStylesheets().get(1).endsWith("/bitferry.css"));

        // Switching away from Modena removes the fallback stylesheet from open windows
        Themes.apply(Themes.Preset.PRIMER_DARK);
        assertTrue(Themes.isDark());
        assertEquals(1, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/bitferry.css"));

        // Transit Light sets Transit UA stylesheet + light fallback while keeping standard skins
        Button btn = new Button("Click");
        TextField field = new TextField("abc");
        PasswordField pw = new PasswordField();
        ProgressBar bar = new ProgressBar(0.5);
        ScrollPane scroll = new ScrollPane(new javafx.scene.layout.Pane());
        ((javafx.scene.layout.Pane) scene.getRoot()).getChildren().addAll(btn, field, pw, bar, scroll);

        Themes.apply(Themes.Preset.TRANSIT_LIGHT);
        assertFalse(Themes.isDark());
        assertEquals(com.pixelduke.transit.Style.LIGHT.getStyleStylesheetURL(), Application.getUserAgentStylesheet());
        assertEquals(2, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/transit-light.css"));
        assertTrue(scene.getStylesheets().get(1).endsWith("/bitferry.css"));
        scene.getRoot().applyCss();
        assertNotNull(scroll.getSkin());
        assertFalse(scroll.getSkin().getClass().getName().startsWith("com.pixelduke.control.skin."));
        assertEquals(javafx.scene.paint.Color.web("#f3f3f3"),
            ((javafx.scene.layout.Region) scene.getRoot()).getBackground().getFills().getFirst().getFill());

        // Transit Dark sets Transit dark UA stylesheet + dark fallback and paints dark root background
        Themes.apply(Themes.Preset.TRANSIT_DARK);
        assertTrue(Themes.isDark());
        assertEquals(com.pixelduke.transit.Style.DARK.getStyleStylesheetURL(), Application.getUserAgentStylesheet());
        assertEquals(2, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/transit-dark.css"));
        assertTrue(scene.getStylesheets().get(1).endsWith("/bitferry.css"));
        scene.getRoot().applyCss();
        assertEquals(javafx.scene.paint.Color.web("#252525"),
            ((javafx.scene.layout.Region) scene.getRoot()).getBackground().getFills().getFirst().getFill());

        // Islands Light sets Modena UA + IslandsFX light/base/fallback stylesheets
        Themes.apply(Themes.Preset.ISLANDS_LIGHT);
        assertFalse(Themes.isDark());
        assertEquals(Application.STYLESHEET_MODENA, Application.getUserAgentStylesheet());
        assertEquals(4, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/light.css"));
        assertTrue(scene.getStylesheets().get(1).endsWith("/base.css"));
        assertTrue(scene.getStylesheets().get(2).endsWith("/islands.css"));
        assertTrue(scene.getStylesheets().get(3).endsWith("/bitferry.css"));
        scene.getRoot().applyCss();
        assertEquals(javafx.scene.paint.Color.web("#E9EAEE"),
            ((javafx.scene.layout.Region) scene.getRoot()).getBackground().getFills().getFirst().getFill());

        // Islands Dark sets Modena UA + IslandsFX dark/base/fallback stylesheets
        Themes.apply(Themes.Preset.ISLANDS_DARK);
        assertTrue(Themes.isDark());
        assertEquals(Application.STYLESHEET_MODENA, Application.getUserAgentStylesheet());
        assertEquals(4, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/dark.css"));
        assertTrue(scene.getStylesheets().get(1).endsWith("/base.css"));
        assertTrue(scene.getStylesheets().get(2).endsWith("/islands.css"));
        assertTrue(scene.getStylesheets().get(3).endsWith("/bitferry.css"));
        scene.getRoot().applyCss();
        assertEquals(javafx.scene.paint.Color.web("#26282C"),
            ((javafx.scene.layout.Region) scene.getRoot()).getBackground().getFills().getFirst().getFill());

        // Switching from IslandsFX/Transit back to AtlantaFX removes fallback stylesheets cleanly
        Themes.apply(Themes.Preset.PRIMER_DARK);
        assertEquals(1, scene.getStylesheets().size());
        assertTrue(scene.getStylesheets().get(0).endsWith("/bitferry.css"));
        scene.getRoot().applyCss();
        assertNotNull(btn.getSkin());
        assertNotNull(field.getSkin());
        assertNotNull(scroll.getSkin());

        stage.close();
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
  void themeMenuSelectsAndPersistsChosenPreset() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        FXMLLoader loader = new FXMLLoader(Main.class.getResource("/org/bitferry/gui/main.fxml"));
        Parent root = loader.load();
        Scene scene = new Scene(root);
        Themes.attachStylesheet(scene);
        assertEquals(1, scene.getStylesheets().size());
        Themes.attachStylesheet(scene);
        assertEquals(1, scene.getStylesheets().size(), "stylesheet should not be attached twice");

        MainController controller = loader.getController();
        WindowSettings settings = new WindowSettings();
        settings.theme(Themes.Preset.NORD_DARK.id());
        controller.init(new AppContext(), settings);

        var themeMenuField = MainController.class.getDeclaredField("themeMenu");
        themeMenuField.setAccessible(true);
        Menu themeMenu = (Menu) themeMenuField.get(controller);
        assertNotNull(themeMenu);

        List<RadioMenuItem> radios = themeMenu.getItems().stream()
            .filter(RadioMenuItem.class::isInstance)
            .map(RadioMenuItem.class::cast)
            .toList();
        assertEquals(Themes.Preset.values().length, radios.size());
        assertEquals(Themes.Preset.MODENA, radios.get(0).getUserData());
        assertInstanceOf(SeparatorMenuItem.class, themeMenu.getItems().get(1));
        assertInstanceOf(SeparatorMenuItem.class, themeMenu.getItems().get(9));
        assertEquals(Themes.Preset.TRANSIT_LIGHT, radios.get(8).getUserData());
        assertEquals(Themes.Preset.TRANSIT_DARK, radios.get(9).getUserData());
        assertInstanceOf(SeparatorMenuItem.class, themeMenu.getItems().get(12));
        assertEquals(Themes.Preset.ISLANDS_LIGHT, radios.get(10).getUserData());
        assertEquals(Themes.Preset.ISLANDS_DARK, radios.get(11).getUserData());

        RadioMenuItem nordDarkItem = radios.stream()
            .filter(item -> item.getUserData() == Themes.Preset.NORD_DARK)
            .findFirst().orElseThrow();
        assertTrue(nordDarkItem.isSelected());

        RadioMenuItem draculaItem = radios.stream()
            .filter(item -> item.getUserData() == Themes.Preset.DRACULA)
            .findFirst().orElseThrow();
        draculaItem.fire();
        assertEquals(Themes.Preset.DRACULA, Themes.currentPreset());
        assertEquals(Themes.Preset.DRACULA.id(), settings.theme());
        assertEquals(Themes.Preset.DRACULA.id(), WindowSettings.load().theme());
        assertTrue(Themes.isDark());

        Stage stage = new Stage();
        stage.setScene(scene);
        settings.capture(stage, 0.62, false, false);
        stage.close();

        WindowSettings reloaded = WindowSettings.load();
        assertEquals(Themes.Preset.DRACULA.id(), reloaded.theme());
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
  void dialogCenterOnScreenAdaptsSizeToActiveTheme() throws Exception {
    CountDownLatch shown = new CountDownLatch(1);
    CountDownLatch settled = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    AtomicReference<Dialog<ButtonType>> dialogRef = new AtomicReference<>();

    Platform.runLater(() -> {
      try {
        Themes.apply(Themes.Preset.DRACULA);
        ChainPickerController picker = ChainPickerController.load(List.of(), org.bitferry.endpoint.EndpointChain.Side.SOURCE);
        Dialog<ButtonType> dialog = new Dialog<>();
        dialog.setTitle("Select chained endpoint");
        dialog.setHeaderText("Pick an existing task's intact endpoint");
        dialog.setResizable(true);
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        dialog.getDialogPane().setContent(picker.pane());
        Dialogs.centerOnScreen(dialog, null);
        dialogRef.set(dialog);
        dialog.show();
        shown.countDown();
      } catch (Throwable t) {
        failure.set(t);
        shown.countDown();
      }
    });
    assertTrue(shown.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
    Thread.sleep(150);

    Platform.runLater(() -> {
      try {
        Dialog<ButtonType> dialog = dialogRef.get();
        Window window = dialog.getDialogPane().getScene().getWindow();
        assertTrue(dialog.getDialogPane().getWidth() >= 1060,
            () -> "dialog pane must fit chain picker width, was " + dialog.getDialogPane().getWidth()
                + " (pref=" + dialog.getDialogPane().prefWidth(-1)
                + ", max=" + dialog.getDialogPane().maxWidth(-1)
                + ", window=" + window.getWidth()
                + ", winMax=" + ((Stage) window).getMaxWidth() + ")");
        assertTrue(dialog.getDialogPane().getHeight() > 440, "dialog pane must include header and button bar height");
        var visualBounds = Screen.getPrimary().getVisualBounds();
        double expectedMinWidth = Math.min(dialog.getDialogPane().getWidth(), visualBounds.getWidth());
        double expectedMinHeight = Math.min(dialog.getDialogPane().getHeight(), visualBounds.getHeight());
        assertTrue(window.getWidth() >= expectedMinWidth,
            () -> "window width (" + window.getWidth() + ") must fit themed dialog pane ("
                + dialog.getDialogPane().getWidth() + ") within screen width (" + visualBounds.getWidth() + ")");
        assertTrue(window.getHeight() >= expectedMinHeight,
            () -> "window height (" + window.getHeight() + ") must fit themed dialog pane ("
                + dialog.getDialogPane().getHeight() + ") within screen height (" + visualBounds.getHeight() + ")");
        dialog.close();
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        Themes.apply(Themes.Preset.MODENA);
        settled.countDown();
      }
    });
    assertTrue(settled.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }
}
