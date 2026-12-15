package org.bitferry.endpoint;

import org.bitferry.*;
import com.fasterxml.jackson.annotation.*;
import java.io.File;
import java.nio.file.*;
import java.util.Optional;

/// Path endpoint relative to a Bitferry volume matched by the volume's tag. The
/// volume-relative path is kept in the universal '/'-separated form (regardless of
/// the platform's own separator) making the storage files portable across the
/// platforms and restored interchangeably on Windows, UNIX and macOS hosts.
public final class VolumeEndpoint implements Endpoint {

  @JsonIgnore
  private final transient Manager manager;

  @JsonProperty("volume")
  private final String vtag;

  @JsonProperty
  private final String path;

  /// Constructor for a new endpoint validating the volume-relative path; also serves
  /// as the Jackson creator restoring an existing endpoint from the storage descriptor
  /// (the manager is injected as it is not a part of the descriptor).
  @JsonCreator
  public VolumeEndpoint(
    @JacksonInject("manager") Manager manager,
    @JsonProperty("volume") String vtag,
    @JsonProperty("path") String path
  ) {
    if (manager == null || vtag == null) throw new BitferryError("Invalid endpoint descriptor");
    String raw = path == null ? "." : path;
    // Check both '/' and '\' separators upfront so tampered descriptors carrying
    // Windows-style backreferences ('..\..') or drive/root prefixes cannot slip
    // through creation/restoration on POSIX hosts.
    String universal = raw.replace('\\', '/');
    if (universal.startsWith("/") || universal.matches("(?s)^[A-Za-z]:.*")) {
      throw new BitferryError("Invalid Bitferry volume-relative path " + raw);
    }
    for (String segment : universal.split("/", -1)) {
      if ("..".equals(segment)) {
        throw new BitferryError("Invalid Bitferry volume-relative path " + raw);
      }
    }
    Path p = Path.of(universal);
    for (Path element : p) {
      if (element.toString().equals("..")) throw new BitferryError("Invalid Bitferry volume-relative path " + raw);
    }
    if (p.isAbsolute()) throw new BitferryError("Invalid Bitferry volume-relative path " + raw);
    // The rooted relative paths (".../dir", "\\dir", "C:dir") pass the isAbsolute()
    // check on Windows yet resolve() re-anchors them at the volume root's drive (or
    // the given drive), escaping the volume - reject any path carrying a root component
    // (a crafted storage descriptor or a ':tag:/dir' specifier typo must not escape)
    if (p.getRoot() != null) throw new BitferryError("Invalid Bitferry volume-relative path " + raw);
    this.manager = manager;
    this.vtag = vtag;
    // Normalize into universal '/'-separated relative form
    String rendered = p.normalize().toString().replace(File.separatorChar, '/');
    if (rendered.isEmpty()) rendered = ".";
    if ("..".equals(rendered) || rendered.startsWith("../") || rendered.startsWith("/")) {
      throw new BitferryError("Invalid Bitferry volume-relative path " + raw);
    }
    this.path = rendered;
    // Enforce sandbox containment at creation/restoration time whenever the volume is loaded
    Volume registered = manager.volumes().get(vtag);
    if (registered != null && registered.isLive()) {
      resolveInsideVolume(registered, this.path);
    }
  }

  public String vtag() {
    return vtag;
  }

  public String path() {
    return path;
  }

  @Override
  public String processOpts() {
    return resolveInsideVolume(volume(), path).toString();
  }

  private static Path resolveInsideVolume(Volume volume, String relative) {
    Path root = volume.root();
    Path normalized = root.resolve(relative).normalize();
    if (!normalized.startsWith(root)) {
      throw new BitferryError("Invalid Bitferry volume-relative path " + relative + ": it escapes the volume root " + root);
    }
    Path canonical = Bitferry.canonicalize(normalized);
    if (!canonical.startsWith(root)) {
      throw new BitferryError("Invalid Bitferry volume-relative path " + relative + ": resolved path " + canonical + " escapes the volume root " + root);
    }
    return canonical;
  }

  @Override
  public int generation() {
    // The absent (not registered) volumes contribute nothing to the out-of-date
    // generation dance: the operations must succeed in spite of the absence
    // (e.g. the deletion of a task whose peer volume is not restored)
    Volume volume = manager.volumes().get(vtag);
    return volume == null || !volume.isLive() ? 0 : volume.generation();
  }

  @Override
  public boolean refersVolume(String tag) {
    return vtag.equals(tag);
  }

  @Override
  public Optional<String> volumeTag() {
    return Optional.of(vtag);
  }

  /// Return the volume the endpoint is bound to. The caller's message prefixes the
  /// error as the context (the caller knows the operation requiring the volume),
  /// while the specific cause rides the appended parenthesis.
  @Override
  public Volume requireVolume(Manager manager, String message) {
    Volume volume = manager.volumes().get(vtag);
    if (volume == null) {
      throw new BitferryError(message
        + " (Bitferry volume " + vtag + " is not available - its media is not attached,"
        + " or its storage was removed or could not be restored)");
    }
    if (!volume.isLive()) {
      throw new BitferryError(message + " (Bitferry volume " + vtag + " is deleted)");
    }
    return volume;
  }

  @JsonIgnore
  @Override
  public boolean isIntact() {
    Volume volume = manager.volumes().get(vtag);
    return volume != null && volume.isLive(); // An intact endpoint has referring live volume registered
  }

  @Override
  public String describe() {
    // The volume root's '.' path is omitted in the listings
    return ":" + vtag + ":" + (path.equals(".") ? "" : path);
  }

  private Volume volume() {
    Volume volume = manager.volumes().get(vtag);
    if (volume == null || !volume.isLive()) throw new BitferryError("No volume " + vtag + " is registered");
    return volume;
  }
}
