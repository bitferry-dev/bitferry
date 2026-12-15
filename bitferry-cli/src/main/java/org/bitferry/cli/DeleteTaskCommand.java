package org.bitferry.cli;

import org.bitferry.*;
import org.bitferry.task.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.*;

/// Delete existing tasks whose tags match specified tags.
@Command(name = "task", aliases = {"t"}, mixinStandardHelpOptions = true, description = "Delete existing tasks whose tags match specified tags.")
public class DeleteTaskCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public DeleteTaskCommand() {}

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Parameters(arity = "1..*", description = "Tags matching tasks to delete.", paramLabel = "TAGS")
  List<String> tags;

  @Override
  public CommonOptions commonOptions() {
    return options;
  }

  @Override
  public Integer call() {
    CommonOptions opts = CliUtils.resolveOptions(spec, options);
    Manager m = CliUtils.restoreManager(spec, opts);
    boolean incomplete = CliUtils.noteLoadErrors(spec, m);
    // The deletion is irreversible (the deletion tombstone propagates to all the
    // referring storages; only the payload data is deliberately preserved) and the
    // selection is fuzzy (a substring match), so the accidental one-keystroke
    // destruction is gated behind --force (the GUI flow confirms interactively instead)
    if (!m.force && !m.simulate) {
      throw new BitferryError("Task deletion requires --force (it tombstones the task in every referring storage); preview the selection with --dry-run");
    }
    // A tag part matching nothing leaves nothing to delete: reported, not failed (the
    // selection itself refuses such a part)
    if (tags.stream().anyMatch(part -> m.liveTasks().keySet().stream().noneMatch(tag -> Tags.matches(part, tag)))) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint No task(s) match " + String.join(" ", tags) + "|@"));
      return incomplete ? 1 : 0;
    }
    var selected = m.selectLiveTasks(tags);
    for (Task t : selected) {
      // The selection echo doubles as the promised --dry-run preview (the deletion
      // itself simulates through the commit below)
      spec.commandLine().getOut().println(Ansi.AUTO.string("@|bold Deleting|@ @|cyan " + t.tag() + "|@  " + t.describe()));
      t.delete();
    }
    m.commit();
    if (m.simulate()) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint Deletion simulated (nothing was written); re-run without --dry-run to delete for real|@"));
    }
    return incomplete ? 1 : 0;
  }
}
