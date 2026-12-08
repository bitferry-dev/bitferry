package org.bitferry.endpoint;

import org.bitferry.*;
import org.bitferry.task.*;
import org.bitferry.vault.*;

import java.util.*;
import java.util.regex.*;

/// Endpoint chaining resolver: resolves `@<task-tag>:<side>` references against
/// live tasks (both intact and stale) to a concrete [Endpoint] and any compatible
/// encryption, credential, or restore-scope settings carried by that endpoint.
public final class EndpointChain {

  /// Which end of a task an endpoint belongs to.
  public enum Side { SOURCE, DESTINATION }

  /// Settings borrowed from a chained donor endpoint when compatible with the target task.
  ///
  /// @param backend        `"restic"` for repository endpoints, `"rclone"` for crypt endpoints
  /// @param encryptionMode `"encrypt"` or `"decrypt"` for rclone crypt endpoints; null for restic
  /// @param options        rclone crypt options (empty for restic)
  /// @param password       borrowed password, or null if the donor's vault is currently unreachable
  /// @param salt           borrowed rclone secondary password (salt), or null if none / unreachable
  /// @param keyring        whether the donor stores its credentials in the OS keyring
  /// @param snapshotScope  donor backup task tag when chaining from a Backup repository, else null
  public record BorrowedSettings(
    String backend,
    String encryptionMode,
    List<String> options,
    String password,
    String salt,
    boolean keyring,
    String snapshotScope
  ) {}

  /// Result of resolving an endpoint specifier: always carries the concrete [Endpoint];
  /// `donor`, `donorSide`, and `borrowed` are populated when resolved via `@<tag>:<side>`.
  public record Resolved(
    Endpoint endpoint,
    Task donor,
    Side donorSide,
    BorrowedSettings borrowed
  ) {
    public boolean isChained() {
      return donor != null;
    }
  }

  private static final Pattern REFERENCE = Pattern.compile(
    "^\\s*@(?<tag>[^\\s:]+):(?<side>source|src|destination|dst)\\s*$",
    Pattern.CASE_INSENSITIVE
  );

  private EndpointChain() {}

  /// Return true if the specifier uses the `@<task-tag>:<side>` chaining syntax.
  public static boolean isReference(String specifier) {
    return specifier != null && REFERENCE.matcher(specifier).matches();
  }

  /// Resolve either a standard endpoint specifier or a `@<task-tag>:<side>` reference
  /// for the specified target side of a task.
  public static Resolved resolve(Manager manager, String specifier, Side targetSide) {
    if (specifier == null) throw new BitferryError("Endpoint specifier must not be null");
    Matcher m = REFERENCE.matcher(specifier);
    if (!m.matches()) {
      return new Resolved(Endpoints.parse(manager, specifier), null, null, null);
    }
    String tag = m.group("tag");
    String sideToken = m.group("side").toLowerCase(Locale.ROOT);
    Side donorSide = ("source".equals(sideToken) || "src".equals(sideToken)) ? Side.SOURCE : Side.DESTINATION;
    Task donor = manager.selectLiveTasks(List.of(tag)).getFirst();
    Endpoint raw = donorSide == Side.SOURCE ? donor.source() : donor.destination();
    Endpoint copied = copyEndpoint(manager, raw);
    BorrowedSettings borrowed = borrow(donor, donorSide, targetSide);
    return new Resolved(copied, donor, donorSide, borrowed);
  }

  /// Inspect a donor task's endpoint and return any borrowable settings for `targetSide`,
  /// or null if the donor endpoint is a plain unencrypted directory.
  public static BorrowedSettings borrow(Task donor, Side donorSide, Side targetSide) {
    if ((donor instanceof Backup && donorSide == Side.DESTINATION)
      || (donor instanceof Restore && donorSide == Side.SOURCE)) {
      String password = null;
      try {
        password = ((Restic) donor).password();
      } catch (BitferryError ignored) {
        // Donor's volume vault may be offline when chaining from a stale task
      }
      String scope = donor instanceof Backup ? donor.tag() : null;
      return new BorrowedSettings("restic", null, List.of(), password, null, usesKeyring(donor), scope);
    }
    if (donor instanceof Rclone rclone && rclone.usesVault()) {
      boolean encryptedEnd = (rclone.encryption() instanceof Rclone.Encrypt && donorSide == Side.DESTINATION)
        || (rclone.encryption() instanceof Rclone.Decrypt && donorSide == Side.SOURCE);
      if (encryptedEnd) {
        String mode = targetSide == Side.SOURCE ? "decrypt" : "encrypt";
        String password = null;
        String salt = null;
        try {
          password = rclone.encryption().password();
          salt = rclone.encryption().password2();
        } catch (BitferryError ignored) {
          // Donor's volume vault may be offline when chaining from a stale task
        }
        return new BorrowedSettings("rclone", mode, rclone.encryption().options(), password, salt, usesKeyring(rclone), null);
      }
    }
    return null;
  }

  private static boolean usesKeyring(Task task) {
    return task.usesVault() && task.vaultProvider().orElse(Vault.volume()) == Vault.keyring();
  }

  /// Format a concrete endpoint as an unambiguous specifier string.
  public static String specifier(Endpoint endpoint) {
    if (endpoint instanceof VolumeEndpoint ve) {
      String path = ve.path();
      return ":" + ve.vtag() + ":" + (".".equals(path) ? "" : path);
    }
    if (endpoint instanceof LocalEndpoint le) {
      return "local:" + le.root();
    }
    throw new BitferryError("Unsupported endpoint type: " + endpoint);
  }

  private static Endpoint copyEndpoint(Manager manager, Endpoint endpoint) {
    if (endpoint instanceof VolumeEndpoint ve) {
      return new VolumeEndpoint(manager, ve.vtag(), ve.path());
    }
    if (endpoint instanceof LocalEndpoint le) {
      return new LocalEndpoint(le.root());
    }
    throw new BitferryError("Unsupported endpoint type: " + endpoint);
  }
}
