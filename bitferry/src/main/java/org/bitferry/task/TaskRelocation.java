package org.bitferry.task;

import org.bitferry.*;
import org.bitferry.endpoint.Endpoint;
import org.bitferry.vault.*;
import java.util.*;

/// Planning and atomic execution of task endpoint relocation, validating persistence,
/// uniqueness, vault migration, and backend invariants before mutating task state.
final class TaskRelocation {

  private TaskRelocation() {}

  private record Plan(
    boolean sourceChanged,
    boolean destinationChanged,
    List<Volume> previousVolumes,
    Volume oldVaultVolume,
    Volume newVaultVolume,
    VaultCredentials volumeVaultCredentials
  ) {}

  private static Plan plan(Task task, Endpoint newSource, Endpoint newDestination) {
    if (newSource == null || newDestination == null) {
      throw new BitferryError("Source and destination endpoints must be specified");
    }
    boolean sourceChanged = !newSource.serialize().equals(task.source.serialize());
    boolean destinationChanged = !newDestination.serialize().equals(task.destination.serialize());
    if (!sourceChanged && !destinationChanged) {
      return null;
    }
    if (!task.isIntact()) {
      throw new BitferryError("Cannot modify endpoints of stale task " + task.tag + ": all referred volumes must be online");
    }
    task.validateEndpointChange(sourceChanged, destinationChanged);

    Manager manager = task.manager;
    Task conflict = manager.findTask(newSource, newDestination);
    if (conflict != null && conflict != task) {
      throw new BitferryError("Task " + conflict.tag() + " already covers " + conflict.describe());
    }
    boolean persistsOnVolume = manager.volumes().values().stream()
      .anyMatch(v -> v.isLive() && (newSource.refersVolume(v.tag()) || newDestination.refersVolume(v.tag())));
    if (!persistsOnVolume) {
      throw new BitferryError("Task " + task.tag + " does not belong to any registered volume; it cannot be persisted");
    }

    Volume oldVaultVol = null;
    Volume newVaultVol = null;
    VaultCredentials creds = null;
    if (task.usesVault()) {
      newVaultVol = task.resolveVaultVolume(newSource, newDestination);
      if (!task.hasPendingCredentials() && task.vaultProvider().orElse(Vault.volume()) == Vault.volume()) {
        oldVaultVol = task.resolveVaultVolume(task.source, task.destination);
        if (!oldVaultVol.tag().equals(newVaultVol.tag())) {
          creds = Vault.volume().retrieve(task);
          if (creds == null) {
            throw new BitferryError("No stored password token for task " + task.tag);
          }
        }
      }
    }

    task.validateRelocation(newSource, newDestination, sourceChanged, destinationChanged);

    List<Volume> prevVols = new ArrayList<>();
    for (String vtag : task.referredVolumes()) {
      Volume v = manager.volume(vtag);
      if (v != null && v.isLive()) prevVols.add(v);
    }
    return new Plan(sourceChanged, destinationChanged, prevVols, oldVaultVol, newVaultVol, creds);
  }

  static void validate(Task task, Endpoint newSource, Endpoint newDestination) {
    plan(task, newSource, newDestination);
  }

  static void apply(Task task, Endpoint newSource, Endpoint newDestination) {
    Plan plan = plan(task, newSource, newDestination);
    if (plan == null) return;

    task.prepareRelocation();
    task.source = newSource;
    task.destination = newDestination;
    task.touch();

    if (!task.manager.simulate && plan.volumeVaultCredentials() != null) {
      Vault.volume().store(task, plan.volumeVaultCredentials().password(), plan.volumeVaultCredentials().salt());
      plan.oldVaultVolume().removeVault(task.tag);
      plan.oldVaultVolume().touch();
    }

    Set<String> currentVtags = new HashSet<>(task.referredVolumes());
    for (Volume prev : plan.previousVolumes()) {
      if (!currentVtags.contains(prev.tag())) {
        prev.touch();
      }
    }
  }
}
