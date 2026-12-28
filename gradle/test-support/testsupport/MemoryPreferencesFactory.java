package testsupport;

import java.util.*;
import java.util.prefs.*;

/// Each test JVM has private roots, even on platforms with native stores.
public final class MemoryPreferencesFactory implements PreferencesFactory {
  private final Preferences user = new Node(null, "");
  private final Preferences system = new Node(null, "");

  public Preferences userRoot() { return user; }
  public Preferences systemRoot() { return system; }

  private static final class Node extends AbstractPreferences {
    private final Map<String, String> values = new HashMap<>();

    Node(Node parent, String name) {
      super(parent, name);
      newNode = parent != null;
    }

    protected String getSpi(String key) { return values.get(key); }
    protected void putSpi(String key, String value) { values.put(key, value); }
    protected void removeSpi(String key) { values.remove(key); }
    protected String[] keysSpi() { return values.keySet().toArray(String[]::new); }
    // AbstractPreferences caches the children. There is no backing store.
    protected String[] childrenNamesSpi() { return new String[0]; }
    protected AbstractPreferences childSpi(String name) { return new Node(this, name); }
    protected void removeNodeSpi() { values.clear(); }
    protected void syncSpi() {}
    protected void flushSpi() {}
  }
}
