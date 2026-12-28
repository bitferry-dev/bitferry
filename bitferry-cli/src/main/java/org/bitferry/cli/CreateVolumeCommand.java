package org.bitferry.cli;

import org.bitferry.*;
import org.bitferry.Paths;
import java.nio.file.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.*;

/// Create a new Bitferry volume entity.
@Command(name = "volume", aliases = {"v"}, mixinStandardHelpOptions = true, description = "Create volume entity.")
public class CreateVolumeCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public CreateVolumeCommand() {}

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Parameters(index = "0", description = "Root directory for a new Bitferry volume.", paramLabel = "ROOT")
  Path root;

  @Option(names = "--replace-storage", description = "With --force, replace the existing .bitferry descriptor, discarding its tasks and vault tokens.")
  boolean replaceStorage;

  @Override
  public CommonOptions commonOptions() {
    return options;
  }

  @Override
  public Integer call() {
    CommonOptions opts = CliUtils.resolveOptions(spec, options);
    // The full manager restoration (not the narrow fresh one): the creation commits
    // the whole volume set, so the collected tombstones materialize their removal
    // from the other storages within this very command
    Manager m = CliUtils.restoreManager(spec, opts);
    boolean incomplete = CliUtils.noteLoadErrors(spec, m);
    // The non-existent root is refused: the storage writing would silently materialize
    // the whole (possibly typo'd) hierarchy. The explicit --force keeps the old
    // auto-create behavior for the scripting flows.
    if (!Files.isDirectory(root) && !m.force) {
      throw new BitferryError("Volume root " + root + " does not exist; create the directory first (or pass --force to create it along with the volume)");
    }
    if (Files.exists(root.resolve(Bitferry.STORAGE), LinkOption.NOFOLLOW_LINKS) && !(m.force && replaceStorage)) {
      throw new BitferryError("Replacing " + root.resolve(Bitferry.STORAGE)
        + " discards its tasks and vault tokens. Back it up first and use --force --replace-storage to confirm");
    }
    // --force alone can create a missing directory, but must never override
    // the core storage guard if another process creates a descriptor meanwhile.
    m.force = m.force && replaceStorage;
    Volume created = Volume.create(m, root);
    // A prior descriptor at the same root must not be written back by commit.
    for (Volume old : m.liveVolumes().values()) {
      if (old != created && old.root().equals(created.root())) m.deregisterVolume(old);
    }
    m.commit();
    // The quiet mode suppresses the success report (mirroring the task modification)
    if (!m.quiet) {
      spec.commandLine().getOut().println(Ansi.AUTO.string("Volume @|cyan " + created.tag() + "|@ created at " + created.root()));
    }
    // The discovery advisory: the location outside the volume scanning policy
    // (the volume search paths, the BITFERRY_PATH entries, the home directory, the
    // mount roots - the probing is exact-root, no recursion) hosts the volume the
    // next start will not discover
    if (!Paths.covers(created.root())) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint The location is not scanned for Bitferry volumes - the volume will not be discovered automatically (maintain the volume search paths in the GUI, or via the BITFERRY_PATH environment)|@"));
    }
    // The simulated creation writes nothing (the storages hold no such volume):
    // surface it - the silent exit would read as a success (mirroring the backup
    // creation's advisory)
    if (m.simulate()) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint Volume creation simulated (nothing was written); re-run without --dry-run to create the volume for real|@"));
    }
    return incomplete ? 1 : 0;
  }
}
