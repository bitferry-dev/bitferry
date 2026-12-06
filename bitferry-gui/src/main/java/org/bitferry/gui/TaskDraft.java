package org.bitferry.gui;

/// The creation-time view of a task-to-be shared by the advanced task form and the
/// guided wizard: [Dialogs.buildCandidateTask] and [Dialogs.createTask] read the
/// entries through it, so both frontends feed the same construction, validation and
/// commit pipeline. The wizard supplies the operation defaults for the entries it
/// never asks about (the same outcome as the CLI with the options omitted).
interface TaskDraft {

  /// The operation name (copy, update, replicate, equalize, backup, restore).
  String type();

  /// The source endpoint specifier (the repository for the restore tasks).
  String source();

  /// The destination endpoint specifier (the repository for the backup tasks).
  String destination();

  /// The raw comma-separated include patterns (the backup carries none).
  String include();

  /// The raw comma-separated exclude patterns.
  String exclude();

  /// The backend execution options specifier; null selects the operation's default profile.
  String execute();

  /// The rclone crypt mode (encrypt | decrypt) or null for none.
  String encryption();

  /// The raw crypt options specifier.
  String profile();

  /// The family-scoped password (the crypt password for the rclone tasks, the
  /// repository password for the restic ones).
  String password();

  /// The optional crypt salt (the filename encryption secondary password).
  String salt();

  /// The password storage request: the OS keyring when true, the volume vault otherwise.
  boolean keyring();

  /// The backup repository initialization mode: null for the automatic creation or
  /// attachment (true would wipe and recreate an existing repository).
  Boolean format();

  /// The mass-run participation marker: true excludes the task from the mass runs.
  boolean manual();

  /// The restore target snapshot ID.
  String snapshotId();

  /// The restore snapshot scope: the source backup task tag (blank = auto-derive).
  String snapshotScope();

  /// The repository service settings (cadence, check, forget, prune).
  ServiceSettings serviceSettings();
}
