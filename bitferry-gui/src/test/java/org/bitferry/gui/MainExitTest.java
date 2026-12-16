package org.bitferry.gui;

import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Tooltip;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/// The exit route clears the windows before the platform is asked to leave: a bare
/// Platform.exit() with a popup (a tooltip, an open menu) still showing tears the GTK
/// windows of JavaFX 27 down in a broken order and crashes the JVM (see Main.exit).
/// The platform exit itself stays behind a seam - the real call would shut the toolkit
/// of the shared test JVM down.
class MainExitTest {

  private static final CountDownLatch FX_READY = new CountDownLatch(1);

  @BeforeAll
  static void startFx() throws Exception {
    try {
      Platform.startup(FX_READY::countDown);
      if (!FX_READY.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("FX toolkit did not start");
    } catch (IllegalStateException ignored) {}
    Platform.setImplicitExit(false);
  }

  @Test
  void hidesTheWindowsAndTheShowingPopupBeforeRequestingThePlatformExit() throws Exception {
    AtomicInteger exitRequests = new AtomicInteger();
    List<Window> windowsAtExit = new ArrayList<>();
    Runnable realExit = Main.platformExit;
    Main.platformExit = () -> {
      exitRequests.incrementAndGet();
      windowsAtExit.addAll(Window.getWindows());
    };
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      Platform.runLater(() -> {
        try {
          // The state that crashes the bare Platform.exit(): a popup over a live window
          Stage stage = new Stage();
          Button button = new Button("Hover me");
          Tooltip tooltip = new Tooltip("A tooltip");
          stage.setScene(new Scene(button, 300, 200));
          stage.show();
          tooltip.show(button, 310, 310);
          assertTrue(tooltip.isShowing());
          assertTrue(Window.getWindows().containsAll(List.of(stage, tooltip)), "a popup counts as a showing window: " + Window.getWindows());

          Main.exit();

          assertEquals(1, exitRequests.get());
          assertEquals(List.of(), windowsAtExit, "the platform exit must be requested with no window left");
          assertFalse(stage.isShowing());
          assertFalse(tooltip.isShowing());
        } catch (Throwable t) {
          failure.set(t);
        } finally {
          done.countDown();
        }
      });
      assertTrue(done.await(20, TimeUnit.SECONDS));
      if (failure.get() != null) throw new AssertionError(failure.get());
    } finally {
      Main.platformExit = realExit;
    }
  }

  @Test
  void requestsThePlatformExitEvenWhenAWindowRefusesToHide() throws Exception {
    AtomicInteger exitRequests = new AtomicInteger();
    Runnable realExit = Main.platformExit;
    Main.platformExit = exitRequests::incrementAndGet;
    CountDownLatch done = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    try {
      Platform.runLater(() -> {
        // A window whose hiding fails (an onHiding hook throwing, say)
        RuntimeException blown = new RuntimeException("hiding failed");
        boolean[] stubborn = {true};
        Stage stage = new Stage() {
          @Override
          public void hide() {
            if (stubborn[0]) throw blown;
            super.hide();
          }
        };
        stage.setScene(new Scene(new Button("Boilerplate"), 200, 120));
        stage.show();
        try {
          try {
            Main.exit();
            failure.set(new AssertionError("the hiding failure must surface"));
          } catch (RuntimeException e) {
            assertSame(blown, e);
            assertEquals(1, exitRequests.get(), "the exit request must not depend on the hiding");
          }
        } catch (Throwable t) {
          failure.set(t);
        } finally {
          stubborn[0] = false;
          stage.close();
          done.countDown();
        }
      });
      assertTrue(done.await(20, TimeUnit.SECONDS));
      if (failure.get() != null) throw new AssertionError(failure.get());
    } finally {
      Main.platformExit = realExit;
    }
  }
}
