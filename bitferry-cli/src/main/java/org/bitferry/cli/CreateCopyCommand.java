package org.bitferry.cli;

import org.bitferry.task.*;
import picocli.CommandLine.*;

/// Create a one-way copy task for new and changed files.
@Command(name = "copy", aliases = {"c"}, description = "Create copy task.")
public class CreateCopyCommand extends RcloneTaskCommand {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public CreateCopyCommand() {}

  @Override
  protected TaskFactory taskFactory() {
    return Copy::new;
  }
}
