package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.*;
import ch.so.agi.filegdb.index.AttributeIndex;
import ch.so.agi.filegdb.table.*;
import ch.so.agi.filegdb.write.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** One JDBC transaction owns at most one private, recoverable directory. */
final class Store {
  final Path target;
  boolean loading, readOnly;
  long indexLookups, rowsRead;
  private final Map<String, FileGdbTable> readers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
  private final Map<String, GdbTableWriter> rows = new HashMap<>();
  private final Map<String, GdbFeatureWriter> features = new HashMap<>();
  private FileGeodatabase catalog, writer;
  private FileGdbEditSession edit;
  private boolean dirty;
  private final List<FileGdbTable> stale = new ArrayList<>();
  private Object executing;
  private volatile boolean cancelled;

  synchronized void executing(Object statement) {
    executing = statement;
    cancelled = false;
  }

  synchronized void cancel(Object statement) {
    if (executing == statement) cancelled = true;
  }

  private void checkCancelled() {
    if (cancelled || Thread.currentThread().isInterrupted())
      throw new java.util.concurrent.CancellationException("FileGDB operation cancelled");
  }

  // The old ATX remains valid for untouched rows. Overlay only changed keys,
  // so the first equality lookup never has to materialise the entire table.
  private final Map<String, Map<Integer, IntegerDelta>> lookups = new HashMap<>();

  private static final class IntegerDelta {
    int size;
    final Set<Long> removed = new HashSet<>();
    final Map<Long, Set<Long>> additions = new HashMap<>();

    void change(long id, Long before, Long after) {
      if (Objects.equals(before, after)) return;
      if (before != null) {
        if (removed.add(id)) size++;
        var ids = additions.get(before);
        if (ids != null && ids.remove(id)) {
          size--;
          if (ids.isEmpty()) additions.remove(before);
        }
      }
      if (after != null && additions.computeIfAbsent(after, ignored -> new HashSet<>()).add(id))
        size++;
    }
  }

  Iterator<Long> matching(String name, AttributeIndex index, int column, long key)
      throws IOException {
    var delta = lookups.get(name).get(column);
    if (delta == null) return null;
    var ids = new TreeSet<>(index.lookup(reader(name).path(), key, key));
    ids.removeIf(delta.removed::contains);
    ids.addAll(delta.additions.getOrDefault(key, Set.of()));
    return ids.iterator();
  }

  private static Long number(org.h2.result.Row row, int column) {
    if (row == null || row.getValue(column) == org.h2.value.ValueNull.INSTANCE) return null;
    return row.getValue(column).getLong();
  }

  void modified(String name, long id, org.h2.result.Row before, org.h2.result.Row after) {
    // Bound memory for bulk imports. A dropped overlay falls back to an exact
    // scan until flush, when Core rebuilds the on-disk index.
    lookups
        .get(name)
        .entrySet()
        .removeIf(
            entry -> {
              int column = entry.getKey();
              var delta = entry.getValue();
              delta.change(id, number(before, column), number(after, column));
              return delta.size > 65536;
            });
    var old = readers.remove(name);
    if (old != null) stale.add(old);
  }

  private final int timeoutMillis;

  private final IntegrityMode integrityMode;

  Store(Path target, int timeoutMillis, IntegrityMode integrityMode) {
    this.integrityMode = integrityMode;
    this.timeoutMillis = timeoutMillis;
    this.target = target;
  }

  Path path() {
    return edit == null ? target : edit.view();
  }

  FileGeodatabase catalog() throws IOException {
    if (catalog == null) catalog = FileGeodatabase.open(path());
    return catalog;
  }

  FileGdbTable reader(String name) throws IOException {
    var table = readers.get(name);
    if (table == null) {
      table =
          catalog()
              .table(
                  catalog().datasets().stream()
                      .filter(d -> d.name().equalsIgnoreCase(name))
                      .findFirst()
                      .orElseThrow(() -> new IOException("No table " + name))
                      .name());
      readers.put(name, table);
    }
    return table;
  }

  void invalidate() throws IOException {
    try {
      for (var r : readers.values()) r.close();
      for (var r : stale) r.close();
      stale.clear();
    } finally {
      readers.clear();
      catalog = null;
    }
  }

  void begin(boolean create) throws IOException {
    if (readOnly) throw new IOException("Read-only FileGDB");
    if (edit == null) {
      invalidate();
      edit = FileGdbEditSession.open(target, create, this::checkCancelled, timeoutMillis, integrityMode);
      edit.database().close();
    }
  }

  private FileGeodatabase writable() throws IOException {
    if (edit == null) throw new IOException("Mutation outside FileGDB transaction");
    if (writer == null) writer = FileGeodatabase.openWritable(path(), this::checkCancelled);
    return writer;
  }

  boolean changed(String name) {
    return rows.containsKey(name) || features.containsKey(name);
  }

  GdbTableWriter rows(String name) throws IOException {
    if (!rows.containsKey(name)) {
      prepareIndexes(name);
      rows.put(name, writable().appendRows(name));
    }
    dirty = true;
    return rows.get(name);
  }

  GdbFeatureWriter features(String name) throws IOException {
    if (!features.containsKey(name)) {
      prepareIndexes(name);
      features.put(name, writable().appendFeatures(name, false));
    }
    dirty = true;
    return features.get(name);
  }

  void refresh() throws IOException {
    if (dirty) {
      for (var table : stale) table.close();
      stale.clear();
      dirty = false;
    }
  }

  void register(Object definition) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path(), this::checkCancelled)) {
      if (definition instanceof RelationshipDefinition relation) db.createRelationship(relation);
      else db.createDomain((ch.so.agi.filegdb.catalog.Domain) definition);
    }
    invalidate();
  }

  void drop(String name) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path(), this::checkCancelled)) {
      db.dropStandalone(name);
    }
    invalidate();
  }

  void create(TableDefinition def) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path(), this::checkCancelled);
        var table = db.createTable(def)) {}
    invalidate();
  }

  void create(FeatureClassDefinition def) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path(), this::checkCancelled);
        var table = db.createFeatureClass(def)) {}
    invalidate();
  }

  List<AttributeIndex> indexes(FileGdbTable table) throws IOException {
    return AttributeIndex.read(table);
  }

  void index(String table, AttributeIndex ix) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    ix.create(reader(table), this::checkCancelled);
  }

  private void prepareIndexes(String name) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    var table = reader(name);
    var columns = new HashMap<Integer, IntegerDelta>();
    for (var index : AttributeIndex.read(table)) {
      if (index.type() == FileGdbFieldType.STRING) continue;
      int column = table.fields().indexOf(table.field(index.field()).orElseThrow());
      columns.put(column, new IntegerDelta());
    }
    lookups.put(name, columns);
  }

  private void flush() throws IOException {
    finishWriters(true);
  }

  private void finishWriters(boolean persist) throws IOException {
    lookups.clear();
    invalidate();
    if (writer != null) {
      try {
        if (persist) writer.close();
        else writer.discard();
      } finally {
        writer = null;
        rows.clear();
        features.clear();
      }
    }
    catalog = null;
    dirty = false;
  }

  void finish(boolean commit) throws IOException {
    try (var active = edit) {
      finishWriters(commit);
      if (commit && active != null) active.commit();
    } finally {
      edit = null;
    }
  }
}
