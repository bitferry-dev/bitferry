package org.bitferry;

import java.io.Serializable;
import java.nio.file.Path;
import java.util.*;
import java.io.Serial;

/// Non-fatal capturable exception raised by the core for all expected failures;
/// frontends are expected to handle it and present a clean error message.
///
/// <p>Callers may construct either a plain message exception or a [#structured(String, Throwable)]
/// one carrying a short headline, typed detail rows, and a separate cause chain so rich
/// frontends (the GUI) can render structured dialogs while [getMessage()] still produces
/// a single-line summary for CLI and log output.
public class BitferryError extends RuntimeException {

  @Serial
  private static final long serialVersionUID = 2L;

  /// Semantic formatting hint for a structured detail value.
  public enum Kind {
    TEXT,
    PATH,
    VOLUME_TAG,
    TASK_TAG,
    MONO,
    DANGER
  }

  /// A single key-value row attached to a structured [BitferryError].
  public record Detail(String label, String value, Kind kind) implements Serializable {}

  private final String summary;
  private final List<Detail> details;

  public BitferryError(String message) {
    this(message, null, null, List.of());
  }

  public BitferryError(String message, Throwable cause) {
    this(message, cause, null, List.of());
  }

  private BitferryError(String message, Throwable cause, String summary, List<Detail> details) {
    super(message, cause);
    this.summary = summary;
    this.details = details == null || details.isEmpty() ? List.of() : List.copyOf(details);
  }

  /// Whether this exception carries structured [summary()] / [details()] metadata.
  public boolean isStructured() {
    return summary != null;
  }

  /// Short headline without the chained cause text (falls back to [getMessage()] for
  /// plain instances).
  public String summary() {
    return summary != null ? summary : getMessage();
  }

  /// Ordered detail rows for structured presentation (empty for plain instances).
  public List<Detail> details() {
    return details;
  }

  /// Start building a structured [BitferryError] with a short headline and optional cause.
  public static Builder structured(String summary, Throwable cause) {
    return new Builder(summary, cause);
  }

  /// Start building a structured [BitferryError] without a cause.
  public static Builder structured(String summary) {
    return new Builder(summary, null);
  }

  /// Rethrow the first BitferryError found in the exception chain — the Jackson
  /// machinery wraps the creator-raised errors into its own instantiations — or
  /// wrap the exception with the specified message.
  public static BitferryError resolve(RuntimeException exception, String message) {
    for (Throwable t = exception; t != null; t = t.getCause()) {
      if (t instanceof BitferryError error) return error;
    }
    return new BitferryError(message, exception);
  }

  /// Rethrow the first BitferryError found in the exception chain, or build a
  /// structured [BitferryError] wrapping the exception.
  public static BitferryError resolve(RuntimeException exception, Builder fallback) {
    for (Throwable t = exception; t != null; t = t.getCause()) {
      if (t instanceof BitferryError error) return error;
    }
    return fallback.build();
  }

  /// Fluent builder for structured [BitferryError] instances.
  public static final class Builder {
    private final String summary;
    private final Throwable cause;
    private final List<Detail> details = new ArrayList<>();
    private String cliMessage;

    private Builder(String summary, Throwable cause) {
      this.summary = Objects.requireNonNull(summary, "summary");
      this.cause = cause;
    }

    public Builder detail(String label, String value, Kind kind) {
      if (value != null && !value.isBlank()) {
        details.add(new Detail(label, value, kind));
      }
      return this;
    }

    public Builder text(String label, String value) {
      return detail(label, value, Kind.TEXT);
    }

    public Builder path(String label, Path value) {
      return detail(label, value != null ? value.toString() : null, Kind.PATH);
    }

    public Builder path(String label, String value) {
      return detail(label, value, Kind.PATH);
    }

    public Builder volumeTag(String label, String value) {
      return detail(label, value, Kind.VOLUME_TAG);
    }

    public Builder taskTag(String label, String value) {
      return detail(label, value, Kind.TASK_TAG);
    }

    public Builder mono(String label, String value) {
      return detail(label, value, Kind.MONO);
    }

    public Builder danger(String label, String value) {
      return detail(label, value, Kind.DANGER);
    }

    /// Override the flat [Throwable#getMessage()] string used by CLI/logging.
    public Builder message(String cliMessage) {
      this.cliMessage = cliMessage;
      return this;
    }

    public BitferryError build() {
      String flat = cliMessage != null ? cliMessage : formatFlatMessage(summary, details, cause);
      return new BitferryError(flat, cause, summary, details);
    }

    private static String formatFlatMessage(String summary, List<Detail> details, Throwable cause) {
      StringBuilder sb = new StringBuilder(summary);
      if (!details.isEmpty()) {
        sb.append(" (");
        for (int i = 0; i < details.size(); i++) {
          if (i > 0) sb.append(", ");
          Detail d = details.get(i);
          sb.append(d.label()).append(": ").append(d.value());
        }
        sb.append(')');
      }
      if (cause != null) {
        String causeMsg = cause.getMessage();
        String tail = causeMsg != null && !causeMsg.isBlank() ? causeMsg.trim() : cause.getClass().getSimpleName();
        sb.append(": ").append(tail);
      }
      return sb.toString();
    }
  }
}
