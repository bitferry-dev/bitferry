package org.bitferry.cli;

import org.bitferry.*;
import org.bitferry.task.*;
import org.bitferry.vault.KeyringVault;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import picocli.CommandLine.*;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.*;

/// Execute backend repair operations on the matched tasks (e.g. removing stale locks,
/// rebuilding restic indexes/state, cleaning or resyncing bisync state, or restoring
/// missing passwords after keyring loss). The operations come from the backend-neutral
/// registry ([Repair#operationsFor]); destructive ones are gated behind `--force`.
@Command(name = "repair", mixinStandardHelpOptions = true, description = "Execute backend repair operations on the matched tasks (locks, index/state, bisync, or missing passwords).")
public class RepairCommand implements Callable<Integer>, HasCommonOptions {

  // Explicit no-arg constructor: the command classes are instantiated
  // reflectively by picocli.
  public RepairCommand() {}

  @Mixin
  CommonOptions options = new CommonOptions();

  @Spec
  CommandSpec spec;

  @Option(names = "--all", description = "Remove every lock regardless of staleness (destructive; requires --force) instead of the stale ones only.")
  boolean all;

  @Option(names = {"-o", "--operation"}, description = "Repair operation id (e.g. unlock-stale, unlock-all, repair-state, repair-index, repair-snapshots, restore-credentials, bisync-cleanup, resync).")
  String operationId;

  @Option(names = "--resync-mode", description = "Conflict winner for bisync --resync: path1, path2, newer, older, larger, smaller.")
  String resyncMode;

  @Option(names = {"-z", "--bitferry"}, description = "With restore-credentials, store the password in the Bitferry volume vault.")
  boolean bitferryVault;

  @Option(names = {"-k", "--keyring"}, description = "With restore-credentials, store the password in the OS keyring.")
  boolean keyring;

  @Option(names = "--vault", description = "With restore-credentials, specify password storage ('bitferry' or 'keyring').")
  String vault;

  @Option(names = {"-s", "--salt"}, description = "With restore-credentials on encrypted rclone tasks, also prompt for the filename encryption salt.")
  boolean salt;

  @Option(names = "--diagnose", description = "Run read-only health checks on selected tasks and print recommended repairs.")
  boolean diagnoseOnly;

  @Option(names = "--auto", description = "Run automated health checks and apply all safe non-destructive repairs automatically.")
  boolean auto;

  @Parameters(arity = "1..*", description = "Tags matching tasks to repair.", paramLabel = "TAGS")
  List<String> tags;

  @Override
  public CommonOptions commonOptions() {
    return options;
  }

  @Override
  public Integer call() {
    PrintWriter out = spec != null ? spec.commandLine().getOut() : new PrintWriter(System.out, true);
    if (all && operationId != null) {
      throw new BitferryError("Conflicting options: cannot combine --all with --operation");
    }
    if (auto && (all || operationId != null)) {
      throw new BitferryError("Conflicting options: cannot combine --auto with --all or --operation");
    }
    String normalizedMode = Repair.normalizeResyncMode(resyncMode);
    Boolean targetKeyring = CliUtils.resolveVaultMigration(vault, bitferryVault, keyring);
    if (Boolean.TRUE.equals(targetKeyring) && !KeyringVault.INSTANCE.available()) {
      throw new BitferryError("No usable OS keyring on this host - password storage in the keyring is unavailable");
    }

    CommonOptions opts = CliUtils.resolveOptions(spec, options);
    Manager m = CliUtils.restoreManager(spec, opts);
    boolean incomplete = CliUtils.noteLoadErrors(spec, m);
    var selected = m.selectTasks(tags).values();

    if (diagnoseOnly) {
      for (Task t : selected) {
        out.println(Ansi.AUTO.string("@|bold,cyan " + t.tag() + "|@  " + t.describe()));
        Repair.HealthReport report = m.checkHealth(t, line -> out.println("  " + line));
        if (report.isHealthy()) {
          out.println(Ansi.AUTO.string("  @|green Status: healthy|@"));
        } else if (!report.autoFixes().isEmpty()) {
          out.println("  Automated fixes available: " + report.autoFixes().stream().map(Repair.Operation::id).toList());
        } else if (report.promptFix() != null) {
          out.println("  Requires password input: " + report.promptFix().id());
        }
      }
      return incomplete ? 1 : 0;
    }

    if (auto) {
      boolean ok = true;
      for (Task t : selected) {
        if (!m.quiet) {
          out.println(Ansi.AUTO.string("@|bold,cyan " + t.tag() + "|@  automated health check & repair"));
        }
        Repair.HealthReport report = m.checkHealth(t, line -> out.println("  " + line));
        if (report.isHealthy()) {
          continue;
        }
        String password = null;
        String saltValue = null;
        if (report.promptFix() != null) {
          password = CliUtils.obtainPassword();
          if (report.promptFix().prompt() == Repair.PromptKind.RCLONE_CRYPT_PAIR && salt) {
            saltValue = CliUtils.obtainSalt();
          }
        }
        Repair.Input input = new Repair.Input(password, saltValue, targetKeyring, normalizedMode);
        boolean repaired = m.autoRepair(t, input, false, out::println);
        ok = ok && repaired;
      }
      return ok && !incomplete ? 0 : 1;
    }

    // The resolution and the validation run upfront (mirroring the modify command):
    // a rejected task must not leave the earlier tasks half-repaired
    record Planned(Task task, Repair.Operation operation, Repair.Input input) {}
    List<Planned> planned = new ArrayList<>();
    for (Task t : selected) {
      List<Repair.Operation> operations = Repair.operationsFor(t);
      if (operations.isEmpty()) {
        throw new BitferryError("Task " + t.tag() + ": no repair operations are available for " + t.backend() + " tasks");
      }
      Repair.Operation operation;
      if (operationId != null) {
        operation = operations.stream()
          .filter(op -> op.id().equals(operationId))
          .findFirst()
          .orElseThrow(() -> new BitferryError("Task " + t.tag() + ": the backend provides no '" + operationId + "' repair operation"));
      } else if (all) {
        operation = Repair.UNLOCK_ALL;
        if (!operations.contains(operation)) {
          throw new BitferryError("Task " + t.tag() + ": the backend provides no '" + operation.id() + "' repair operation");
        }
      } else {
        Repair.Diagnosis diag = Repair.diagnose(t);
        operation = !diag.findings().isEmpty() ? diag.recommended().getFirst() : operations.getFirst();
      }
      if (operation.destructive() && !m.force && !m.simulate) {
        throw new BitferryError("Repair operation '" + operation.label() + "' is destructive (" + operation.description() + "); it requires --force");
      }
      String password = null;
      String saltValue = null;
      if (operation.prompt() == Repair.PromptKind.RESTIC_PASSWORD
          || operation.prompt() == Repair.PromptKind.RCLONE_CRYPT_PAIR) {
        // Only ask for a password if the existing/sibling credentials do not already pass
        Repair.HealthReport health = m.checkHealth(t, null);
        boolean credsPassing = health.checks().stream()
          .anyMatch(c -> "Credentials".equals(c.area()) && c.healthy());
        boolean siblingHealable = health.autoFixes().stream()
          .anyMatch(op -> "restore-credentials".equals(op.id()));
        if (!credsPassing && !siblingHealable) {
          password = CliUtils.obtainPassword();
          if (operation.prompt() == Repair.PromptKind.RCLONE_CRYPT_PAIR && salt) {
            saltValue = CliUtils.obtainSalt();
          }
        }
      }
      Repair.Input input = new Repair.Input(password, saltValue, targetKeyring, normalizedMode);
      planned.add(new Planned(t, operation, input));
    }

    boolean outcome = true;
    int i = 0;
    for (Planned p : planned) {
      i++;
      if (!m.quiet) {
        out.println(Ansi.AUTO.string("@|bold [" + i + "/" + planned.size() + "]|@ @|cyan " + p.task().tag() + "|@  " + p.operation().label()));
      }
      // The dry-run preview informs the destructive decision (or verifies credentials
      // read-only before saving).
      List<String> preview = new ArrayList<>();
      boolean previewOk = m.repair(p.task(), p.operation(), p.input(), true, preview::add);
      for (String line : preview) {
        out.println("  " + line);
      }
      if (preview.isEmpty() && !m.quiet) {
        out.println(Ansi.AUTO.string("  @|faint (no output; nothing to remove)|@"));
      }
      if (!previewOk) {
        outcome = false;
        if (!m.quiet) {
          String status = Ansi.AUTO.string(Symbols.unicode() ? "@|red ✗ failure|@" : "@|red x failure|@");
          out.println(status);
        }
        continue;
      }
      if (m.simulate) {
        if (!m.quiet) {
          out.println(Ansi.AUTO.string("@|faint Simulated (nothing was modified)|@"));
        }
        continue;
      }
      boolean ok = m.repair(p.task(), p.operation(), p.input(), false, out::println);
      outcome = ok && outcome;
      if (!m.quiet) {
        // The ASCII approximations on the non-unicode consoles (mirroring the batch runner)
        String status = ok
          ? Ansi.AUTO.string(Symbols.unicode() ? "@|green ✓ success|@" : "@|green ok success|@")
          : Ansi.AUTO.string(Symbols.unicode() ? "@|red ✗ failure|@" : "@|red x failure|@");
        out.println(status);
      }
    }
    // The failed repair of any task, or the incomplete restoration, fails the exit status
    return outcome && !incomplete ? 0 : 1;
  }
}
