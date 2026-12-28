package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.vault.*;
import java.lang.System.Logger.Level;
import java.util.*;

/// Shared credential staging, lazy retrieval, commit/rollback transaction markers,
/// provider resolution, and migration between the per-volume vault and OS keyring.
/// Used by both [Restic] tasks and [Rclone.Encryption] modes.
final class TaskCredentials {

  private static final System.Logger LOG = System.getLogger(TaskCredentials.class.getName());

  private final String label;
  private final String missingMessagePrefix;
  private Task owner;
  private Vault vault = Vault.volume();
  private Vault holding;
  private String cachedPassword;
  private String cachedPassword2;
  private boolean cached;
  // Newly configured credentials stay memory-only until validation and the surrounding
  // commit succeed. The attempted marker includes partial writes so rollback covers them.
  private boolean credentialsPending;
  private boolean credentialWriteAttempted;

  TaskCredentials(String label, String missingMessagePrefix) {
    this.label = label;
    this.missingMessagePrefix = missingMessagePrefix;
  }

  void bind(Task owner) {
    this.owner = owner;
  }

  /// Select the storage provider: the keyring when requested and usable (the vault
  /// volume fixed), the per-volume vault otherwise. Creation-time only.
  void selectVault(boolean keyringRequested) {
    this.vault = Vault.select(owner, keyringRequested);
    // Preserve creation-time endpoint validation without writing credentials.
    owner.vaultVolume();
  }

  Vault vault() {
    return vault;
  }

  boolean hasPending() {
    return credentialsPending;
  }

  /// Cache newly configured credentials without writing either credential provider.
  void stage(String password, String password2) {
    validatePassword(password);
    cachedPassword = password;
    cachedPassword2 = password2 != null && !password2.isEmpty() ? password2 : null;
    cached = true;
    credentialsPending = true;
  }

  /// Persist a new password immediately, clearing any pending transaction state.
  void setImmediate(String password, String password2) {
    validatePassword(password);
    String normalizedSecond = password2 != null && !password2.isEmpty() ? password2 : null;
    write(password, normalizedSecond);
    cachedPassword = password;
    cachedPassword2 = normalizedSecond;
    cached = true;
    credentialsPending = false;
    credentialWriteAttempted = false;
  }

  private void validatePassword(String password) {
    if (password == null || password.isEmpty()) {
      throw new BitferryError(missingMessagePrefix + " must be specified for task " + owner.tag());
    }
  }

  /// The target provider is the one currently holding the credentials, falling back
  /// to the creation-time selection; stale entries in the other provider are dropped.
  private void write(String password, String password2) {
    resolveHolding();
    Vault target = holding != null ? holding : vault;
    target.store(owner, password, password2);
    if (target != Vault.volume()) Vault.volume().delete(owner);
    if (target != Vault.keyring()) Vault.keyring().delete(owner);
    holding = target;
  }

  void publish(boolean simulate) {
    if (!credentialsPending || credentialWriteAttempted || simulate) return;
    credentialWriteAttempted = true;
    write(cachedPassword, cachedPassword2);
  }

  void committed() {
    if (!credentialsPending || !credentialWriteAttempted) return;
    credentialsPending = false;
    credentialWriteAttempted = false;
  }

  void rollback() {
    if (!credentialsPending || !credentialWriteAttempted) return;
    for (Vault provider : List.of(Vault.volume(), Vault.keyring())) {
      try {
        provider.delete(owner);
      } catch (RuntimeException e) {
        LOG.log(Level.WARNING, () -> "Failed to roll back the credentials of task " + owner.tag() + ": " + e.getMessage());
      }
    }
    // Keep the plain value cached and pending so a corrected commit can retry.
    credentialWriteAttempted = false;
  }

  /// Return the primary password, retrieving and caching from the vault on first use.
  String password() {
    cache();
    return cachedPassword;
  }

  /// Return the secondary password (filename encryption salt) or null.
  String password2() {
    cache();
    return cachedPassword2;
  }

  private void cache() {
    if (!cached) {
      VaultCredentials creds = retrieve();
      if (creds == null) {
        throw new BitferryError("No stored password " + label + " for task " + owner.tag());
      }
      cachedPassword = creds.password();
      cachedPassword2 = creds.salt();
      cached = true;
    }
  }

  /// Retrieve the credentials trying the providers in turn: the creation-time
  /// selection first, then the other one — classification drift and pre-keyring
  /// tasks keep resolving.
  private VaultCredentials retrieve() {
    VaultCredentials creds = vault.retrieve(owner);
    if (creds != null) {
      holding = vault;
      return creds;
    }
    for (Vault other : new Vault[]{Vault.volume(), Vault.keyring()}) {
      if (other == vault) continue;
      creds = other.retrieve(owner);
      if (creds != null) {
        holding = other;
        return creds;
      }
    }
    return null;
  }

  /// Probe which vault provider currently holds a restored task's credentials,
  /// tolerating absent volumes so stale tasks still resolve keyring entries.
  private void resolveHolding() {
    if (holding != null || credentialsPending) return;
    try {
      retrieve();
    } catch (BitferryError ignored) {
      if (KeyringVault.INSTANCE.available() && Vault.keyring().retrieve(owner) != null) {
        holding = Vault.keyring();
      }
    }
  }

  /// The provider currently holding (or, when not yet resolved, the creation-time
  /// designated one).
  Vault provider() {
    resolveHolding();
    return holding != null ? holding : vault;
  }

  /// Move the stored credentials to the requested provider (the volume vault or the
  /// OS keyring), dropping the stale entry from the other provider.
  void migrate(boolean toKeyring) {
    Vault target = toKeyring ? Vault.keyring() : Vault.volume();
    if (target == provider()) return;
    if (target == Vault.keyring() && !KeyringVault.INSTANCE.available()) {
      throw new BitferryError("No usable OS keyring on this host - the password storage cannot be migrated");
    }
    VaultCredentials creds = retrieve();
    if (creds == null) {
      throw new BitferryError("No stored password " + label + " for task " + owner.tag());
    }
    if (owner.manager().simulate) return;
    target.store(owner, creds.password(), creds.salt());
    if (target != Vault.volume()) Vault.volume().delete(owner);
    if (target != Vault.keyring()) Vault.keyring().delete(owner);
    holding = target;
  }

  void copyFrom(TaskCredentials other) {
    this.vault = other.vault;
    this.holding = other.holding;
    this.cachedPassword = other.cachedPassword;
    this.cachedPassword2 = other.cachedPassword2;
    this.cached = other.cached;
    this.credentialsPending = other.credentialsPending;
    this.credentialWriteAttempted = other.credentialWriteAttempted;
  }
}
