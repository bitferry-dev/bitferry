package org.bitferry.cli;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.*;

/// Create incremental backup task with snapshotting (Restic).
@Command(name = "backup", aliases = {"b"}, description = "Create incremental backup task.\n" +
  "An existing repository at REPOSITORY is attached to; with --force it is wiped and re-initialized instead - every snapshot it holds is destroyed.")
public class CreateBackupCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public CreateBackupCommand() {}

  @Option(names = {"-h", "--help"}, usageHelp = true, description = "Show this help message and exit.")
  boolean help;

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Parameters(index = "0", description = "Source endpoint.", paramLabel = "SOURCE")
  String source;

  @Parameters(index = "1", description = "Repository endpoint (an existing repository is attached to unless --force wipes it).", paramLabel = "REPOSITORY")
  String repository;

  @Profiles(value = Backup.class, field = "FORGET")
  @Option(names = "--forget", description = "Snapshot retention policy with profile @|bold,cyan (@default)|@, options, or @|bold,cyan -|@ for none (default: @|bold,cyan @default|@).", paramLabel = "PROFILE|OPTS")
  String forget = "@default";

  @Profiles(value = Backup.class, field = "CHECK")
  @Option(names = "--check", description = "Repository checking with profile @|bold,cyan (@default, @full)|@, options, or @|bold,cyan -|@ to clear extra options (default: @|bold,cyan @default|@).", paramLabel = "PROFILE|OPTS")
  String check = "@default";

  @Profiles(value = Backup.class, field = "PRUNE")
  @Option(names = "--prune", description = "Repository pruning with profile @|bold,cyan (@default)|@, options, or @|bold,cyan -|@ to clear extra options (default: @|bold,cyan @default|@).", paramLabel = "PROFILE|OPTS")
  String prune = "@default";

  @Profiles(value = Backup.class, field = "CADENCE")
  @Option(names = "--serve", description = "Serve cadence with profile @|bold,cyan (@default)|@, @|bold,cyan <duration>,<count>|@, or @|bold,cyan -|@ for none (default: @|bold,cyan @default|@).", paramLabel = "CADENCE")
  String serve = "@default";

  @Profiles(Backup.class)
  @Option(names = {"-x", "--execute"}, description = "Extra backend execution options (comma-separated), profile @|bold,cyan (@default)|@ or @|bold,cyan -|@ for none.", paramLabel = "PROFILE|OPTS")
  String execute;

  @Option(names = "--exclude", split = ",", description = "Exclude path specifications (comma-separated list).", paramLabel = "PATTERN")
  List<String> exclude;

  @Option(names = "--exclude-ext", split = ",", description = "Exclude file extensions (comma-separated list).", paramLabel = "EXT")
  List<String> excludeExts;

  @Option(names = "--vault", description = "Vault provider for sensitive data: @|bold,cyan bitferry|@ (volume storage) or @|bold,cyan keyring|@ (OS keyring).", paramLabel = "PROVIDER")
  String vault;

  @Option(names = "-z", description = "Shorthand for --vault bitferry (store sensitive data in volume vault).")
  boolean bitferryVault;

  @Option(names = "-k", description = "Shorthand for --vault keyring (intended for fixed volumes; honored on the removable ones with a portability advisory).")
  boolean keyring;

  @Option(names = "-m", description = "Shorthand for --execution manual (exclude the task from the mass runs; run it by its tag only).")
  boolean manualExecution;

  @Option(names = "--execution", description = "Mass-run participation: @|bold,cyan manual|@ (run it by its tag only) or @|bold,cyan automatic|@ (include in the mass runs; the default).", paramLabel = "MODE")
  String execution;

  @Override
  public CommonOptions commonOptions() {
    return options;
  }

  @Override
  public Integer call() {
    // The mass-run participation is validated upfront (the bogus modes fail before any probing):
    // the shorthand and the explicit forms of the same setting are mutually exclusive
    if (manualExecution && execution != null) throw new BitferryError("Execution mode specified twice: use either -m or --execution");
    Boolean manual = manualExecution ? Boolean.TRUE : CliUtils.resolveExecution(execution);
    CommonOptions opts = CliUtils.resolveOptions(spec, options);
    Manager m = CliUtils.restoreManager(spec, opts);
    boolean incomplete = CliUtils.noteLoadErrors(spec, m);
    // The bare paths encompassed by the intact volumes are attached to them (or chained via @<tag>:<side>)
    EndpointChain.Resolved srcResolved = EndpointChain.resolve(m, source, EndpointChain.Side.SOURCE);
    EndpointChain.Resolved repoResolved = EndpointChain.resolve(m, repository, EndpointChain.Side.DESTINATION);
    Endpoint src = srcResolved.endpoint();
    Endpoint repo = repoResolved.endpoint();
    CliUtils.ensureUniqueTask(m, src, repo);
    EndpointChain.BorrowedSettings borrowed = repoResolved.borrowed() != null && "restic".equals(repoResolved.borrowed().backend())
      ? repoResolved.borrowed() : null;
    // The password is obtained after the endpoints are validated (borrowed when chained from a reachable repository)
    String password = borrowed != null && borrowed.password() != null ? borrowed.password() : CliUtils.obtainPassword();
    if (borrowed != null && borrowed.password() != null && !m.quiet) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint Chained repository password from task " + repoResolved.donor().tag() + "|@"));
    }
    Boolean format = opts.force ? Boolean.TRUE : null;
    List<String> exc = CliUtils.parsePatterns(exclude, excludeExts);
    boolean toKeyring = CliUtils.resolveKeyring(vault, bitferryVault, keyring, borrowed != null && borrowed.keyring());
    Backup task = new Backup(m, src, repo, password, format, execute, forget, check, prune, serve, exc, toKeyring);
    if (Boolean.TRUE.equals(manual)) {
      task.setManual(true);
    }
    CliUtils.noteKeyringStorage(spec, task, toKeyring);
    if (m.volumes().values().stream().noneMatch(v -> task.refersVolume(v.tag()))) {
      throw new BitferryError("Task " + task.tag() + " does not belong to any registered volume; it cannot be persisted");
    }
    // The forced re-initialization destroys an existing repository: say so before it
    // happens (the shared --force help is generic, and the wipe itself is a
    // backend-side action). The simulation only previews the wipe it does not perform
    if (Boolean.TRUE.equals(format) && Restic.isRepository(repo)) {
      // The wipe guard of the core consults the registered co-repository tasks: a task
      // on an unreadable storage is invisible to it, so the wipe waits until every
      // storage reads again
      if (incomplete) {
        throw new BitferryError("--force refuses to wipe the existing Restic repository at " + repo.processOpts()
          + " while " + m.loadErrors().size() + " volume(s)/task(s) could not be restored: a task on an unreadable storage may share the repository and would lose its snapshots; fix the storages first");
      }
      if (!m.quiet) {
        spec.commandLine().getErr().println(Ansi.AUTO.string("@|bold,yellow Warning:|@ --force "
          + (m.simulate ? "would wipe" : "wipes") + " the existing Restic repository at " + repo.processOpts()
          + ": all its snapshots " + (m.simulate ? "would be" : "are") + " destroyed"
          + (m.simulate ? " (simulated - nothing was written)" : "") + "|@"));
      }
    }
    m.commit(task);
    // The simulated creation writes nothing (the storages hold no such task) and skips
    // the backend initialization: surface it - the silent exit would read as a success
    if (m.simulate()) {
      spec.commandLine().getErr().println(Ansi.AUTO.string("@|faint the task creation simulated (nothing was written, repository not initialized); re-run without --dry-run to create the task for real|@"));
    }
    return incomplete ? 1 : 0;
  }
}
