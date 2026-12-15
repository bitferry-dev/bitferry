package org.bitferry.gui;

import org.bitferry.*;
import org.bitferry.endpoint.*;
import org.bitferry.task.*;
import javafx.application.Platform;
import javafx.scene.control.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/// The confirmation standing between the Format flag of a new backup task and the
/// repository it erases: it appears only when there is a repository to erase, the
/// declining (or dismissing) keeps the creation from going on, and keeping the
/// repository is the default answer.
class RepositoryWipeConfirmationTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);
  private static Manager manager;
  private static Volume volume;

  private Function<Alert, Optional<ButtonType>> originalPrompter;

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);

    manager = new Manager();
    volume = Volume.create(manager, Files.createTempDirectory("bitferry-wipe-confirm-vol").resolve("volume"));
  }

  @BeforeEach
  void savePrompter() {
    originalPrompter = Dialogs.wipePrompter;
  }

  @AfterEach
  void restorePrompter() {
    Dialogs.wipePrompter = originalPrompter;
  }

  /// A new backup task over the specified repository folder with the given Format flag
  /// (null leaves the flag at its default, the way an unticked checkbox does).
  private static Backup backup(Path repository, Boolean format) {
    return new Backup(manager,
      new VolumeEndpoint(manager, volume.tag(), "docs"),
      new LocalEndpoint(repository),
      "repo-pw", format, null, null, null, null, null, List.of(), false);
  }

  /// A folder looking like a Restic repository to [Restic#isRepository] (its config file).
  private static Path repository() throws Exception {
    Path repository = Files.createTempDirectory("bitferry-wipe-confirm-repo");
    Files.writeString(repository.resolve("config"), "{}");
    return repository;
  }

  @Test
  void decliningOrDismissingKeepsTheRepository() throws Exception {
    Path repository = repository();
    List<Alert> shown = new ArrayList<>();
    Dialogs.wipePrompter = alert -> {
      shown.add(alert);
      return Optional.of(ButtonType.CANCEL);
    };
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    // The dialog nodes (the buttons) are touched on the application thread only
    Platform.runLater(() -> {
      try {
        assertFalse(Dialogs.confirmRepositoryWipe(new AppContext(), backup(repository, Boolean.TRUE)));
        assertEquals(1, shown.size());
        Alert alert = shown.getFirst();
        String text = alert.getContentText();
        assertTrue(text.contains(Bitferry.canonicalize(repository).toString()), text);
        assertTrue(text.toLowerCase(Locale.ROOT).contains("erase"), text);
        assertTrue(text.toLowerCase(Locale.ROOT).contains("snapshots"), text);
        // Enter and Escape both land on keeping the repository
        Button erase = (Button) alert.getDialogPane().lookupButton(alert.getDialogPane().getButtonTypes().stream()
          .filter(bt -> "Erase and create".equals(bt.getText()))
          .findFirst().orElseThrow());
        Button cancel = (Button) alert.getDialogPane().lookupButton(ButtonType.CANCEL);
        assertFalse(erase.isDefaultButton());
        assertTrue(cancel.isDefaultButton());
        assertTrue(cancel.isCancelButton());

        // The dismissed dialog (the window close button) declines as well
        Dialogs.wipePrompter = dismissed -> Optional.empty();
        assertFalse(Dialogs.confirmRepositoryWipe(new AppContext(), backup(repository, Boolean.TRUE)));
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void acceptingLetsTheCreationGoOn() throws Exception {
    Path repository = repository();
    Dialogs.wipePrompter = alert -> Optional.of(alert.getDialogPane().getButtonTypes().stream()
      .filter(bt -> "Erase and create".equals(bt.getText()))
      .findFirst().orElseThrow());
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Platform.runLater(() -> {
      try {
        assertTrue(Dialogs.confirmRepositoryWipe(new AppContext(), backup(repository, Boolean.TRUE)));
      } catch (Throwable t) {
        failure.set(t);
      } finally {
        done.countDown();
      }
    });
    assertTrue(done.await(10, TimeUnit.SECONDS));
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  void nothingToEraseAsksNothing() throws Exception {
    // Any dialog shown here fails the test
    Dialogs.wipePrompter = alert -> {
      throw new AssertionError("The wipe confirmation must not appear");
    };
    Path emptyFolder = Files.createTempDirectory("bitferry-wipe-confirm-empty");
    // The destination holds no repository
    assertTrue(Dialogs.confirmRepositoryWipe(new AppContext(), backup(emptyFolder, Boolean.TRUE)));
    // The Format flag is not set: an existing repository is attached to, not erased
    assertTrue(Dialogs.confirmRepositoryWipe(new AppContext(), backup(repository(), null)));
    // A task of another type carries no Format flag at all
    Copy copy = new Copy(manager,
      new VolumeEndpoint(manager, volume.tag(), "docs"),
      new LocalEndpoint(repository()),
      null, List.of(), List.of());
    assertTrue(Dialogs.confirmRepositoryWipe(new AppContext(), copy));
  }
}
