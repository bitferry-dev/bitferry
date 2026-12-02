package org.bitferry;

import java.io.*;
import java.nio.charset.*;
import java.util.*;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class WindowsConsoleTest {

  @Test
  void preservesSplitUtf8SequencesAndSurrogatePairsAcrossWrites() throws IOException {
    List<String> chunks = new ArrayList<>();
    String sample = "✓ → ↔ наименование файла 日本語 \uD83D\uDCE6\n";
    byte[] utf8 = sample.getBytes(StandardCharsets.UTF_8);

    try (OutputStream out = WindowsConsole.stream(chunks::add)) {
      // Write one byte at a time so every multi-byte UTF-8 character and surrogate pair
      // crosses individual write boundaries, flushing mid-character as well.
      for (int i = 0; i < utf8.length; i++) {
        out.write(utf8[i]);
        if (i % 2 == 0) {
          out.flush();
        }
      }
    }

    for (String chunk : chunks) {
      assertFalse(chunk.isEmpty());
      assertFalse(Character.isHighSurrogate(chunk.charAt(chunk.length() - 1)),
        "Surrogate pair must not be split across console writes: " + chunk);
      assertFalse(Character.isLowSurrogate(chunk.charAt(0)),
        "Surrogate pair must not start mid-pair: " + chunk);
    }
    assertEquals(sample, String.join("", chunks));
  }

  @Test
  void handlesLargeChunkedWritesAndMalformedBytes() throws IOException {
    List<String> chunks = new ArrayList<>();
    String big = "абвгд".repeat(2000) + "\uD83D\uDCE6";
    try (OutputStream out = WindowsConsole.stream(chunks::add)) {
      byte[] data = big.getBytes(StandardCharsets.UTF_8);
      out.write(data, 0, data.length);
      out.write(new byte[] {(byte) 0xFF, (byte) 0xFE});
    }
    String combined = String.join("", chunks);
    assertEquals(big + "\uFFFD\uFFFD", combined);
  }
}
