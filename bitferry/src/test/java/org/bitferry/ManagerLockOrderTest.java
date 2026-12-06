package org.bitferry;

import org.bitferry.endpoint.Endpoint;
import org.bitferry.task.Task;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.*;
import static org.junit.jupiter.api.Assertions.*;

/// The lock order between the manager registry and the volume state: the volume
/// methods take the volume's own lock before the registry one (see the note in
/// [Volume]), so the registry lock must never be held while a volume lock is
/// awaited. The live-volume listing used to probe the volumes under the registry
/// lock, which deadlocked it against a concurrent volume commit (the GUI table
/// refresh against the operations thread's post-run commit).
class ManagerLockOrderTest {

  @TempDir
  Path dir;

  @Test
  void liveVolumesDoesNotHoldTheRegistryLockWhileWaitingForAVolume() throws Exception {
    // Windows may expose @TempDir through an 8.3 alias while volumes canonicalize it.
    dir = Bitferry.canonicalize(dir);
    Manager manager = new Manager();
    Volume volume = Volume.create(manager, dir.resolve("volume"));

    // A task whose deletion parks its caller inside the volume's state lock:
    // [Volume#delete] tombstones the live tasks while holding that lock
    CountDownLatch parked = new CountDownLatch(1);
    CountDownLatch resume = new CountDownLatch(1);
    manager.registerTask(new Task(manager, volume.endpoint(volume.root()), volume.endpoint(volume.root()), List.of()) {
      @Override public String operation() { return "copy"; }
      @Override public String backend() { return "rclone"; }
      @Override public String director() { return "-->"; }
      @Override public void delete() {
        parked.countDown();
        try {
          resume.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    });

    // The parking thread holds the volume's state lock until released
    Thread deleter = new Thread(volume::delete, "parking-deleter");
    deleter.setDaemon(true);
    deleter.start();
    assertTrue(parked.await(10, TimeUnit.SECONDS), "the deleter never reached the task deletion");

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // The listing waits for the parked volume's lock
      AtomicReference<Thread> listerThread = new AtomicReference<>();
      Future<Map<String, Volume>> listed = pool.submit(() -> {
        listerThread.set(Thread.currentThread());
        return manager.liveVolumes();
      });
      Thread lister = listerThread.get();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (lister == null || lister.getState() != Thread.State.BLOCKED) {
        assertTrue(System.nanoTime() < deadline, "the listing never waited for the volume lock");
        Thread.sleep(5);
        lister = listerThread.get();
      }

      // The decisive probe: the registry stays reachable while the listing waits for
      // the volume. Under the inverted order the blocked listing holds the registry
      // lock, so this read times out instead of completing
      Future<Map<String, Task>> registry = pool.submit(manager::tasks);
      registry.get(10, TimeUnit.SECONDS);

      resume.countDown();
      Map<String, Volume> live = listed.get(10, TimeUnit.SECONDS);
      assertTrue(live.containsKey(volume.tag()), "the parked volume stays listed until its deletion commits");
      deleter.join(TimeUnit.SECONDS.toMillis(10));
    } finally {
      resume.countDown();
      pool.shutdownNow();
    }
  }
}
