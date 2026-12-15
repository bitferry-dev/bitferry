package org.bitferry;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BitferryErrorTest {

  @Test
  void plainErrorHasNoStructuredMetadata() {
    BitferryError plain = new BitferryError("Plain failure");
    assertFalse(plain.isStructured());
    assertEquals("Plain failure", plain.summary());
    assertTrue(plain.details().isEmpty());
  }

  @Test
  void structuredErrorSeparatesSummaryDetailsAndCliMessage() {
    IOException io = new IOException("Read-only file system");
    BitferryError error = BitferryError.structured("Bitferry volume storage could not be saved", io)
      .volumeTag("Volume", "media")
      .path("Storage", Path.of("/mnt/media/.bitferry"))
      .message("Bitferry volume media storage saving failure: " + io.getMessage())
      .build();

    assertTrue(error.isStructured());
    assertEquals("Bitferry volume storage could not be saved", error.summary());
    assertEquals(2, error.details().size());
    assertEquals(BitferryError.Kind.VOLUME_TAG, error.details().get(0).kind());
    assertEquals(BitferryError.Kind.PATH, error.details().get(1).kind());
    assertEquals("Bitferry volume media storage saving failure: Read-only file system", error.getMessage());
    assertSame(io, error.getCause());
  }

  @Test
  void structuredErrorFormatsDefaultCliMessageWhenNotOverridden() {
    IOException io = new IOException("Permission denied");
    BitferryError error = BitferryError.structured("Keyring password could not be stored", io)
      .taskTag("Task", "t1")
      .build();

    assertEquals("Keyring password could not be stored (Task: t1): Permission denied", error.getMessage());
  }
}
