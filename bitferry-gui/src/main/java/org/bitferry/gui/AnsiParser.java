package org.bitferry.gui;

import javafx.scene.Node;
import javafx.scene.paint.Color;
import javafx.scene.text.*;

import java.util.*;

/// Parses terminal text containing ANSI escape sequences (the SGR color and style
/// codes, the OSC payload skipping) into styled JavaFX Text nodes.
public final class AnsiParser {

  public static final Color DEFAULT_FG = Color.web("#222222");
  public static final Color DIM_FG = Color.web("#6e7781");

  // Standard ANSI foreground colors (30-37) - tuned for readability on light backgrounds
  public static final Color BLACK = Color.web("#24292e");
  public static final Color RED = Color.web("#cf222e");
  public static final Color GREEN = Color.web("#1a7f37");
  public static final Color YELLOW = Color.web("#9a6700");
  public static final Color BLUE = Color.web("#0969da");
  public static final Color MAGENTA = Color.web("#8250df");
  public static final Color CYAN = Color.web("#1b7c83");
  public static final Color WHITE = Color.web("#57606a");

  // Bright ANSI foreground colors (90-97)
  public static final Color BRIGHT_BLACK = Color.web("#57606a");
  public static final Color BRIGHT_RED = Color.web("#a40e26");
  public static final Color BRIGHT_GREEN = Color.web("#116329");
  public static final Color BRIGHT_YELLOW = Color.web("#b07000");
  public static final Color BRIGHT_BLUE = Color.web("#1565c0");
  public static final Color BRIGHT_MAGENTA = Color.web("#9933cc");
  public static final Color BRIGHT_CYAN = Color.web("#00838f");
  public static final Color BRIGHT_WHITE = Color.web("#24292e");

  // Dark-background ANSI palette
  public static final Color DARK_DEFAULT_FG = Color.web("#c9d1d9");
  public static final Color DARK_DIM_FG = Color.web("#8b949e");
  public static final Color DARK_BLACK = Color.web("#6e7681");
  public static final Color DARK_RED = Color.web("#ff7b72");
  public static final Color DARK_GREEN = Color.web("#3fb950");
  public static final Color DARK_YELLOW = Color.web("#d29922");
  public static final Color DARK_BLUE = Color.web("#58a6ff");
  public static final Color DARK_MAGENTA = Color.web("#bc8cff");
  public static final Color DARK_CYAN = Color.web("#39c5cf");
  public static final Color DARK_WHITE = Color.web("#b1bac4");
  public static final Color DARK_BRIGHT_BLACK = Color.web("#8b949e");
  public static final Color DARK_BRIGHT_RED = Color.web("#ffa198");
  public static final Color DARK_BRIGHT_GREEN = Color.web("#56d364");
  public static final Color DARK_BRIGHT_YELLOW = Color.web("#e3b341");
  public static final Color DARK_BRIGHT_BLUE = Color.web("#79c0ff");
  public static final Color DARK_BRIGHT_MAGENTA = Color.web("#d2a8ff");
  public static final Color DARK_BRIGHT_CYAN = Color.web("#56d4dd");
  public static final Color DARK_BRIGHT_WHITE = Color.web("#f0f6fc");

  private enum Slot {
    DEFAULT(DEFAULT_FG, DARK_DEFAULT_FG, DIM_FG, DARK_DIM_FG),
    BLACK(AnsiParser.BLACK, DARK_BLACK),
    RED(AnsiParser.RED, DARK_RED),
    GREEN(AnsiParser.GREEN, DARK_GREEN),
    YELLOW(AnsiParser.YELLOW, DARK_YELLOW),
    BLUE(AnsiParser.BLUE, DARK_BLUE),
    MAGENTA(AnsiParser.MAGENTA, DARK_MAGENTA),
    CYAN(AnsiParser.CYAN, DARK_CYAN),
    WHITE(AnsiParser.WHITE, DARK_WHITE),
    BRIGHT_BLACK(AnsiParser.BRIGHT_BLACK, DARK_BRIGHT_BLACK),
    BRIGHT_RED(AnsiParser.BRIGHT_RED, DARK_BRIGHT_RED),
    BRIGHT_GREEN(AnsiParser.BRIGHT_GREEN, DARK_BRIGHT_GREEN),
    BRIGHT_YELLOW(AnsiParser.BRIGHT_YELLOW, DARK_BRIGHT_YELLOW),
    BRIGHT_BLUE(AnsiParser.BRIGHT_BLUE, DARK_BRIGHT_BLUE),
    BRIGHT_MAGENTA(AnsiParser.BRIGHT_MAGENTA, DARK_BRIGHT_MAGENTA),
    BRIGHT_CYAN(AnsiParser.BRIGHT_CYAN, DARK_BRIGHT_CYAN),
    BRIGHT_WHITE(AnsiParser.BRIGHT_WHITE, DARK_BRIGHT_WHITE);

    final Color light;
    final Color dark;
    final Color lightDim;
    final Color darkDim;

    Slot(Color light, Color dark) {
      this(light, dark, applyDim(light), applyDim(dark));
    }

    Slot(Color light, Color dark, Color lightDim, Color darkDim) {
      this.light = light;
      this.dark = dark;
      this.lightDim = lightDim;
      this.darkDim = darkDim;
    }

    Color color(boolean isDark) {
      return isDark ? dark : light;
    }

    Color dimColor(boolean isDark) {
      return isDark ? darkDim : lightDim;
    }
  }

  private static Color applyDim(Color c) {
    return Color.color(c.getRed(), c.getGreen(), c.getBlue(), 0.65);
  }

  private static final Font FONT_NORMAL = Font.font("Monospaced", FontWeight.NORMAL, FontPosture.REGULAR, 12);
  private static final Font FONT_BOLD = Font.font("Monospaced", FontWeight.BOLD, FontPosture.REGULAR, 12);
  private static final Font FONT_ITALIC = Font.font("Monospaced", FontWeight.NORMAL, FontPosture.ITALIC, 12);
  private static final Font FONT_BOLD_ITALIC = Font.font("Monospaced", FontWeight.BOLD, FontPosture.ITALIC, 12);

  private static final Map<Color, Color> LIGHT_TO_DARK = buildRecolorMap(true);
  private static final Map<Color, Color> DARK_TO_LIGHT = buildRecolorMap(false);

  private static Map<Color, Color> buildRecolorMap(boolean toDark) {
    Map<Color, Color> map = new HashMap<>(Slot.values().length * 2);
    for (Slot slot : Slot.values()) {
      Color from = toDark ? slot.light : slot.dark;
      Color to = toDark ? slot.dark : slot.light;
      map.putIfAbsent(from, to);
      Color fromDim = toDark ? slot.lightDim : slot.darkDim;
      Color toDim = toDark ? slot.darkDim : slot.lightDim;
      map.putIfAbsent(fromDim, toDim);
    }
    return Map.copyOf(map);
  }

  private AnsiParser() {}

  /// Parse a line of text using the currently active theme polarity.
  public static List<Text> parseLine(String line) {
    return parseLine(line, Themes.isDark());
  }

  /// Parse a line of text, extracting ANSI SGR sequences into styled Text nodes
  /// with a trailing newline for either light or dark backgrounds.
  public static List<Text> parseLine(String line, boolean dark) {
    return parseLine(line, dark, true);
  }

  /// Parse a line of text, extracting ANSI SGR sequences into styled Text nodes
  /// for either light or dark backgrounds, optionally appending a trailing newline.
  public static List<Text> parseLine(String line, boolean dark, boolean trailingNewline) {
    List<Text> result = new ArrayList<>();
    if (line == null || line.isEmpty()) {
      Text empty = new Text(trailingNewline ? "\n" : "");
      empty.setFont(getFont(false, false));
      applyColor(empty, Slot.DEFAULT, null, false, dark);
      result.add(empty);
      return result;
    }

    boolean bold = false;
    boolean dim = false;
    boolean italic = false;
    boolean underline = false;
    Slot fgSlot = Slot.DEFAULT;
    Color customColor = null;

    StringBuilder currentText = new StringBuilder();

    int i = 0;
    int len = line.length();

    while (i < len) {
      char c = line.charAt(i);
      if (c == '\u001B' && i + 1 < len) {
        char kind = line.charAt(i + 1);
        if (kind == '[') { // CSI (the SGR and the cursor sequences)
          int j = i + 2;
          while (j < len && (line.charAt(j) < 0x40 || line.charAt(j) > 0x7E)) {
            j++;
          }
          if (j >= len) {
            // The truncated sequence (the output chunked mid-escape): the remainder
            // is dropped - rendering the raw escape bytes as text would corrupt the log
            break;
          }
          char finalChar = line.charAt(j);
          if (finalChar == 'm') {
            if (currentText.length() > 0) {
              result.add(createText(currentText.toString(), bold, dim, italic, underline, fgSlot, customColor, dark));
              currentText.setLength(0);
            }
            String params = line.substring(i + 2, j);
            if (params.isEmpty()) {
              bold = false;
              dim = false;
              italic = false;
              underline = false;
              fgSlot = Slot.DEFAULT;
              customColor = null;
            } else {
              String[] tokens = params.split(";");
              for (int t = 0; t < tokens.length; t++) {
                if (tokens[t].isEmpty()) continue;
                int code;
                try {
                  code = Integer.parseInt(tokens[t]);
                } catch (NumberFormatException ignored) {
                  continue;
                }
                switch (code) {
                  case 0 -> {
                    bold = false;
                    dim = false;
                    italic = false;
                    underline = false;
                    fgSlot = Slot.DEFAULT;
                    customColor = null;
                  }
                  case 1 -> bold = true;
                  case 2 -> dim = true;
                  case 3 -> italic = true;
                  case 4 -> underline = true;
                  case 21, 22 -> {
                    bold = false;
                    dim = false;
                  }
                  case 23 -> italic = false;
                  case 24 -> underline = false;
                  case 30 -> { fgSlot = Slot.BLACK; customColor = null; }
                  case 31 -> { fgSlot = Slot.RED; customColor = null; }
                  case 32 -> { fgSlot = Slot.GREEN; customColor = null; }
                  case 33 -> { fgSlot = Slot.YELLOW; customColor = null; }
                  case 34 -> { fgSlot = Slot.BLUE; customColor = null; }
                  case 35 -> { fgSlot = Slot.MAGENTA; customColor = null; }
                  case 36 -> { fgSlot = Slot.CYAN; customColor = null; }
                  case 37 -> { fgSlot = Slot.WHITE; customColor = null; }
                  case 39 -> { fgSlot = Slot.DEFAULT; customColor = null; }
                  case 90 -> { fgSlot = Slot.BRIGHT_BLACK; customColor = null; }
                  case 91 -> { fgSlot = Slot.BRIGHT_RED; customColor = null; }
                  case 92 -> { fgSlot = Slot.BRIGHT_GREEN; customColor = null; }
                  case 93 -> { fgSlot = Slot.BRIGHT_YELLOW; customColor = null; }
                  case 94 -> { fgSlot = Slot.BRIGHT_BLUE; customColor = null; }
                  case 95 -> { fgSlot = Slot.BRIGHT_MAGENTA; customColor = null; }
                  case 96 -> { fgSlot = Slot.BRIGHT_CYAN; customColor = null; }
                  case 97 -> { fgSlot = Slot.BRIGHT_WHITE; customColor = null; }
                  case 38 -> {
                    if (t + 4 < tokens.length && "2".equals(tokens[t + 1])) {
                      try {
                        int r = Integer.parseInt(tokens[t + 2]);
                        int g = Integer.parseInt(tokens[t + 3]);
                        int b = Integer.parseInt(tokens[t + 4]);
                        fgSlot = null;
                        customColor = Color.rgb(Math.min(255, Math.max(0, r)),
                                                Math.min(255, Math.max(0, g)),
                                                Math.min(255, Math.max(0, b)));
                      } catch (NumberFormatException ignored) {}
                      t += 4;
                    } else if (t + 2 < tokens.length && "5".equals(tokens[t + 1])) {
                      try {
                        int n = Integer.parseInt(tokens[t + 2]);
                        if (n >= 0 && n < 16) {
                          fgSlot = slotForAnsi16(n);
                          customColor = null;
                        } else {
                          fgSlot = null;
                          customColor = color256(n, dark);
                        }
                      } catch (NumberFormatException ignored) {}
                      t += 2;
                    }
                  }
                  default -> {}
                }
              }
            }
          }
          i = j + 1;
          continue;
        }
        if (kind == ']') { // OSC (the window titles, the hyperlinks): the payload is
          // skipped up to the BEL or the ST (ESC \) terminator - it must never render
          int j = i + 2;
          while (j < len) {
            if (line.charAt(j) == '\u0007') { j++; break; }
            if (line.charAt(j) == '\u001B' && j + 1 < len && line.charAt(j + 1) == '\\') { j += 2; break; }
            j++;
          }
          // The unterminated payload drops the remainder of the line (mirroring the
          // truncated CSI above)
          i = Math.min(j, len);
          continue;
        }
        // The other two-byte ESC families (the charset shifts etc.): consume the pair
        i += 2;
        continue;
      }
      currentText.append(c);
      i++;
    }

    if (currentText.length() > 0) {
      result.add(createText(currentText.toString(), bold, dim, italic, underline, fgSlot, customColor, dark));
    }

    if (result.isEmpty()) {
      Text nl = new Text(trailingNewline ? "\n" : "");
      nl.setFont(getFont(false, false));
      applyColor(nl, Slot.DEFAULT, null, false, dark);
      result.add(nl);
    } else if (trailingNewline) {
      Text last = result.get(result.size() - 1);
      last.setText(last.getText() + "\n");
    }

    return result;
  }

  /// Re-tint already rendered log nodes in a [TextFlow] after switching between light and dark themes.
  public static void recolor(TextFlow flow, boolean dark) {
    if (flow == null) return;
    Map<Color, Color> map = dark ? LIGHT_TO_DARK : DARK_TO_LIGHT;
    for (Node node : flow.getChildren()) {
      if (node instanceof Text text && text.getFill() instanceof Color fill) {
        Color mapped = map.get(fill);
        if (mapped != null) {
          text.setFill(mapped);
        }
      }
    }
  }

  /// Strip all ANSI escape sequences from the string.
  public static String stripAnsi(String text) {
    if (text == null || text.isEmpty()) return text;
    // Mirrors the parseLine state machine: the SGR/CSI sequences; the OSC payloads
    // (the titles, the hyperlinks) up to their BEL/ST terminator (an unterminated
    // payload rides to the end); the truncated (line-split) sequences
    return text
      .replaceAll("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)?", "")
      .replaceAll("\u001B\\[[\\u0020-\\u003F]*[\\u0040-\\u007E]?", "");
  }

  private static Text createText(String content, boolean bold, boolean dim, boolean italic, boolean underline,
                                 Slot fgSlot, Color customColor, boolean dark) {
    if (content.endsWith("\r")) {
      content = content.substring(0, content.length() - 1);
    }
    Text text = new Text(content);
    text.setFont(getFont(bold, italic));
    applyColor(text, fgSlot, customColor, dim, dark);
    if (underline) {
      text.setUnderline(true);
    }
    return text;
  }

  private static void applyColor(Text text, Slot fgSlot, Color customColor, boolean dim, boolean dark) {
    if (fgSlot != null) {
      text.setFill(dim ? fgSlot.dimColor(dark) : fgSlot.color(dark));
      return;
    }
    Color fill = customColor != null ? customColor : (dark ? DARK_DEFAULT_FG : DEFAULT_FG);
    text.setFill(dim ? applyDim(fill) : fill);
  }

  private static Font getFont(boolean bold, boolean italic) {
    if (bold) return italic ? FONT_BOLD_ITALIC : FONT_BOLD;
    return italic ? FONT_ITALIC : FONT_NORMAL;
  }

  private static Slot slotForAnsi16(int n) {
    return switch (n) {
      case 0 -> Slot.BLACK;
      case 1 -> Slot.RED;
      case 2 -> Slot.GREEN;
      case 3 -> Slot.YELLOW;
      case 4 -> Slot.BLUE;
      case 5 -> Slot.MAGENTA;
      case 6 -> Slot.CYAN;
      case 7 -> Slot.WHITE;
      case 8 -> Slot.BRIGHT_BLACK;
      case 9 -> Slot.BRIGHT_RED;
      case 10 -> Slot.BRIGHT_GREEN;
      case 11 -> Slot.BRIGHT_YELLOW;
      case 12 -> Slot.BRIGHT_BLUE;
      case 13 -> Slot.BRIGHT_MAGENTA;
      case 14 -> Slot.BRIGHT_CYAN;
      default -> Slot.BRIGHT_WHITE;
    };
  }

  private static Color color256(int n, boolean dark) {
    if (n < 0 || n > 255) return dark ? DARK_DEFAULT_FG : DEFAULT_FG;
    if (n < 16) {
      return slotForAnsi16(n).color(dark);
    }
    if (n < 232) {
      int idx = n - 16;
      int r = idx / 36;
      int g = (idx % 36) / 6;
      int b = idx % 6;
      int red = r > 0 ? r * 40 + 55 : 0;
      int green = g > 0 ? g * 40 + 55 : 0;
      int blue = b > 0 ? b * 40 + 55 : 0;
      return Color.rgb(red, green, blue);
    }
    int gray = (n - 232) * 10 + 8;
    return Color.rgb(gray, gray, gray);
  }
}
