package ch.so.agi.filegdb.jdbc;

import static java.nio.ByteOrder.LITTLE_ENDIAN;
import static java.nio.charset.StandardCharsets.UTF_16LE;

import ch.so.agi.filegdb.table.*;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Single-column FileGDB v1 index. The caller rechecks the full predicate on candidate rows. */
record AttributeIndex(String name, String field, FileGdbFieldType type) {
  private static final int PAGE = 4096;
  private static final int TRAILER = 22;

  private static Path sibling(Path table, String suffix) {
    return table.resolveSibling(table.getFileName().toString().replace(".gdbtable", suffix));
  }

  Path path(Path table) {
    return sibling(table, "." + name + ".atx");
  }

  private static String string(ByteBuffer b) throws IOException {
    int n = b.getInt();
    if (n < 0 || n > b.remaining() / 2) throw new IOException("Invalid index descriptor");
    byte[] data = new byte[2 * n];
    b.get(data);
    return new String(data, UTF_16LE);
  }

  static List<AttributeIndex> read(FileGdbTable table) throws IOException {
    return read(table, false);
  }

  static List<AttributeIndex> read(FileGdbTable table, boolean forEdit) throws IOException {
    Path file = sibling(table.path(), ".gdbindexes");
    if (!Files.exists(file)) return List.of();
    var indexes = new ArrayList<AttributeIndex>();
    var b = ByteBuffer.wrap(Files.readAllBytes(file)).order(LITTLE_ENDIAN);
    int count = b.getInt();
    if (count < 0 || count > 65535) throw new IOException("Unsupported index catalog " + file);
    for (int i = 0; i < count; i++) {
      String name = string(b);
      b.getShort();
      int flags = b.getInt();
      b.getShort();
      int columns = b.getInt();
      String field = string(b);
      b.getShort();
      if (flags != 2) continue;
      var f = table.field(field).orElse(null);
      if (columns == 1 && name.matches("[\\p{L}0-9_]+") && f != null) {
        var ix = new AttributeIndex(name, field, f.type());
        if (ix.width() != 0 && Files.isRegularFile(ix.path(table.path()))) {
          indexes.add(ix);
          continue;
        }
      }
      if (forEdit) throw new IOException("Missing or unsupported attribute index " + name);
    }
    return indexes;
  }

  private int width() {
    return switch (type) {
      case INT16 -> 2;
      case INT32 -> 4;
      case INT64 -> 8;
      case STRING -> 160;
      default -> 0;
    };
  }

  private static ByteBuffer read(FileChannel channel, long offset, int length) throws IOException {
    var b = ByteBuffer.allocate(length).order(LITTLE_ENDIAN);
    while (b.hasRemaining()) {
      if (channel.read(b, offset + b.position()) < 0) throw new EOFException("Incomplete ATX");
    }
    return b.flip();
  }

  private static String prefix(String value, int width) {
    return (value + " ".repeat(width / 2)).substring(0, width / 2);
  }

  private int compare(ByteBuffer b, int width, int pos, Object key) {
    int offset = 12 + 4 * (4084 / (4 + width)) + pos * width;
    if (type == FileGdbFieldType.STRING)
      return new String(b.array(), offset, width, UTF_16LE).compareTo(prefix((String) key, width));
    long v =
        switch (width) {
          case 2 -> b.getShort(offset);
          case 4 -> b.getInt(offset);
          default -> b.getLong(offset);
        };
    return Long.compare(v, ((Number) key).longValue());
  }

  void validate(Path table) throws IOException {
    lookup(table, null, null, false);
  }

  List<Long> lookup(Path table, Object lower, Object upper) throws IOException {
    return lookup(table, lower, upper, true);
  }

  private List<Long> lookup(Path table, Object lower, Object upper, boolean collect)
      throws IOException {
    try (var file = FileChannel.open(path(table))) {
      long end = file.size() - TRAILER;
      if (end < PAGE || end % PAGE != 0) throw new IOException("Unsupported ATX layout");
      var trailer = read(file, end, TRAILER);
      int width = trailer.get(0) & 255, depth = trailer.getInt(6);
      if (trailer.getInt(18) != 1
          || depth < 1
          || depth > 4
          || width == 0
          || (type == FileGdbFieldType.STRING ? width % 2 != 0 || width > 160 : width != width()))
        throw new IOException("Unsupported ATX type or version");
      var ids = new ArrayList<Long>();
      int page = 1;
      long remaining = end / PAGE;
      while (page != 0) {
        if (page < 1 || page > end / PAGE || --remaining < 0)
          throw new IOException("Invalid ATX link");
        var b = read(file, (page - 1L) * PAGE, PAGE);
        int count = b.getInt(4);
        if (count < 0 || count > 4084 / (4 + width)) throw new IOException("Invalid ATX page");
        int i = 0;
        while (i < count && lower != null && compare(b, width, i, lower) < 0) i++;
        if (depth > 1) {
          page = b.getInt(8 + i * 4);
          if (page == 0) throw new IOException("Missing ATX child");
          depth--;
          continue;
        }
        for (; i < count; i++) {
          if (upper != null && compare(b, width, i, upper) > 0) return ids;
          if (collect) ids.add(Integer.toUnsignedLong(b.getInt(12 + i * 4)));
        }
        page = b.getInt(0);
      }
      return ids;
    }
  }

  private static void descriptor(ByteBuffer out, String name, int flags, String field) {
    out.putInt(name.length()).put(name.getBytes(UTF_16LE)).putShort((short) 0);
    out.putInt(flags).putShort((short) (flags == 16 ? -1 : 0)).putInt(1);
    out.putInt(field.length()).put(field.getBytes(UTF_16LE)).putShort((short) 0);
  }

  void create(FileGdbTable table) throws IOException {
    if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,15}") || width() == 0)
      throw new IOException("Unsupported FileGDB index " + name + " on " + type);
    if (Files.exists(path(table.path()))
        || read(table, true).stream()
            .anyMatch(i -> i.name.equalsIgnoreCase(name) || i.field.equalsIgnoreCase(field)))
      throw new IOException("Duplicate FileGDB index " + name);
    Path file = sibling(table.path(), ".gdbindexes");
    byte[] old = Files.exists(file) ? Files.readAllBytes(file) : new byte[0];
    var out = ByteBuffer.allocate(old.length + 2048).order(LITTLE_ENDIAN);
    if (old.length == 0) {
      out.putInt(table.isFeatureClass() ? 3 : 2);
      descriptor(out, "FDO_OBJECTID", 16, table.fields().get(table.objectIdFieldIndex()).name());
      if (table.isFeatureClass()) descriptor(out, "FDO_SHAPE", 4, table.geomField().name());
    } else {
      out.put(old);
      out.putInt(0, out.getInt(0) + 1);
    }
    descriptor(out, name, 2, field);
    rebuild(table);
    Files.write(file, Arrays.copyOf(out.array(), out.position()));
  }

  private record Entry(Object key, int id) {}

  private void key(ByteBuffer b, Object v) {
    switch (type) {
      case STRING -> b.put(((String) v).getBytes(UTF_16LE));
      case INT16 -> b.putShort(((Number) v).shortValue());
      case INT32 -> b.putInt(((Number) v).intValue());
      case INT64 -> b.putLong(((Number) v).longValue());
      default -> throw new IllegalStateException();
    }
  }

  private record Page(List<Entry> entries, int firstChild) {
    Object last() {
      return entries.getLast().key;
    }
  }

  /** Reconstruct the B-tree from final live rows, numbering levels from the root. */
  void rebuild(FileGdbTable table) throws IOException {
    var entries = new ArrayList<Entry>();
    for (var row : table) {
      Object v = row.get(field);
      if (v == null) continue;
      if (v instanceof String s) v = prefix(s, width());
      entries.add(new Entry(v, Math.toIntExact(row.objectId())));
    }
    entries.sort(
        (a, b) ->
            a.key instanceof String s
                ? s.compareTo((String) b.key)
                : Long.compare(((Number) a.key).longValue(), ((Number) b.key).longValue()));
    int capacity = 4084 / (4 + width());
    var levels = new ArrayList<List<Page>>();
    var leaves = new ArrayList<Page>();
    for (int i = 0; i < entries.size() || i == 0; i += capacity)
      leaves.add(new Page(entries.subList(i, Math.min(i + capacity, entries.size())), -1));
    levels.add(leaves);
    while (levels.getFirst().size() > 1) {
      if (levels.size() == 4) throw new IOException("ATX depth exceeds four levels");
      var children = levels.getFirst();
      var parents = new ArrayList<Page>();
      for (int start = 0; start < children.size(); ) {
        int end = Math.min(start + capacity + 1, children.size());
        if (children.size() - end == 1) end--;
        var refs = new ArrayList<Entry>();
        for (int i = start; i < end; i++) refs.add(new Entry(children.get(i).last(), i));
        parents.add(new Page(refs, start));
        start = end;
      }
      levels.addFirst(parents);
    }
    try (var output = new BufferedOutputStream(Files.newOutputStream(path(table.path())))) {
      int base = 1;
      for (var level : levels) {
        for (int i = 0; i < level.size(); i++) {
          var page = level.get(i);
          var b = ByteBuffer.allocate(PAGE).order(LITTLE_ENDIAN);
          boolean leaf = page.firstChild < 0;
          int count = page.entries.size() - (leaf ? 0 : 1);
          b.putInt(i + 1 < level.size() ? base + i + 1 : 0).putInt(count);
          if (leaf) b.putInt(0);
          for (var entry : page.entries) b.putInt(leaf ? entry.id : base + level.size() + entry.id);
          b.position(12 + capacity * 4);
          for (int k = 0; k < count; k++) key(b, page.entries.get(k).key);
          output.write(b.array());
        }
        base += level.size();
      }
      output.write(
          ByteBuffer.allocate(TRAILER)
              .order(LITTLE_ENDIAN)
              .put((byte) width())
              .put((byte) (type == FileGdbFieldType.STRING ? 32 : 64))
              .putInt(1)
              .putInt(levels.size())
              .putInt(entries.size())
              .putInt(0)
              .putInt(1)
              .array());
    }
  }
}
