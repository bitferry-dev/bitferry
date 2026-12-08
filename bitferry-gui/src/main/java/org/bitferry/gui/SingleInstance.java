package org.bitferry.gui;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import java.util.logging.*;

/// Cross-platform single-instance guard for the GUI using an OS-enforced [FileLock]
/// paired with a loopback activation socket and per-launch secret token.
///
/// <p>The primary instance acquires an exclusive lock on {@code gui.lock}, binds an
/// ephemeral loopback TCP socket, writes the port and random token to a sibling
/// {@code gui.endpoint} file (kept separate from the lock file so Windows mandatory
/// file locking never blocks readers), and listens for activation pings. Any
/// secondary launch that finds the lock already held signals the running instance
/// to bring its window to the front and exits before starting JavaFX.
final class SingleInstance implements AutoCloseable {

  private static final Logger log = Logger.getLogger(SingleInstance.class.getName());
  private static final String LOCK_FILE = "gui.lock";
  private static final String ENDPOINT_FILE = "gui.endpoint";
  private static final String ACK = "OK";
  private static final int CONNECT_TIMEOUT_MS = 1000;
  private static final int ENDPOINT_WAIT_ATTEMPTS = 20;
  private static final int ENDPOINT_WAIT_MS = 50;

  private final Path lockFile;
  private final Path endpointFile;
  private final FileChannel channel;
  private final FileLock lock;
  private final ServerSocket serverSocket;
  private final String token;
  private final Thread listenerThread;
  private final AtomicBoolean closed = new AtomicBoolean();

  private volatile Runnable activationHandler;
  private volatile boolean pendingActivation;

  private SingleInstance(Path lockFile, Path endpointFile, FileChannel channel, FileLock lock,
                         ServerSocket serverSocket, String token) {
    this.lockFile = lockFile;
    this.endpointFile = endpointFile;
    this.channel = channel;
    this.lock = lock;
    this.serverSocket = serverSocket;
    this.token = token;
    this.listenerThread = new Thread(this::listenLoop, "bitferry-single-instance");
    this.listenerThread.setDaemon(true);
    this.listenerThread.start();
  }

  /// Acquire the single-instance lock in the default per-user runtime directory.
  ///
  /// @return the active primary instance handle, {@code null} if another instance is
  ///         already running (which has been signaled to activate), or a no-op fallback
  ///         is avoided by throwing; callers may treat {@link IOException} as fail-open.
  static SingleInstance acquire() throws IOException {
    return acquire(defaultLockDirectory());
  }

  /// Acquire the single-instance lock in {@code lockDir}. Returns {@code null} when
  /// another instance already owns the lock (after sending an activation signal).
  static SingleInstance acquire(Path lockDir) throws IOException {
    Files.createDirectories(lockDir);
    Path lockFile = lockDir.resolve(LOCK_FILE);
    Path endpointFile = lockDir.resolve(ENDPOINT_FILE);

    FileChannel channel = FileChannel.open(lockFile,
        StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    FileLock lock = tryAcquireLock(channel);
    if (lock == null) {
      closeQuietly(channel);
      notifyRunningInstance(endpointFile);
      return null;
    }

    ServerSocket server = null;
    try {
      server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
      String token = generateToken();
      writeEndpoint(endpointFile, server.getLocalPort(), token);
      return new SingleInstance(lockFile, endpointFile, channel, lock, server, token);
    } catch (IOException | RuntimeException e) {
      closeQuietly(server);
      releaseQuietly(lock);
      closeQuietly(channel);
      throw e;
    }
  }

  /// Register the callback invoked when a secondary instance signals activation.
  /// If an activation arrived while the UI was still starting up, the callback runs
  /// immediately.
  synchronized void onActivate(Runnable handler) {
    this.activationHandler = handler;
    if (handler != null && pendingActivation) {
      pendingActivation = false;
      handler.run();
    }
  }

  /// Path to the endpoint file written by this instance (package-private for tests).
  Path endpointFile() {
    return endpointFile;
  }

  /// Loopback port this instance listens on (package-private for tests).
  int port() {
    return serverSocket.getLocalPort();
  }

  static Path defaultLockDirectory() {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    if (!os.contains("win") && !os.contains("mac")) {
      String xdgRuntime = System.getenv("XDG_RUNTIME_DIR");
      if (xdgRuntime != null && !xdgRuntime.isBlank()) {
        return Path.of(xdgRuntime, "bitferry");
      }
    }
    if (os.contains("win")) {
      String localAppData = System.getenv("LOCALAPPDATA");
      if (localAppData != null && !localAppData.isBlank()) {
        return Path.of(localAppData, "Bitferry");
      }
    }
    if (os.contains("mac")) {
      String home = System.getProperty("user.home");
      if (home != null && !home.isBlank()) {
        return Path.of(home, "Library", "Caches", "Bitferry");
      }
    }
    String user = System.getProperty("user.name", "user").replaceAll("[^a-zA-Z0-9._-]", "_");
    String tmp = System.getProperty("java.io.tmpdir", ".");
    return Path.of(tmp, "bitferry-" + user);
  }

  private void listenLoop() {
    while (!closed.get() && !serverSocket.isClosed()) {
      try (Socket client = serverSocket.accept()) {
        client.setSoTimeout(CONNECT_TIMEOUT_MS);
        BufferedReader reader = new BufferedReader(
            new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
        String line = reader.readLine();
        if (token.equals(line)) {
          // Record or dispatch the activation before sending ACK so the caller
          // observes the activation state as soon as acquire() returns.
          triggerActivation();
          Writer writer = new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8);
          writer.write(ACK + "\n");
          writer.flush();
        }
      } catch (SocketException e) {
        if (!closed.get()) {
          log.log(Level.FINE, "Single-instance listener socket closed", e);
        }
        break;
      } catch (IOException e) {
        if (!closed.get()) {
          log.log(Level.FINE, "Single-instance listener read error", e);
        }
      }
    }
  }

  private void triggerActivation() {
    Runnable handler;
    synchronized (this) {
      handler = activationHandler;
      if (handler == null) {
        pendingActivation = true;
        return;
      }
    }
    try {
      handler.run();
    } catch (Throwable t) {
      log.log(Level.WARNING, "Single-instance activation handler failed", t);
    }
  }

  private static FileLock tryAcquireLock(FileChannel channel) throws IOException {
    try {
      return channel.tryLock();
    } catch (OverlappingFileLockException e) {
      // Another handle in the same JVM already holds this lock
      return null;
    }
  }

  private static void notifyRunningInstance(Path endpointFile) {
    for (int attempt = 0; attempt < ENDPOINT_WAIT_ATTEMPTS; attempt++) {
      Endpoint endpoint = readEndpoint(endpointFile);
      if (endpoint != null && sendActivation(endpoint.port(), endpoint.token())) {
        return;
      }
      try {
        Thread.sleep(ENDPOINT_WAIT_MS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    log.fine(() -> "Could not reach running instance via " + endpointFile);
  }

  private static boolean sendActivation(int port, String token) {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MS);
      socket.setSoTimeout(CONNECT_TIMEOUT_MS);
      Writer writer = new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8);
      writer.write(token + "\n");
      writer.flush();
      BufferedReader reader = new BufferedReader(
          new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
      return ACK.equals(reader.readLine());
    } catch (IOException e) {
      return false;
    }
  }

  private static void writeEndpoint(Path endpointFile, int port, String token) throws IOException {
    String payload = port + "\n" + token + "\n";
    Path tmp = endpointFile.resolveSibling(endpointFile.getFileName() + ".tmp");
    Files.writeString(tmp, payload, StandardCharsets.UTF_8);
    restrictPermissions(tmp);
    try {
      Files.move(tmp, endpointFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException e) {
      Files.move(tmp, endpointFile, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private static Endpoint readEndpoint(Path endpointFile) {
    try {
      if (!Files.isRegularFile(endpointFile)) return null;
      List<String> lines = Files.readAllLines(endpointFile, StandardCharsets.UTF_8);
      if (lines.size() < 2) return null;
      int port = Integer.parseInt(lines.get(0).trim());
      String token = lines.get(1).trim();
      if (port <= 0 || port > 65535 || token.isEmpty()) return null;
      return new Endpoint(port, token);
    } catch (IOException | NumberFormatException e) {
      return null;
    }
  }

  private static void restrictPermissions(Path path) {
    try {
      if (Files.getFileAttributeView(path, PosixFileAttributeView.class) != null) {
        Files.setPosixFilePermissions(path, EnumSet.of(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
      }
    } catch (IOException | UnsupportedOperationException ignored) {
      // Best-effort owner-only permissions on POSIX filesystems
    }
  }

  private static String generateToken() {
    byte[] bytes = new byte[16];
    new SecureRandom().nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    closeQuietly(serverSocket);
    try {
      Files.deleteIfExists(endpointFile);
    } catch (IOException ignored) {
    }
    releaseQuietly(lock);
    closeQuietly(channel);
    // Keep lockFile on disk or delete best-effort? Deleting lockFile while another
    // process could be opening it introduces a classic POSIX FileLock inode race,
    // so leave gui.lock in place and let OS kernel release the FileLock cleanly.
  }

  private static void releaseQuietly(FileLock lock) {
    if (lock != null && lock.isValid()) {
      try {
        lock.release();
      } catch (IOException ignored) {
      }
    }
  }

  private static void closeQuietly(Closeable closeable) {
    if (closeable != null) {
      try {
        closeable.close();
      } catch (IOException ignored) {
      }
    }
  }

  private record Endpoint(int port, String token) {}
}
