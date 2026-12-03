package org.bitferry.cli;

import org.bitferry.*;
import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import org.fusesource.jansi.AnsiConsole;
import org.fusesource.jansi.AnsiPrintStream;
import org.fusesource.jansi.AnsiType;
import org.fusesource.jansi.io.*;
import picocli.*;
import picocli.CommandLine.Help.*;
import picocli.CommandLine.Model.*;

/// The bitferry command line interface entry point.
public final class Main {

  private Main() {}

  /// Check whether the debug flag was matched at any command level of the parse result.
  public static boolean isDebug(picocli.CommandLine.ParseResult parseResult) {
    if (parseResult == null) return false;
    for (CommandLine cl : parseResult.asCommandLineList()) {
      picocli.CommandLine.ParseResult pr = cl.getParseResult();
      if (pr != null && pr.hasMatchedOption("--debug")) {
        return true;
      }
    }
    return false;
  }

  /// Whether the CLI is running inside a Linux AppImage (detected via the AppRun / runtime environment,
  /// excluding direct runs from an extracted AppDir/AppRun where --install cannot self-copy).
  static boolean isAppImage() {
    return isAppImagePath(System.getenv("BITFERRY_APPIMAGE"))
      || isAppImagePath(System.getenv("APPIMAGE"));
  }

  static boolean isAppImagePath(String value) {
    if (value == null || value.isBlank()) return false;
    Path name = Path.of(value).getFileName();
    return name != null && !"AppRun".equals(name.toString());
  }

  /// Construct and configure a [CommandLine] instance for Bitferry.
  public static CommandLine createCommandLine() {
    return createCommandLine(isAppImage());
  }

  /// Construct and configure a [CommandLine] instance, optionally exposing the AppImage-only
  /// integration options in the top-level usage help.
  static CommandLine createCommandLine(boolean appImage) {
    BitferryCommand root = new BitferryCommand();
    CommandLine cmd = new CommandLine(root);
    if (appImage) {
      cmd.getCommandSpec().addOption(OptionSpec.builder("--install")
        .type(boolean.class)
        .description("Install this AppImage for the current user (desktop menu entry and PATH).")
        .build());
      cmd.getCommandSpec().addOption(OptionSpec.builder("--uninstall")
        .type(boolean.class)
        .description("Remove the per-user AppImage installation.")
        .build());
    }
    String[] description = cmd.getCommandSpec().usageMessage().description();
    String[] descriptionWithProjectHome = java.util.Arrays.copyOf(description, description.length + 1);
    descriptionWithProjectHome[description.length] = "Project home: " + Bitferry.PROJECT_HOME;
    cmd.getCommandSpec().usageMessage().description(descriptionWithProjectHome);
    cmd.setHelpFactory(VerboseHelp.INSTANCE);
    cmd.setExecutionExceptionHandler((ex, commandLine, parseResult) -> {
      if (ex instanceof BitferryError) {
        commandLine.getErr().println(Ansi.AUTO.string("@|bold,red Error:|@ " + ex.getMessage()));
        // The debug flag may be supplied at any command level of the hierarchy
        boolean debug = parseResult != null && isDebug(parseResult);
        if (debug && ex.getCause() != null) {
          ex.printStackTrace(commandLine.getErr());
        }
        return 1;
      }
      commandLine.getErr().println(Ansi.AUTO.string("@|bold,red Error:|@ " + ex.getMessage()));
      ex.printStackTrace(commandLine.getErr());
      return 1;
    });
    cmd.setParameterExceptionHandler((ex, args) -> {
      PrintWriter err = ex.getCommandLine() != null ? ex.getCommandLine().getErr() : new PrintWriter(System.err, true);
      CommandLine.UnmatchedArgumentException.printSuggestions(ex, err);
      err.println(Ansi.AUTO.string("@|bold,red Error:|@ " + ex.getMessage()));
      err.println("Try 'bitferry --help' for usage.");
      return 2;
    });
    return cmd;
  }

  public static void main(String[] args) {
    // The jansi console translates the ANSI escapes and carries the unicode through
    // the Windows console API (WriteConsoleW): on modern Windows VirtualTerminal
    // mode writes narrow bytes using stdout/stderr.encoding, so we force UTF-8
    // properties and route real Win32 console handles through WriteConsoleW.
    installConsole();
    // The unicode axis of the rendering matrix: probe once, before any output —
    // the colors ride the picocli Ansi.AUTO tty detection (the orthogonal axis)
    Symbols.unicode(CliUtils.unicodeCapable());
    // The compact single-line console logging in place of the verbose JUL blocks
    ConsoleLog.compact();
    int exitCode;
    try {
      CommandLine cmd = createCommandLine();
      exitCode = cmd.execute(args);
    } finally {
      AnsiConsole.systemUninstall();
    }
    System.exit(exitCode);
  }

  // Jansi marks AnsiConsole.out/err deprecated in favor of out()/err(), but Picocli's
  // Ansi.AUTO checks AnsiConsole.out == System.out and systemUninstall() uninstalls them.
  @SuppressWarnings("deprecation")
  private static void installConsole() {
    boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    long outHandle = 0L;
    long errHandle = 0L;
    if (windows) {
      boolean jnaReady = false;
      try {
        outHandle = WindowsConsole.consoleHandle(true);
        errHandle = WindowsConsole.consoleHandle(false);
        jnaReady = true;
      } catch (LinkageError ignored) {
        // Without JNA, avoid forcing UTF-8 onto a console whose active code page is unknown.
      }
      if (jnaReady) {
        System.setProperty("stdout.encoding", "UTF-8");
        System.setProperty("stderr.encoding", "UTF-8");
      }
    }
    AnsiConsole.systemInstall();
    if (outHandle != 0L && AnsiConsole.out instanceof AnsiPrintStream ps) {
      AnsiPrintStream wide = wrapWindowsConsole(ps, outHandle);
      AnsiConsole.out = wide;
      System.setOut(wide);
    }
    if (errHandle != 0L && AnsiConsole.err instanceof AnsiPrintStream ps) {
      AnsiPrintStream wide = wrapWindowsConsole(ps, errHandle);
      AnsiConsole.err = wide;
      System.setErr(wide);
    }
  }

  private static AnsiPrintStream wrapWindowsConsole(AnsiPrintStream ps, long handle) {
    if (ps.getType() != AnsiType.VirtualTerminal && ps.getType() != AnsiType.Emulation) {
      return ps;
    }
    OutputStream wide = WindowsConsole.openStream(handle);
    AnsiProcessor processor = null;
    if (ps.getType() == AnsiType.Emulation) {
      try {
        processor = new WindowsAnsiProcessor(wide, handle);
      } catch (IOException ignored) {
        // Fall back to plain output without legacy attribute emulation.
      }
    }
    AnsiOutputStream aos = new AnsiOutputStream(
      wide,
      ps::getTerminalWidth,
      ps.getMode(),
      processor,
      ps.getType(),
      ps.getColors(),
      StandardCharsets.UTF_8,
      ps::install,
      ps::uninstall,
      ps.isResetAtUninstall());
    try {
      return new AnsiPrintStream(aos, true, StandardCharsets.UTF_8.name());
    } catch (UnsupportedEncodingException e) {
      throw new UncheckedIOException(e);
    }
  }
}
