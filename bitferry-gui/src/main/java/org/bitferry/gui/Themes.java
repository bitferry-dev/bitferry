package org.bitferry.gui;

import atlantafx.base.theme.*;
import javafx.application.*;
import javafx.beans.property.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.stage.*;

import java.net.*;
import java.util.*;

/// Centralized theme registry and switcher for the GUI.
///
/// <p>Supports the built-in JavaFX {@link Preset#MODENA} theme (default),
/// all named AtlantaFX themes, Transit Light / Dark, and Islands Light / Dark.
public final class Themes {

  /// Available GUI theme presets, persisted by their stable {@link #id()}.
  public enum Preset {
    MODENA("modena", "Modena (JavaFX default)"),
    PRIMER_LIGHT("primer-light", "Primer Light"),
    PRIMER_DARK("primer-dark", "Primer Dark"),
    NORD_LIGHT("nord-light", "Nord Light"),
    NORD_DARK("nord-dark", "Nord Dark"),
    CUPERTINO_LIGHT("cupertino-light", "Cupertino Light"),
    CUPERTINO_DARK("cupertino-dark", "Cupertino Dark"),
    DRACULA("dracula", "Dracula"),
    TRANSIT_LIGHT("transit-light", "Transit Light"),
    TRANSIT_DARK("transit-dark", "Transit Dark"),
    ISLANDS_LIGHT("islands-light", "Islands Light"),
    ISLANDS_DARK("islands-dark", "Islands Dark");

    private final String id;
    private final String label;

    Preset(String id, String label) {
      this.id = id;
      this.label = label;
    }

    /// Stable identifier persisted in user preferences.
    public String id() {
      return id;
    }

    /// Human-readable label shown in the theme selection menu.
    public String label() {
      return label;
    }

    /// Resolve a preset by its persisted identifier, falling back to {@link #MODENA}.
    public static Preset fromId(String id) {
      if (id == null || id.isBlank()) return MODENA;
      String normalized = id.trim().toLowerCase(Locale.ROOT);
      for (Preset preset : values()) {
        if (preset.id.equals(normalized)) return preset;
      }
      return MODENA;
    }
  }

  public static final String DEFAULT_ID = Preset.MODENA.id();

  private static final String APP_STYLESHEET = resolveStylesheet(Themes.class, "bitferry.css");
  private static final String MODENA_STYLESHEET = resolveStylesheet(Themes.class, "modena.css");
  private static final String TRANSIT_LIGHT_UA = com.pixelduke.transit.Style.LIGHT.getStyleStylesheetURL();
  private static final String TRANSIT_DARK_UA = com.pixelduke.transit.Style.DARK.getStyleStylesheetURL();
  private static final String TRANSIT_LIGHT_FALLBACK = resolveStylesheet(Themes.class, "transit-light.css");
  private static final String TRANSIT_DARK_FALLBACK = resolveStylesheet(Themes.class, "transit-dark.css");
  private static final String ISLANDS_BASE = com.chavaillaz.javafx.islands.theme.Theme.BASE_STYLESHEET;
  private static final List<String> ISLANDS_LIGHT_STYLES = com.chavaillaz.javafx.islands.theme.Theme.LIGHT.stylesheets();
  private static final List<String> ISLANDS_DARK_STYLES = com.chavaillaz.javafx.islands.theme.Theme.DARK.stylesheets();
  private static final String ISLANDS_FALLBACK = resolveStylesheet(Themes.class, "islands.css");

  private static final List<String> ALL_OVERRIDE_STYLESHEETS = buildOverrideStylesheetList();

  private static final BooleanProperty DARK_MODE = new SimpleBooleanProperty(false);
  private static final Set<Scene> TRACKED_SCENES = Collections.newSetFromMap(new WeakHashMap<>());
  private static final Set<DialogPane> TRACKED_DIALOG_PANES = Collections.newSetFromMap(new WeakHashMap<>());

  private static final ReadOnlyObjectWrapper<Preset> ACTIVE = new ReadOnlyObjectWrapper<>(Preset.MODENA);

  static ReadOnlyObjectProperty<Preset> presetProperty() {
    return ACTIVE.getReadOnlyProperty();
  }

  private Themes() {}

  /// Normalize a persisted theme identifier to a known preset ID.
  public static String normalizeId(String id) {
    return Preset.fromId(id).id();
  }

  /// Return the currently active theme preset.
  public static Preset currentPreset() {
    return ACTIVE.get();
  }

  /// Whether the currently active theme is a dark theme.
  public static boolean isDark() {
    return DARK_MODE.get();
  }

  /// Observable dark-mode flag updated whenever a theme is applied.
  public static ReadOnlyBooleanProperty darkModeProperty() {
    return DARK_MODE;
  }

  /// Apply the theme identified by {@code id} (unknown values fall back to {@link Preset#MODENA}).
  /// Must be called on the JavaFX application thread.
  public static void apply(String id) {
    apply(Preset.fromId(id));
  }

  /// Apply the given theme preset via AtlantaFX's {@link ThemeManager} and scene stylesheets.
  /// Must be called on the JavaFX application thread.
  public static void apply(Preset preset) {
    Preset target = preset == null ? Preset.MODENA : preset;
    Theme theme = resolveTheme(target);
    ThemeManager.instance().setTheme(theme);
    DARK_MODE.set(theme.isDarkMode());
    ACTIVE.set(target);
    syncThemeStylesheets(target);
  }

  /// Attach the application's semantic stylesheet (and any active theme overrides) to a {@link Scene}.
  public static void attachStylesheet(Scene scene) {
    if (scene == null) return;
    TRACKED_SCENES.add(scene);
    syncStylesheets(scene.getStylesheets(), currentPreset(), true);
  }

  /// Attach the application's semantic stylesheet (and any active theme overrides) to a {@link DialogPane}.
  public static void attachStylesheet(DialogPane pane) {
    if (pane == null) return;
    TRACKED_DIALOG_PANES.add(pane);
    syncStylesheets(pane.getStylesheets(), currentPreset(), true);
  }

  static Theme resolveTheme(Preset preset) {
    return switch (preset) {
      case MODENA -> Theme.of("Modena", Application.STYLESHEET_MODENA, false);
      case PRIMER_LIGHT -> new PrimerLight();
      case PRIMER_DARK -> new PrimerDark();
      case NORD_LIGHT -> new NordLight();
      case NORD_DARK -> new NordDark();
      case CUPERTINO_LIGHT -> new CupertinoLight();
      case CUPERTINO_DARK -> new CupertinoDark();
      case DRACULA -> new Dracula();
      case TRANSIT_LIGHT -> Theme.of("Transit Light", TRANSIT_LIGHT_UA, false);
      case TRANSIT_DARK -> Theme.of("Transit Dark", TRANSIT_DARK_UA, true);
      case ISLANDS_LIGHT -> Theme.of("Islands Light", Application.STYLESHEET_MODENA, false);
      case ISLANDS_DARK -> Theme.of("Islands Dark", Application.STYLESHEET_MODENA, true);
    };
  }

  private static void syncThemeStylesheets(Preset preset) {
    for (Scene scene : TRACKED_SCENES) {
      syncStylesheets(scene.getStylesheets(), preset, false);
    }
    for (DialogPane pane : TRACKED_DIALOG_PANES) {
      syncStylesheets(pane.getStylesheets(), preset, false);
    }
    try {
      for (Window window : Window.getWindows()) {
        Scene scene = window.getScene();
        if (scene != null && !TRACKED_SCENES.contains(scene) && !(scene.getRoot() instanceof DialogPane)) {
          syncStylesheets(scene.getStylesheets(), preset, false);
        }
      }
    } catch (RuntimeException ignored) {
      // Headless or toolkit not initialized yet
    }
  }

  private static void syncStylesheets(List<String> stylesheets, Preset preset, boolean ensureAppStylesheet) {
    stylesheets.removeAll(ALL_OVERRIDE_STYLESHEETS);
    List<String> desired = overridesFor(preset);
    if (!desired.isEmpty()) {
      int appIdx = APP_STYLESHEET != null ? stylesheets.indexOf(APP_STYLESHEET) : -1;
      int insertAt = appIdx >= 0 ? appIdx : stylesheets.size();
      stylesheets.addAll(insertAt, desired);
    }
    if (ensureAppStylesheet && APP_STYLESHEET != null && !stylesheets.contains(APP_STYLESHEET)) {
      stylesheets.add(APP_STYLESHEET);
    }
  }

  private static List<String> overridesFor(Preset preset) {
    return switch (preset) {
      case MODENA -> MODENA_STYLESHEET != null ? List.of(MODENA_STYLESHEET) : List.of();
      case TRANSIT_LIGHT -> TRANSIT_LIGHT_FALLBACK != null ? List.of(TRANSIT_LIGHT_FALLBACK) : List.of();
      case TRANSIT_DARK -> TRANSIT_DARK_FALLBACK != null ? List.of(TRANSIT_DARK_FALLBACK) : List.of();
      case ISLANDS_LIGHT -> islandsOverrides(ISLANDS_LIGHT_STYLES);
      case ISLANDS_DARK -> islandsOverrides(ISLANDS_DARK_STYLES);
      default -> List.of();
    };
  }

  private static List<String> islandsOverrides(List<String> themeStylesheets) {
    List<String> list = new ArrayList<>(themeStylesheets.size() + 2);
    list.addAll(themeStylesheets);
    list.add(ISLANDS_BASE);
    if (ISLANDS_FALLBACK != null) list.add(ISLANDS_FALLBACK);
    return List.copyOf(list);
  }

  private static List<String> buildOverrideStylesheetList() {
    List<String> list = new ArrayList<>();
    for (String s : new String[]{
        MODENA_STYLESHEET,
        TRANSIT_LIGHT_FALLBACK,
        TRANSIT_DARK_FALLBACK,
        ISLANDS_BASE,
        ISLANDS_FALLBACK
    }) {
      if (s != null) list.add(s);
    }
    list.addAll(ISLANDS_LIGHT_STYLES);
    list.addAll(ISLANDS_DARK_STYLES);
    return List.copyOf(list);
  }

  private static String resolveStylesheet(Class<?> owner, String name) {
    URL url = owner.getResource(name);
    return url != null ? url.toExternalForm() : null;
  }
}
