package org.bitferry;

import com.sun.jna.*;
import com.sun.jna.platform.win32.*;
import com.sun.jna.ptr.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import java.util.function.*;

/// Windows wide-character console output plumbing.
///
/// <p>On modern Windows terminals (ConHost and Windows Terminal), Jansi activates
/// {@code VirtualTerminal} mode and writes narrow bytes encoded with {@code stdout.encoding}
/// / {@code stderr.encoding} rather than {@code WriteConsoleW}. When the console uses a
/// legacy OEM/ANSI code page (e.g. 437, 866, 1252), non-codepage characters — including
/// status glyphs, arrows, and Unicode file names — degrade to '?' or mojibake. Writing
/// decoded UTF-16 chunks directly through {@link Kernel32#WriteConsole} bypasses the
/// console code page while preserving VT escape sequences.
public final class WindowsConsole {

  // WriteConsoleW fails on very large single buffers (~32k-64k chars); chunk conservatively.
  private static final int MAX_WRITE_CHARS = 16384;

  private WindowsConsole() {}

  /// Return the native Win32 console handle for stdout or stderr if the process is
  /// running on Windows and the stream is attached to a real console; 0 otherwise.
  public static long consoleHandle(boolean stdout) {
    if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
      return 0L;
    }
    WinNT.HANDLE handle = Kernel32.INSTANCE.GetStdHandle(stdout ? Wincon.STD_OUTPUT_HANDLE : Wincon.STD_ERROR_HANDLE);
    if (handle == null || WinBase.INVALID_HANDLE_VALUE.equals(handle)) {
      return 0L;
    }
    long raw = Pointer.nativeValue(handle.getPointer());
    if (raw == 0L) {
      return 0L;
    }
    if (!Kernel32.INSTANCE.GetConsoleMode(handle, new IntByReference())) {
      return 0L;
    }
    return raw;
  }

  /// Open a UTF-8 {@link OutputStream} that writes decoded UTF-16 text directly to the
  /// specified Win32 console handle via {@code WriteConsoleW}.
  public static OutputStream openStream(long consoleHandle) {
    if (consoleHandle == 0L) {
      throw new IllegalArgumentException("Invalid console handle: 0");
    }
    WinNT.HANDLE handle = new WinNT.HANDLE(Pointer.createConstant(consoleHandle));
    return stream(text -> writeConsole(handle, text));
  }

  static OutputStream stream(Consumer<String> sink) {
    return new WideConsoleOutputStream(sink);
  }

  private static void writeConsole(WinNT.HANDLE handle, String text) {
    int offset = 0;
    int length = text.length();
    IntByReference written = new IntByReference();
    while (offset < length) {
      int end = Math.min(offset + MAX_WRITE_CHARS, length);
      if (end < length && Character.isHighSurrogate(text.charAt(end - 1)) && end - offset > 1) {
        end--;
      }
      String chunk = text.substring(offset, end);
      Kernel32.INSTANCE.WriteConsole(handle, chunk, chunk.length(), written, null);
      offset = end;
    }
  }

  // Decodes UTF-8 byte streams into complete UTF-16 code points, keeping incomplete
  // multi-byte sequences and trailing high surrogates buffered across writes so neither
  // character encoding nor surrogate pairs are split across WriteConsoleW calls.
  private static final class WideConsoleOutputStream extends OutputStream {

    private final Consumer<String> sink;
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPLACE)
      .onUnmappableCharacter(CodingErrorAction.REPLACE);
    private final ByteBuffer bytes = ByteBuffer.allocate(4096);
    private final CharBuffer chars = CharBuffer.allocate(4096);
    private final StringBuilder pending = new StringBuilder();

    WideConsoleOutputStream(Consumer<String> sink) {
      this.sink = sink;
    }

    @Override
    public synchronized void write(int b) {
      if (!bytes.hasRemaining()) {
        drain(false);
      }
      bytes.put((byte) b);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
      Objects.checkFromIndexSize(off, len, b.length);
      int pos = off;
      int end = off + len;
      while (pos < end) {
        if (!bytes.hasRemaining()) {
          drain(false);
        }
        int count = Math.min(bytes.remaining(), end - pos);
        bytes.put(b, pos, count);
        pos += count;
      }
    }

    @Override
    public synchronized void flush() {
      drain(false);
      emitPending(false);
    }

    @Override
    public synchronized void close() {
      drain(true);
      decoder.flush(chars);
      chars.flip();
      if (chars.hasRemaining()) {
        pending.append(chars);
        chars.clear();
      }
      emitPending(true);
    }

    private void drain(boolean endOfInput) {
      bytes.flip();
      while (true) {
        CoderResult result = decoder.decode(bytes, chars, endOfInput);
        chars.flip();
        if (chars.hasRemaining()) {
          pending.append(chars);
        }
        chars.clear();
        if (result.isOverflow()) {
          emitPending(false);
          continue;
        }
        break;
      }
      bytes.compact();
      if (!endOfInput && pending.length() >= 4096) {
        emitPending(false);
      }
    }

    private void emitPending(boolean flushTrailingSurrogate) {
      int len = pending.length();
      if (len == 0) return;
      int emitLen = len;
      if (!flushTrailingSurrogate && Character.isHighSurrogate(pending.charAt(len - 1))) {
        emitLen--;
      }
      if (emitLen > 0) {
        String text = pending.substring(0, emitLen);
        pending.delete(0, emitLen);
        sink.accept(text);
      }
    }
  }
}
