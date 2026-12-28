package org.bitferry;

import java.io.*;
import java.lang.System.Logger.Level;
import java.nio.file.*;
import java.util.Locale;
import com.sun.jna.platform.win32.Kernel32;

/// Platform-specific fixed (internal, non-removable) medium classification used as a
/// conservative hint for default password-vault placement.
final class VolumeFixedness {

  private static final System.Logger LOG = System.getLogger(VolumeFixedness.class.getName());

  private VolumeFixedness() {}

  // Classify the directory's hosting file system per the platform conventions
  static boolean isFixedStore(Path directory) {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    try {
      if (os.contains("windows")) return isFixedWindows(directory);
      if (os.contains("mac os") || os.contains("darwin")) {
        Files.getFileStore(directory);
        return !directory.startsWith("/Volumes");
      }
      return isFixedLinux(directory);
    } catch (IOException | RuntimeException e) {
      LOG.log(Level.DEBUG, () -> "Storage fixedness classification failed for " + directory + ": " + e);
      return false;
    }
  }

  // Linux: a block device source is fixed when the kernel's removable flag is unset;
  // the network/virtual sources (nfs, cifs, fuse, tmpfs...) are not fixed, and the
  // sources without the resolvable block device (the plain file-backed stores) are
  // not fixed either
  private static boolean isFixedLinux(Path directory) throws IOException {
    FileStore store = Files.getFileStore(directory);
    String source = store.name();
    if (!source.startsWith("/dev/")) return false;
    try {
      // The real block device name: the device nodes are symlinks for the mapper
      // stacks (/dev/mapper/vg-root -> ../dm-0), so the name-based sysfs lookup must
      // ride the resolved node - the LUKS/LVM volumes are classified by their dm-N
      // device, not misread as removable through the missing 'mapper' path
      String device = Path.of(source).toRealPath().getFileName().toString();
      // The removable flag rides on the whole disk only: resolve the partition to its
      // holding disk exactly via the sysfs layout (the partition's real directory is
      // a child of its disk's one - nvme0n1p1 under nvme0n1, sda1 under sda), immune
      // to the kernel naming schemes (the multiplexing 'p' separator, sdp, sdaa...)
      Path sysdev = Path.of("/sys/class/block", device).toRealPath();
      if (Files.exists(sysdev.resolve("partition"))) sysdev = sysdev.getParent();
      return Files.readString(sysdev.resolve("removable")).trim().equals("0");
    } catch (IOException e) {
      LOG.log(Level.DEBUG, () -> "No sysfs removable flag for " + source);
      return false;
    }
  }

  // Windows: the fixed drive type of the root's drive letter (the removable, network,
  // optical and ram drives are not fixed)
  private static boolean isFixedWindows(Path directory) {
    String root = directory.getRoot() != null ? directory.getRoot().toString() : directory.toString();
    return Kernel32.INSTANCE.GetDriveType(root)
      == Kernel32.DRIVE_FIXED;
  }
}
