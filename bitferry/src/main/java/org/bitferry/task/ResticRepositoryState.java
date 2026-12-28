package org.bitferry.task;

import org.bitferry.*;
import com.fasterxml.jackson.annotation.*;
import java.io.*;
import java.lang.System.Logger.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/// Runtime service state of a repository tracked in `<repo>/.bitferry.json`: the
/// per-task maintenance entries keyed by the task tag. The repository may host
/// several backup tasks (the later ones auto-attach to the existing repository):
/// each task alters its own entry only (its backup counter and timestamps), while
/// the cadence check inspects all the co-repository entries - the repository-wide
/// service applies every sharing task's retention policy and resets every sharing
/// task's entry (the per-repo maintenance would otherwise starve the retention
/// policies of the tasks that did not happen to trigger the service). The entries
/// of the tags unknown to the current manager session are preserved untouched:
/// another host or session may own them.
public final class ResticRepositoryState {

  public static final String FILENAME = ".bitferry.json";
  private static final System.Logger LOG = System.getLogger(ResticRepositoryState.class.getName());

  /// The per-task maintenance entry: the last backup/service instants and the
  /// backups-since-service counter of one backup task.
  public static final class Entry {

    @JsonProperty("backup")
    private Instant backup;

    @JsonProperty("maintenance")
    private Instant maintenance;

    @JsonProperty("backups_since_maintenance")
    private int backups;

    public Entry() {}

    @JsonCreator
    public Entry(
      @JsonProperty("backup") Instant backup,
      @JsonProperty("maintenance") Instant maintenance,
      @JsonProperty("backups_since_maintenance") int backups
    ) {
      this.backup = backup;
      this.maintenance = maintenance;
      this.backups = backups;
    }

    public Instant backup() {
      return backup;
    }

    public Instant maintenance() {
      return maintenance;
    }

    public int backups() {
      return backups;
    }
  }

  // The per-task entries keyed by the task tag.
  // The nulls are skipped on the read: a hand-edited "tasks": null must not defeat
  // the initializer (the nulled map would NPE every subsequent operation).
  @JsonProperty("tasks")
  @JsonSetter(nulls = Nulls.SKIP)
  private Map<String, Entry> tasks = new LinkedHashMap<>();

  @JsonIgnore
  private boolean corruptOrMissing;

  public ResticRepositoryState() {}

  public ResticRepositoryState(Map<String, Entry> tasks, boolean corruptOrMissing) {
    this.tasks = tasks == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tasks);
    this.corruptOrMissing = corruptOrMissing;
  }

  /// The repository-level trigger: the missing or corrupt state file asks for the
  /// service of every task (the per-task entries cannot be trusted).
  public boolean isCorruptOrMissing() {
    return corruptOrMissing;
  }

  /// The task's entry for the read-only consumers: the own entry, else a fresh one.
  public Entry entry(String tag) {
    return tasks.getOrDefault(tag, new Entry());
  }

  /// Whether service is due for the given task per its entry and cadence. The
  /// disabled cadence is never due; otherwise corrupt or missing state is due
  /// for every task with an active cadence.
  public boolean isDue(String tag, Cadence cadence) {
    if (cadence == null || !cadence.enabled()) return false;
    if (corruptOrMissing) return true;
    Entry entry = entry(tag);
    return cadence.isDue(entry.maintenance, entry.backups);
  }

  /// Record a completed backup run of the given task in its own entry.
  public void recordBackup(String tag) {
    Entry entry = tasks.computeIfAbsent(tag, ignored -> new Entry());
    entry.backup = Instant.now();
    entry.backups++;
  }

  /// Record a completed service run resetting the entries of the given tasks (the
  /// service covers the whole repository: every co-repository task's retention
  /// policy has been applied).
  public void recordServe(Collection<String> tags) {
    for (String tag : tags) {
      Entry entry = tasks.computeIfAbsent(tag, ignored -> new Entry());
      entry.maintenance = Instant.now();
      entry.backups = 0;
    }
  }

  /// Ensure every listed task has an entry in the per-task state map.
  /// Return true when the state changed (the caller persists it).
  public boolean normalize(Collection<String> tags) {
    boolean changed = false;
    for (String tag : tags) {
      if (!tasks.containsKey(tag)) {
        tasks.put(tag, new Entry());
        changed = true;
      }
    }
    return changed;
  }

  /// Remove the entries of the specified tags. Called for the tasks deleted in the
  /// current session: their tags are never reused, so the entries would otherwise
  /// linger in the file forever, being reported as the stale co-repository tasks
  /// by every following password change (a deleted task holds no token anymore).
  /// The tags unknown to the file are ignored. Return true when anything was removed.
  public boolean drop(Collection<String> tags) {
    boolean changed = false;
    for (String tag : tags) {
      if (tasks.remove(tag) != null) changed = true;
    }
    return changed;
  }

  /// The entry tags currently tracked (the unknown-tag entries of the other
  /// sessions are preserved within the file but not listed until seen here).
  public Collection<String> tags() {
    return new ArrayList<>(tasks.keySet());
  }

  /// Load repository state from `<repoDir>/.bitferry.json`. If missing or corrupt,
  /// logs a warning and returns an uninitialized state that triggers service.
  public static ResticRepositoryState load(Path repoDir) {
    if (repoDir == null) {
      return new ResticRepositoryState(null, true);
    }
    Path file = repoDir.resolve(FILENAME);
    if (!Files.isRegularFile(file)) {
      return new ResticRepositoryState(null, true);
    }
    try {
      byte[] bytes = Files.readAllBytes(file);
      if (bytes.length == 0) {
        LOG.log(Level.WARNING, () -> "Empty repository state file in " + file + ", will trigger service");
        return new ResticRepositoryState(null, true);
      }
      var node = Storage.mapper().readTree(bytes);
      if (!node.path("tasks").isObject()) {
        LOG.log(Level.WARNING, () -> "Unrecognized repository state file in " + file + ", will trigger service");
        return new ResticRepositoryState(null, true);
      }
      ResticRepositoryState state = Storage.mapper().readerFor(ResticRepositoryState.class).readValue(node);
      state.corruptOrMissing = false;
      return state;
    } catch (Exception e) {
      LOG.log(Level.WARNING, () -> "Corrupted repository state file in " + file + " (" + e.getMessage() + "), will trigger service");
      return new ResticRepositoryState(null, true);
    }
  }

  /// Persist the repository state to `<repoDir>/.bitferry.json`.
  public void save(Path repoDir) {
    if (repoDir == null) return;
    Path file = repoDir.resolve(FILENAME);
    try {
      String json = Storage.toJson(this);
      Storage.writeText(file, json);
      this.corruptOrMissing = false;
    } catch (IOException e) {
      LOG.log(Level.WARNING, () -> "Failed to save repository state file " + file + ": " + e.getMessage());
    }
  }
}
