package ch.so.agi.filegdb.jdbc;

import ch.so.agi.filegdb.*;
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
  private final Map<String, List<AttributeIndex>> rebuild = new HashMap<>();
  private final List<FileGdbTable> stale = new ArrayList<>();

  // A detached ATX cannot answer joins against uncommitted data. Build only requested
  // integer keys, lazily, and retain object IDs rather than materializing entire rows.
  private final Map<String, Map<Integer, IntegerLookup>> lookups = new HashMap<>();

  private static final class IntegerLookup {
    final Map<Long, SortedSet<Long>> entries = new HashMap<>();

    void add(long key, long id) {
      entries.computeIfAbsent(key, ignored -> new TreeSet<>()).add(id);
    }

    void remove(long key, long id) {
      var ids = entries.get(key);
      if (ids != null && ids.remove(id) && ids.isEmpty()) entries.remove(key);
    }
  }

  Iterator<Long> matching(String name, int column, long key) throws IOException {
    var byColumn = lookups.computeIfAbsent(name, ignored -> new HashMap<>());
    var lookup = byColumn.get(column);
    if (lookup == null) {
      lookup = new IntegerLookup();
      var table = reader(name);
      long end = table.totalRecordCount();
      for (long id = 1; id <= end; id++) {
        rowsRead++;
        var row = table.read(id);
        if (row != null && row.get(column) instanceof Number n) lookup.add(n.longValue(), id);
      }
      byColumn.put(column, lookup);
    }
    var ids = lookup.entries.get(key);
    // UPDATE and DELETE may change the key while consuming the cursor.
    return ids == null ? Collections.emptyIterator() : List.copyOf(ids).iterator();
  }

  void modified(String name, long id, org.h2.result.Row before, org.h2.result.Row after) {
    var columns = lookups.get(name);
    if (columns != null) {
      columns.forEach(
          (column, lookup) -> {
            if (before != null && before.getValue(column) != org.h2.value.ValueNull.INSTANCE)
              lookup.remove(before.getValue(column).getLong(), id);
            if (after != null && after.getValue(column) != org.h2.value.ValueNull.INSTANCE)
              lookup.add(after.getValue(column).getLong(), id);
          });
    }
    var old = readers.remove(name);
    if (old != null) stale.add(old);
  }

  private final int timeoutMillis;

  Store(Path target, int timeoutMillis) {
    this.timeoutMillis = timeoutMillis;
    this.target = target;
  }

  Path path() {
    return edit == null ? target : edit.database().path();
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
      edit = FileGdbEditSession.open(target, create, () -> {}, timeoutMillis);
      edit.database().close();
    }
  }

  private FileGeodatabase writable() throws IOException {
    if (edit == null) throw new IOException("Mutation outside FileGDB transaction");
    if (writer == null) writer = FileGeodatabase.openWritable(path());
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
    try (var db = FileGeodatabase.openWritable(path())) {
      if (definition instanceof RelationshipDefinition relation) db.createRelationship(relation);
      else db.createDomain((ch.so.agi.filegdb.catalog.Domain) definition);
    }
    invalidate();
  }

  void drop(String name) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path())) {
      db.dropStandalone(name);
    }
    invalidate();
  }

  void create(TableDefinition def) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path());
        var table = db.createTable(def)) {}
    invalidate();
  }

  void create(FeatureClassDefinition def) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    try (var db = FileGeodatabase.openWritable(path());
        var table = db.createFeatureClass(def)) {}
    invalidate();
  }

  List<AttributeIndex> indexes(FileGdbTable table) throws IOException {
    var pending = rebuild.get(table.name());
    return pending == null ? AttributeIndex.read(table) : pending;
  }

  void index(String table, AttributeIndex ix) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    flush();
    ix.create(reader(table));
  }

  // Only detach indexes in the private directory. Core rejects any remaining unknown ATX.
  private void prepareIndexes(String name) throws IOException {
    if (edit == null) throw new IOException("Missing edit session");
    var table = reader(name);
    var known = AttributeIndex.read(table, true);
    for (var ix : known) {
      ix.validate(table.path());
      Files.delete(ix.path(table.path()));
    }
    if (!known.isEmpty()) rebuild.put(name, known);
  }

  private void flush() throws IOException {
    lookups.clear();
    invalidate();
    if (writer != null) {
      try {
        writer.close();
      } finally {
        writer = null;
        rows.clear();
        features.clear();
      }
    }
    for (var entry : rebuild.entrySet()) {
      try (var table = catalog().table(entry.getKey())) {
        for (var index : entry.getValue()) index.rebuild(table);
      }
    }
    rebuild.clear();
    catalog = null;
    dirty = false;
  }

  void finish(boolean commit) throws IOException {
    try (var active = edit) {
      if (!commit) rebuild.clear();
      flush();
      if (commit && active != null) active.commit();
    } finally {
      edit = null;
    }
  }
}
