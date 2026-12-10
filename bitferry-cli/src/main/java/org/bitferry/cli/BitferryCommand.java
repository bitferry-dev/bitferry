package org.bitferry.cli;

import org.bitferry.*;
import org.bitferry.task.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Model.*;

/// Top-level Bitferry command line interface.
@Command(
  name = "bitferry",
  mixinStandardHelpOptions = true,
  versionProvider = BitferryCommand.VersionProvider.class,
  description = "File synchronization/backup automation tool.",
  subcommands = {
    InfoCommand.class,
    CreateCommand.class,
    DeleteCommand.class,
    ModifyCommand.class,
    ExecuteCommand.class,
    ServeCommand.class,
    RepairCommand.class
  }
)
public class BitferryCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public BitferryCommand() {}

  /// The runtime version information provider (the annotation values must be the
  /// compile-time constants while the library version is resolved from the
  /// build-provided version resource at runtime).
  // Explicit no-arg constructor: picocli instantiates the version provider reflectively.
  public static class VersionProvider implements IVersionProvider {

    public VersionProvider() {}

    @Override
    public String[] getVersion() {
      return versionLines(false);
    }
  }

  /// Build version lines for `-V`/`--version`, appending backend version details in verbose mode.
  static String[] versionLines(boolean verbose) {
    List<String> lines = new ArrayList<>();
    lines.add("bitferry " + Bitferry.VERSION);
    if (verbose) {
      lines.add("");
      lines.addAll(SystemExecutor.backendVersion("rclone"));
      lines.add("");
      lines.addAll(SystemExecutor.backendVersion("restic"));
    }
    return lines.toArray(String[]::new);
  }

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Override
  public CommonOptions commonOptions() {
    return options;
  }

  @Override
  public Integer call() {
    ParseResult parseResult = spec.commandLine().getParseResult();
    if (parseResult != null) {
      if (parseResult.hasMatchedOption("--install")) {
        throw new ParameterException(spec.commandLine(), "--install must be passed as the first argument to the AppImage.");
      }
      if (parseResult.hasMatchedOption("--uninstall")) {
        throw new ParameterException(spec.commandLine(), "--uninstall must be passed as the first argument to the AppImage.");
      }
    }
    // Invoked without subcommands: default to the info action
    InfoCommand info = new InfoCommand();
    info.spec = this.spec;
    return info.runWith(options);
  }
}
