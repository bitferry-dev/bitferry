package org.bitferry.cli;

import org.bitferry.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.*;

/// Delete existing volumes whose tags match specified tags.
@Command(name = "volume", aliases = {"v"}, mixinStandardHelpOptions = true, description = "Delete existing volumes whose tags match specified tags.")
public class DeleteVolumeCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public DeleteVolumeCommand() {}

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Parameters(arity = "1..*", description = "Tags matching volumes to delete.", paramLabel = "TAGS")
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
    // The deletion is irreversible (the storage file is physically removed and every
    // task on the volume is tombstoned across the peer storages) and the selection is
    // fuzzy (a substring match), so the accidental one-keystroke destruction is gated
    // behind --force mirroring the storage-overwrite protection
    if (!m.force && !m.simulate) {
      throw new BitferryError("Volume deletion requires --force (it removes the volume storage and tombstones every task referring to it); preview the selection with --dry-run");
    }
    // A tag part matching nothing leaves nothing to delete: reported, not failed (the
    // selection itself refuses such a part)
    if (tags.stream().anyMatch(part -> m.liveVolumes().keySet().stream().noneMatch(tag -> Tags.matches(part, tag)))) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint No volume(s) match " + String.join(" ", tags) + "|@"));
      return incomplete ? 1 : 0;
    }
    var selected = m.selectVolumes(tags);
    for (Volume v : selected) {
      // The selection echo doubles as the promised --dry-run preview (the deletion
      // itself simulates through the commit below)
      spec.commandLine().getOut().println(Ansi.AUTO.string("@|bold Deleting|@ @|cyan " + v.tag() + "|@  " + v.root()));
      v.delete();
    }
    m.commit();
    if (m.simulate()) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint Deletion simulated (nothing was written); re-run without --dry-run to delete for real|@"));
    }
    return incomplete ? 1 : 0;
  }
}
