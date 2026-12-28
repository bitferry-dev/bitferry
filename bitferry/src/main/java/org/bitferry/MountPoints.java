package org.bitferry;

import java.nio.file.*;
import java.util.*;

/// OS mount-point enumeration and [FileStore] textual parsing used for volume discovery
/// and media-change signatures.
final class MountPoints {

  private MountPoints() {}

  /// The comparable snapshot of the current mount set (the sorted mount-point
  /// strings): the media change watcher diff is the equality of two consecutive
  /// snapshots. Every call re-reads the live OS mount table ([mountPoints]).
  static SortedSet<String> signature() {
    return new TreeSet<>(mountPoints().stream().map(String::valueOf).toList());
  }

  /// The mount points of the presently mounted file systems — the
  /// psutil.disk_partitions() equivalent built upon the module file stores. The
  /// file store's textual form carries the mount point as {@code mount (source)}.
  /// No filtering is applied: the skip lists are operating system specific, while
  /// the probe itself is a single stat per mount - the false positives are next
  /// to free and the false negatives lose the volumes.
  static List<Path> mountPoints() {
    List<Path> mounts = new ArrayList<>();
    for (Path root : FileSystems.getDefault().getRootDirectories()) {
      mounts.add(root);
    }
    for (FileStore store : FileSystems.getDefault().getFileStores()) {
      Path mount = mountPoint(store);
      if (mount != null && !mounts.contains(mount)) mounts.add(mount);
    }
    return mounts;
  }

  /// Extract the mount point out of the file store's textual {@code mount (source)} or
  /// Windows {@code [label ](drive:)} form.
  static Path mountPoint(FileStore store) {
    String text = store.toString();
    if (!text.endsWith(")")) return null;
    // The mount is the prefix before the final parenthesized group (the file store
    // name); the name may itself carry parentheses (a bind-mount or a network source
    // with a paren in the path), so the opening paren is located by matching the
    // bracket depth backward from the end - a plain lastIndexOf(" (") would split
    // inside the name and truncate the mount ("/mnt/data (/mnt/other (x))" used to
    // yield "/mnt/data (/mnt/other")
    int open = trailingGroupOpenParen(text);
    if (open > 0) {
      if (text.startsWith("/")) {
        return Path.of(text.substring(0, open));
      }
      String inside = text.substring(open + 2, text.length() - 1);
      if (inside.matches("^[A-Za-z]:.*")) {
        return Path.of(inside.endsWith("\\") ? inside : inside + "\\");
      }
      return Path.of(text.substring(0, open));
    }
    if (text.startsWith("(") && text.endsWith(")")) {
      String inside = text.substring(1, text.length() - 1);
      if (inside.matches("^[A-Za-z]:.*")) {
        return Path.of(inside.endsWith("\\") ? inside : inside + "\\");
      }
    }
    return null;
  }

  /// The index of the " (" separator opening the final balanced group (the one
  /// closed by the trailing ')'), or -1 when the text carries no such group in the
  /// expected form. The zero index is reported for the unlabeled "(drive:)" form.
  private static int trailingGroupOpenParen(String text) {
    int depth = 1; // Scanning starts inside the group closed by the trailing ')'
    for (int i = text.length() - 2; i >= 0; i--) {
      char c = text.charAt(i);
      if (c == ')') depth++;
      else if (c == '(') {
        depth--;
        if (depth == 0) {
          // The separator is the " (" form (the caller skips both characters);
          // the leading paren of the unlabeled Windows form reports zero
          if (i > 0 && text.charAt(i - 1) == ' ') return i - 1;
          return i == 0 ? 0 : -1;
        }
      }
    }
    return -1;
  }
}
